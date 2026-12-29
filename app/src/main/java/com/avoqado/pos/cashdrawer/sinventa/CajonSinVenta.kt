package com.avoqado.pos.cashdrawer.sinventa

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.network.ColaConReloj
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.ABRIR_CAJON_SIN_VENTA
import com.avoqado.pos.core.domain.PinAtado
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.pinAtado
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.GuardaDelPrimerByte
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** Lo que ve quien tocó «Abrir cajón». [error]: no salió la orden. */
data class AvisoDelCajon(val texto: String, val error: Boolean)

/** Cada cuánto se revisa si quedó algo por subir aunque nada lo despierte. */
private const val PULSO_MS = 60_000L

/**
 * «Abrir cajón» sin una venta (hz:e255fb63:D1): el ÚNICO camino de los tres botones («Impresoras y cajón», «Configurar impresora» y las
 * «Acciones» de una mesa). Decide si la persona puede, pide el PIN de un gerente si hace falta, guarda quién fue ANTES de mandar la orden
 * y lo sube después, con o sin internet en ese momento.
 *
 * El cajón que se abre solo al cobrar en efectivo NO pasa por aquí.
 */
@Singleton
class CajonSinVenta @Inject constructor(
    private val dao: AperturasSinVentaDao,
    private val impresoras: PrinterService,
    private val almacen: SecureStorage,
    private val permisos: RoleManager,
    private val red: ConnectivityMonitor,
    private val http: OkHttpClient,
    teclado: ManagerOverrideCoordinator,
    ajustes: TpvSettingsRepository,
) {
    internal var pin: PinAtado = pinAtado(teclado, ajustes, almacen, red)

    /** Cuánto se espera a la impresora: la integrada puede no contestar nunca si su servicio se cae (Codex r2 #2). */
    internal var esperaMs = 30_000L

    internal var reloj: () -> Long = System::currentTimeMillis

    /** Con el proceso, no con la pantalla: cerrarla no corta la orden. */
    internal var alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val arrancada = AtomicBoolean()
    private val subiendo = Mutex()

    private val _abriendo = MutableStateFlow(false)

    /** El botón se apaga mientras tanto: una impresora apagada tarda segundos en contestar. */
    val abriendo: StateFlow<Boolean> = _abriendo.asStateFlow()

    /** Desde el arranque de la app: sube al volver la red y cada minuto. */
    fun start() {
        if (!arrancada.compareAndSet(false, true)) return
        alcance.launch {
            combine(red.isConnected, red.isServerReachable) { conectado, contesta -> conectado && contesta }.distinctUntilChanged()
                .collect { if (it) subir() }
        }
        alcance.launch {
            while (isActive) {
                delay(PULSO_MS)
                subir()
            }
        }
    }

    /** Desde el hilo principal ([PinAtado]). null: no hay nada que decir (el gerente cerró su teclado). */
    suspend fun abrir(impresora: SavedPrinter): AvisoDelCajon? {
        if (!_abriendo.compareAndSet(expect = false, update = true)) return AvisoDelCajon(EN_CAMINO, error = false)
        val localId = UUID.randomUUID().toString()
        val toque = System.nanoTime()
        val llave = "cajon:$localId"
        var mandada = false
        try {
            when (pin.autorizar(llave, ABRIR_CAJON_SIN_VENTA, permisos.canOpenDrawerWithoutSale, "Para abrir el cajón sin una venta")) {
                is PinAtado.Envio.SinPin, is PinAtado.Envio.ConPin -> Unit
                PinAtado.Envio.SinRed -> return AvisoDelCajon(SIN_RED, error = true)
                PinAtado.Envio.NoMandar -> return if (pin.prendido()) null else AvisoDelCajon(SIN_PERMISO, error = true)
            }
            val venueId = almacen.venueId ?: return null
            val staffId = almacen.userId ?: return null
            // La hora del toque, no la del PIN: el gerente puede tardar dos minutos en llegar (Codex r4 #1). La espera se mide con el cronómetro:
            // si el reloj del aparato se ajusta mientras tanto, restar dos horas distintas daría otra (Codex r5 #1).
            val ocurrioAt = reloj() - (System.nanoTime() - toque) / 1_000_000
            val fila = AperturaSinVentaEntity(localId, venueId, staffId, ocurrioAt)
            // Desde aquí lo suelta la orden, no la pantalla: salir de la mesa con la impresora lenta no deja mandar otra (Codex r1 #2).
            mandada = true
            return alcance.async { try { mandar(impresora, fila) } finally { _abriendo.value = false } }.await()
        } finally {
            pin.olvidar(llave)
            if (!mandada) _abriendo.value = false
        }
    }

    private suspend fun mandar(impresora: SavedPrinter, fila: AperturaSinVentaEntity): AvisoDelCajon {
        try {
            dao.guardar(fila)
        } catch (e: Exception) {
            Log.e(TAG, "No se guardó la apertura: ${e.javaClass.simpleName}")
            return AvisoDelCajon(SIN_DISCO, error = true)
        }
        // Ya se puede subir: el registro es de quién lo tocó y no espera lo que conteste la impresora.
        alcance.launch { subir() }
        return try {
            // Como el recibo del kiosco: la orden corre aparte y aquí sólo se espera el plazo, porque Windows y la Sunmi pueden trabarse sin
            // aceptar la cancelación. Vencido el plazo, la guarda ya no la deja salir: nunca un pulso tarde (Codex r3 #1 y #2).
            val limite = System.nanoTime() + esperaMs * 1_000_000
            val orden = alcance.async {
                withContext(GuardaDelPrimerByte { System.nanoTime() < limite }) { impresoras.openCashDrawer(impresora) }
            }
            try { withTimeout(esperaMs) { orden.await() } } finally { orden.cancel() }
            AvisoDelCajon("Orden enviada al cajón", error = false)
        } catch (e: TimeoutCancellationException) {
            // Pudo haberla recibido: no se dice que falló ni se repite.
            AvisoDelCajon(NO_CONTESTO, error = true)
        } catch (e: Exception) {
            AvisoDelCajon("No se pudo abrir el cajón: ${e.message}", error = true)
        }
    }

    /**
     * Sube lo de la sucursal de la sesión. Nunca repite la orden al cajón: sólo el registro.
     * ponytail: sin espera creciente; lo que no entra se reintenta cada minuto. Si un día se juntan muchas, usar `esperaAntesDeReintentar`.
     */
    internal suspend fun subir() = subiendo.withLock {
        val venueId = almacen.venueId ?: return@withLock
        if (almacen.userId == null || !red.isConnected.value || !red.isServerReachable.value) return@withLock
        try {
            // Si no se puede borrar una ya confirmada, siguen las demás: el SERVIDOR reconoce el reenvío por su `localId` (Codex r3 #3).
            for (fila in dao.porSubir(venueId)) if (enviar(fila)) runCatching { dao.borrar(fila.localId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Quedan aperturas por subir: ${e.javaClass.simpleName}")
        }
    }

    /** `true` sólo si el SERVIDOR confirmó ESTA apertura: un 200 del portal del WiFi no cuenta. Sin red, lanza. */
    @Throws(IOException::class)
    private suspend fun enviar(fila: AperturaSinVentaEntity): Boolean = withContext(Dispatchers.IO) {
        val cuerpo = buildJsonObject {
            put("localId", fila.localId)
            put("openedAt", Instant.ofEpochMilli(fila.ocurrioAt).toString())
            put("staffId", fila.staffId)
        }.toString()
        val request = Request.Builder()
            .url("${ApiConstants.BASE_URL}/mobile/venues/${fila.venueId}/cash-drawer/no-sale-opens")
            // Va de fondo: un 500 de un registro no deja a la caja «Sin conexión», ni un 403 abre una ventana.
            .tag(ColaConReloj::class.java, ColaConReloj)
            .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
            .post(cuerpo.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().use { r ->
            val confirmada = r.isSuccessful && runCatching {
                (Json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["localId"] as? JsonPrimitive)?.contentOrNull
            }.getOrNull() == fila.localId
            if (!confirmada) Log.w(TAG, "El servidor no confirmó una apertura (${r.code})")
            confirmada
        }
    }

    internal companion object {
        const val TAG = "CajonSinVenta"
        const val SIN_PERMISO = "Tu usuario no tiene permiso para abrir el cajón sin una venta. Pide a alguien con permiso que entre con su usuario."
        const val SIN_RED = "Sin conexión no se puede pedir el PIN. Pide a alguien con permiso que entre con su usuario."
        const val EN_CAMINO = "La impresora todavía no contesta la orden anterior."
        const val NO_CONTESTO = "La impresora no contestó. Revisa si el cajón se abrió antes de tocar otra vez."
        const val SIN_DISCO = "No se pudo guardar el registro y el cajón no se abrió. Cierra y vuelve a abrir la app."
    }
}
