package com.avoqado.pos.printing.data

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.routing.ComandaQueFalta
import com.avoqado.pos.printing.routing.ComandasPendientesRequest
import com.avoqado.pos.printing.routing.ComandasPendientesResponse
import com.avoqado.pos.printing.routing.EstacionQueDebe
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.RenglonQueFalta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * hz:ffa5d034:D3: el GERENTE ve en el panel «Cocina · no imprime desde las 14:32».
 *
 * Manda al SERVIDOR la lista COMPLETA de lo que la libreta debe ([ComandasPendientesStore.foto]) cada vez que cambia, no un evento por
 * comanda: así dos rondas de la misma cuenta no chocan, lo que salió se quita solo y lo que pasó sin internet llega entero al volver. No
 * guarda nada propio: al abrir la app, entrar o cambiar de sucursal ([iniciar]) se manda siempre, también vacía.
 *
 * Corre aparte de imprimir y de cobrar: nunca los espera ni los frena.
 */
@Singleton
class ReporteDePendientes internal constructor(
    private val store: ComandasPendientesStore,
    private val deviceId: () -> String,
    private val haySesion: () -> Boolean,
    private val nombreDeLaImpresora: (stationId: String) -> String?,
    private val subirLista: suspend (venueId: String, lista: ComandasPendientesRequest) -> ComandasPendientesResponse,
    private val reloj: () -> Long = System::currentTimeMillis,
) {
    @Inject
    constructor(
        store: ComandasPendientesStore,
        api: ApiService,
        syncOutbox: SyncOutbox,
        secureStorage: SecureStorage,
        printerService: PrinterService,
    ) : this(
        store = store,
        deviceId = { syncOutbox.deviceId },
        // Mientras el token siga siendo de la sucursal anterior, el SERVIDOR la rechazaría.
        haySesion = { secureStorage.isLoggedIn && !secureStorage.sucursalPorLigar() },
        nombreDeLaImpresora = { id -> printerService.getPrinters(PrinterRole.KITCHEN).firstOrNull { IMPRESORA_DE_LA_CAJA + it.id == id }?.name },
        subirLista = { venueId, lista -> api.reportarComandasPendientes(venueId, lista) },
    )

    private var job: Job? = null
    @Volatile private var rev = 0L

    /** Manda la lista de ahora y sigue pendiente de sus cambios. Llamarlo otra vez (entró alguien, otra sucursal) la vuelve a mandar. */
    @Synchronized
    fun iniciar(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch {
            while (isActive) {
                val foto = store.foto.value
                val quedo = foto != null && haySesion() && reportar(foto)
                val espera = when {
                    foto == null -> null
                    !quedo -> REINTENTO_MS
                    foto.pendientes.isEmpty() -> null
                    else -> LATIDO_MS
                }
                if (espera == null) store.foto.first { it != foto } else withTimeoutOrNull(espera) { store.foto.first { it != foto } }
            }
        }
    }

    private suspend fun reportar(foto: ComandasPendientesStore.Foto): Boolean = try {
        val estaciones = estacionesQueDeben(foto.pendientes, reloj(), nombreDeLaImpresora)
        suspend fun intento(): Boolean {
            rev = maxOf(rev + 1, reloj())
            val r = withTimeout(TOPE_MS) { subirLista(foto.venueId, ComandasPendientesRequest(deviceId(), rev, estaciones)) }.data
            // El reloj de este aparato se atrasó: se sigue desde la revisión del SERVIDOR.
            if (!r.accepted) rev = maxOf(rev, r.rev)
            return r.accepted
        }
        intento() || intento()
    } catch (e: CancellationException) {
        // El tope también es una cancelación: sólo la de verdad (se cerró la app o se reinició el reportero) sale de aquí.
        if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
        false
    } catch (e: Exception) {
        // Quien opera no tiene el permiso: insistir cada minuto sólo llenaría la bitácora del dueño. Se manda al cambiar la lista o entrar otra persona.
        // El 403 de un intermediario (Cloudflare, un proxy) no habla del permiso: ése sí se reintenta.
        val sinPermiso = e is retrofit2.HttpException && e.code() == 403 &&
            RespuestaProhibida.esRechazoDeAcceso(e.response()?.errorBody()?.string().orEmpty())
        if (!sinPermiso) Log.w(TAG, "No se pudo reportar lo que debe la cocina: ${e.message}")
        sinPermiso
    }

    internal companion object {
        const val TAG = "ReporteDePendientes"
        const val TOPE_MS = 15_000L
        const val REINTENTO_MS = 60_000L

        /** Mientras deba algo, repite: el SERVIDOR da por callado al aparato a los 10 min (`CALLADO_MS`). */
        const val LATIDO_MS = 5 * 60_000L

        // Los topes del SERVIDOR (`kitchenPendingSchema`): pasarse sería un rechazo para siempre.
        const val MAX_ESTACIONES = 20
        const val MAX_COMANDAS = 20
        const val MAX_RENGLONES = 30

        /** Una entrada por estación, con la comanda más vieja primero; [EstacionQueDebe.total] cuenta también las que ya no caben. */
        fun estacionesQueDeben(
            pendientes: List<ComandasPendientesStore.Debida>,
            ahora: Long,
            nombreDeLaImpresora: (String) -> String?,
        ): List<EstacionQueDebe> = pendientes.sortedBy { it.desde }
            .flatMap { d -> d.trabajo.planes.map { plan -> Triple(nombre(plan.stationId, d.trabajo.config, nombreDeLaImpresora), d, plan) } }
            .groupBy { it.first }
            .entries.take(MAX_ESTACIONES)
            .map { (estacion, suyas) ->
                EstacionQueDebe(
                    station = estacion,
                    total = suyas.size,
                    cause = suyas.firstNotNullOfOrNull { it.second.causa }?.take(500),
                    tickets = suyas.take(MAX_COMANDAS).map { (_, d, plan) ->
                        ComandaQueFalta(
                            orderNumber = d.trabajo.orderNumber.take(120),
                            place = d.trabajo.orderType.take(120).ifBlank { null },
                            ageSeconds = (ahora - d.desde) / 1000,
                            items = plan.lines.take(MAX_RENGLONES).map { RenglonQueFalta(it.productName.take(200), it.quantity) },
                        )
                    },
                )
            }

        private fun nombre(stationId: String?, config: PrintConfig, nombreDeLaImpresora: (String) -> String?): String = when {
            stationId != null && esImpresoraDeLaCaja(stationId) -> nombreDeLaImpresora(stationId)
            stationId == null && config.sinEstacionesDeCocina() -> null
            else -> config.stations.firstOrNull { it.id == stationId }?.name ?: UNROUTED_STATION_LABEL
        }?.trim()?.take(120)?.ifEmpty { null } ?: COCINA_SIN_ESTACIONES
    }
}
