package com.avoqado.pos.payment.data

import android.content.Context
import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.firmes
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.PasadaConSello
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.payment.data.model.DeOtroCliente
import com.avoqado.pos.payment.data.model.OrderData
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

fun cuentaDeOtroCliente(de: DeOtroCliente) =
    "Esta venta ya estaba guardada a nombre de ${de.name?.takeIf { it.isNotBlank() } ?: "otro cliente"}, no del que elegiste " +
        "(folio ${de.orderNumber.orEmpty()}). Revísala en «Cuentas» antes de capturarla otra vez."

/** Qué pasó al mandar una cuenta de «Pagar después» ([OrderRepository.leerPagarDespues]). */
sealed interface DesenlacePagarDespues {
    /** 2xx con `order.id`: la cuenta EXISTE. [totalCents] null = no se pudo leer su importe. */
    data class Creada(val orderId: String, val totalCents: Int?, val orden: OrderData? = null,
        val motivoRevision: String? = null) : DesenlacePagarDespues
    /** No hubo respuesta (red caída, plazo vencido): la pasada se corta. */
    data object SinRespuesta : DesenlacePagarDespues
    /** Una respuesta que no dice nada de la cuenta (5xx, 408/429, intermediario, 2xx sin `order.id`): sigue pendiente. */
    data class Pendiente(val motivo: String) : DesenlacePagarDespues
    /** 401: la pasada se corta sin gastar intento. */
    data class SesionVencida(val mensaje: String) : DesenlacePagarDespues
    /**
     * Un 4xx de la API a ESTE envío. 🔴 No prueba que la cuenta no exista: un 403 del permiso llega antes de que el SERVIDOR
     * busque la cuenta por su llave, y un envío anterior pudo crearla y perder la respuesta (D3, Codex r4). Por eso un rechazo
     * del REENVÍO sólo devuelve la venta si el SERVIDOR cierra su llave (D9, [CierreDeLlave]).
     */
    /** [codigo]: el `code` de negocio del SERVIDOR (hz:0fd37c8c:D1, Codex r2 #3: distinguir «la cita ya tiene su cuenta»). */
    data class Rechazada(val code: Int, val mensaje: String, val cambios: List<CambioDePrecio>, val codigo: String? = null) : DesenlacePagarDespues
}

/** D9: qué contestó el SERVIDOR al pedirle cerrar la llave de una «Pagar después» (`…/orders/by-external-id/{llave}/release`). */
sealed interface CierreDeLlave {
    /** La cuenta no existe y ya no podrá crearse con esa llave: la venta puede volver a «Carritos guardados». */
    data object Cerrada : CierreDeLlave
    /** La cuenta SÍ existe (un envío anterior la creó). [totalCents] null = ilegible. */
    data class Existe(val orderId: String, val totalCents: Int?, val otroCliente: DeOtroCliente? = null) : CierreDeLlave
    /** Sin red, sin permiso, 5xx o una respuesta ilegible: no se sabe; nada se devuelve. */
    data object NoSeSabe : CierreDeLlave
}

/**
 * Una cuenta de «Pagar después» guardada en el aparato ANTES de mandarla. [id] es la llave de la VENTA (`pay-later:<uuid>`):
 * viaja como `externalId` en el intento en línea y en cada reenvío, así el servidor devuelve la misma cuenta y nunca hay dos.
 */
@Serializable
data class PayLaterRow(
    val id: String,
    val venueId: String,
    val staffId: String,
    val customerId: String,
    val customerName: String,
    /** Lo que vio el cliente. Un 2xx por otro importe queda en [Estado.REVISAR]. */
    val totalEsperadoCents: Int,
    /** El POST de REENVÍO: `isOfflineReplay` y `createdAtLocal` (la venta ya ocurrió, el servidor respeta su precio). */
    val cuerpo: String,
    /** La copia de «Carritos guardados» de la que salió: se retira cuando la cuenta va a existir (R3-1). */
    val carritoGuardadoId: String? = null,
    val creadaEn: Long,
    val estado: Estado = Estado.EN_VUELO,
    val intentos: Int = 0,
    val motivo: String? = null,
    val orderId: String? = null,
    /** [Estado.REVISAR]: lo que registró el servidor; null = no se pudo leer. */
    val totalRegistradoCents: Int? = null,
    /** [Estado.RECUPERAR]: la venta entera, como se guarda en «Carritos guardados» (con su llave). */
    val venta: com.avoqado.pos.pos.data.model.SavedCart? = null,
    /**
     * hz:5e806e4b:D10: quién tenía la sesión al tocar (no es [staffId], el vendedor elegido) y su nombre. La cuenta sube con su sesión.
     * Nulos en las que guardó una versión anterior: suben con la de quien está, como antes.
     */
    val operadorId: String? = null,
    val operadorNombre: String? = null,
) {
    /**
     * - [RECUPERAR] (Codex ANDROID r1 A-4): el servidor NO la creó en línea y la venta no se pudo poner a salvo (carrito ocupado y
     *   «Carritos guardados» sin escribir). Nunca se manda: como venta sin red se saltaría el rechazo de precio. Lleva la venta
     *   ([venta]) y pasa sola a «Carritos guardados» en cuanto se pueda escribir.
     * - [RETIRO_PENDIENTE] (A-5): la cuenta ya existe pero su copia guardada no se pudo retirar. Local: no se manda ni se cuenta;
     *   se borra cuando el retiro se confirma. Mientras, esa copia no se restaura.
     */
    enum class Estado { EN_VUELO, PENDIENTE, RECHAZADA, REVISAR, RECUPERAR, RETIRO_PENDIENTE }

    val porSubir: Boolean get() = estado == Estado.EN_VUELO || estado == Estado.PENDIENTE

    /** Lo que una persona ve en la cuarentena. */
    val paraRevisar: Boolean get() = estado == Estado.RECHAZADA || estado == Estado.REVISAR || estado == Estado.RECUPERAR

    /** La cuenta existe o va a existir: su copia guardada no se puede vender otra vez. */
    val ligaSuCopia: Boolean get() = porSubir || estado == Estado.REVISAR || estado == Estado.RETIRO_PENDIENTE
}

// Cuarentena (mismos textos en iOS).
const val PAGAR_DESPUES_IMPORTE_DESCONOCIDO = "Se registró, pero no se pudo leer su importe"

fun tituloDePagarDespues(fila: PayLaterRow): String =
    "Pagar después · ${fila.customerName} · ${formatMoneyFromCents(fila.totalEsperadoCents)}"

/** hz:5e806e4b:D10: quien la revisa puede no ser quien la hizo. */
fun quienHizoPagarDespues(fila: PayLaterRow): String? = fila.operadorNombre?.takeIf { it.isNotBlank() }?.let { "La hizo $it" }

/** Lo que se dice antes de descartarla. RECHAZADA: su llave no se pudo cerrar, así que la cuenta pudo crearse con la respuesta perdida. */
fun alDescartarPagarDespues(fila: PayLaterRow): String = when (fila.estado) {
    PayLaterRow.Estado.REVISAR -> "La cuenta ya está en el servidor: descartarla sólo la quita de este aparato."
    PayLaterRow.Estado.RECHAZADA -> "No se sabe si esta cuenta llegó al servidor. Antes de descartarla, búscala en Ventas: aquí se borra para siempre."
    else -> "Esta cuenta no llegó al servidor: si la descartas, se borra de este aparato."
}

fun detalleDePagarDespues(fila: PayLaterRow): String? = when (fila.estado) {
    PayLaterRow.Estado.REVISAR -> fila.motivo ?: fila.totalRegistradoCents
        ?.let { "Se registró por ${formatMoneyFromCents(it)}, no por ${formatMoneyFromCents(fila.totalEsperadoCents)}" }
        ?: PAGAR_DESPUES_IMPORTE_DESCONOCIDO
    else -> fila.motivo?.let(ServerErrorText::paraQuienRevisa)
}

/**
 * 🔴 «Pagar después» sin red (27-oct; promesa y diseño v4 en `docs/audit/2026-10-27-pagar-despues-sin-red/`).
 *
 * Fila PROPIA, a propósito: la del efectivo (`pending_payments`) suma su importe al cajón y su reenvío SALDA la cuenta; ésta
 * sólo la crea. Una llave por fila en `SharedPreferences` con `commit()`, y toda mutación bajo [candado]: lee lo de disco,
 * cambia ESTA fila por id y escribe, sin red de por medio (Codex r1 #6: leer la lista → red → reescribirla perdía filas). Lo
 * borrado no revive: un éxito gana a un fallo tardío.
 *
 * La marca [enCurso] es de MEMORIA (R7): la fila EN_VUELO de un intento vivo no se toca; la de un proceso que murió (o de un
 * intento cancelado) no tiene marca y el reenvío la toma — la llave hace seguro mandarla otra vez.
 */
@Singleton
class PayLaterQueue @Inject constructor(
    @ApplicationContext context: Context,
    private val orderRepository: OrderRepository,
    private val secureStorage: SecureStorage,
    private val savedCartsRepository: SavedCartsRepository,
    private val connectivityMonitor: ConnectivityMonitor,
    /** D12: la marca «la abrió aquí» de cada cuenta que este aparato crea (o encuentra creada al cerrar su llave). */
    private val cuentasAbiertasAqui: com.avoqado.pos.orders.data.CuentasAbiertasAqui? = null,
    /** hz:6745134d:D2: «el servidor ya confirmó esta cuenta»; Cuentas se recarga sola con esto. */
    private val avisosDeVentas: com.avoqado.pos.core.data.sync.AvisosDeVentasSubidas = com.avoqado.pos.core.data.sync.AvisosDeVentasSubidas(),
    /**
     * hz:83064746:D5 (Codex r5 #1): las ventas ya pagadas con tarjeta como las ve el servicio de cobros (disco y lo que el disco no
     * aceptó). Hilt y Guice lo inyectan siempre; null sólo en pruebas, que leen el disco.
     */
    private val cobrosConTarjeta: javax.inject.Provider<TerminalPaymentService>? = null,
) {
    private val prefs = context.getSharedPreferences("pagar_despues_pendientes", Context.MODE_PRIVATE).firmes(context)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val candado = Mutex()
    private val drenando = Mutex()
    private val enCurso = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Seam de pruebas: dónde se toca el disco. */
    @androidx.annotation.VisibleForTesting
    internal var io: CoroutineDispatcher = Dispatchers.IO

    private val _filas = MutableStateFlow<List<PayLaterRow>>(emptyList())
    val filas: StateFlow<List<PayLaterRow>> = _filas.asStateFlow()

    /** La sucursal de la sesión. La pone al día [alCambiarLaSesion] (Codex A-8: leerla sólo al cambiar una fila se quedaba vieja). */
    private val sucursal = MutableStateFlow(secureStorage.venueId)

    /** `AppState` la llama cada vez que cambia la sesión (entrar, salir, cambiar de sucursal). */
    fun alCambiarLaSesion() {
        sucursal.value = secureStorage.venueId
        // hz:5e806e4b:D10: volvió quien hizo una venta que el SERVIDOR rechazó: pasa ya a sus «Carritos guardados», no a los 15 min.
        if (filas.value.any { it.estado == PayLaterRow.Estado.RECUPERAR }) CoroutineScope(SupervisorJob() + io).launch { mantenimientoLocal() }
    }

    /**
     * hz:5e806e4b:D10: con qué sesión sale [fila]: la de quien la hizo mientras la caja la tenga; si ya no (o es de una versión anterior),
     * la de quien está (founder, 21-nov: docs/audit/2026-12-25-checador-y-relevo-sin-red).
     */
    private fun selloPara(fila: PayLaterRow): Long = secureStorage.selloDe(fila.operadorId, secureStorage.generacion, en = fila.venueId)

    private fun esDeOtraPersona(fila: PayLaterRow): Boolean = fila.operadorId != null && fila.operadorId != secureStorage.userId

    /** ¿Todavía va a subir sola alguna cuenta que hizo [staffId]? Entonces su sesión se queda en la caja. Lo rechazado espera a una persona. */
    fun faltaSubirDe(staffId: String): Boolean = filas.value.any { it.operadorId == staffId && it.porSubir }

    /** Las de la sucursal de la sesión que una persona tiene que ver (cuarentena). */
    val porRevisarEnLaSucursal: Flow<List<PayLaterRow>> =
        combine(filas, sucursal) { fs, venue -> fs.filter { it.paraRevisar && it.venueId == venue } }

    /** Las de la sucursal de la sesión que esperan subir: suman en «por sincronizar». */
    val porSubir: Flow<Int> = combine(filas, sucursal) { fs, venue -> fs.count { it.porSubir && it.venueId == venue } }

    val porRevisar: Flow<Int> = porRevisarEnLaSucursal.map { it.size }

    init {
        // R2-3/R3-1: al ARRANCAR, sólo local y antes de que nadie pueda restaurarlas, se retiran las copias guardadas de las
        // cuentas que existen o van a existir ([PayLaterRow.ligaSuCopia]; EN_VUELO = la app murió a media petición). Lo que no
        // se pueda retirar sigue ligado (no se restaura) y se reintenta en cada pasada ([mantenimientoLocal]).
        val vivas = leerTodas()
        vivas.filter { it.ligaSuCopia }.forEach { retirarCopia(it.carritoGuardadoId) }
        _filas.value = vivas
    }

    // MARK: - El almacén

    private fun llave(id: String) = "fila:$id"

    private fun leerTodas(): List<PayLaterRow> = prefs.all
        .filterKeys { it.startsWith("fila:") }
        .values.mapNotNull { raw -> (raw as? String)?.let { runCatching { json.decodeFromString<PayLaterRow>(it) }.getOrNull() } }
        .sortedBy { it.creadaEn }

    private fun cambiarClave(id: String, valor: String?): Boolean {
        val editor = prefs.edit()
        if (valor == null) editor.remove(llave(id)) else editor.putString(llave(id), valor)
        return editor.commit()
    }

    /**
     * 🔴 Codex A-2: Android cambia la MEMORIA de las preferencias antes de saber si el disco aceptó el `commit()`. Si no lo
     * aceptó, la memoria vuelve a lo que había: una fila que no está en disco no se publica ni se reenvía.
     */
    private fun escribir(id: String, valor: String?): Boolean {
        val anterior = prefs.getString(llave(id), null)
        if (cambiarClave(id, valor)) return true
        // ponytail: si tampoco esto se confirma, el disco sigue con lo de antes y la memoria ya quedó igual a él.
        cambiarClave(id, anterior)
        return false
    }

    private fun leerEnDisco(id: String): PayLaterRow? =
        prefs.getString(llave(id), null)?.let { runCatching { json.decodeFromString<PayLaterRow>(it) }.getOrNull() }

    private suspend fun <T> conCandado(bloque: () -> T): T = candado.withLock {
        withContext(io) { bloque().also { _filas.value = leerTodas() } }
    }

    suspend fun guardar(fila: PayLaterRow): Boolean {
        // hz:ddfcd1d0:D5: una sucursal que no vende (almacén o ventas apagadas) no guarda ventas «Pagar después», ni sin red.
        if (!secureStorage.avisoSinVentasDe(fila.venueId).isNullOrBlank()) return false
        return conCandado { escribir(fila.id, json.encodeToString(fila)) }
    }

    /** Cambia la fila [id] tal como está AHORA en disco. false si ya no existe (nada revive). */
    suspend fun cambiar(id: String, cambio: (PayLaterRow) -> PayLaterRow): Boolean = conCandado {
        val actual = leerEnDisco(id)
        actual != null && escribir(id, json.encodeToString(cambio(actual)))
    }

    suspend fun borrar(id: String): Boolean = conCandado { escribir(id, null) }

    /** La fila [id] como está AHORA (Codex A-1: nunca una foto tomada antes de otra petición). */
    private suspend fun leer(id: String): PayLaterRow? = candado.withLock { withContext(io) { leerEnDisco(id) } }

    /** false si ya hay un envío vivo de esa cuenta en este proceso. */
    fun marcarEnCurso(id: String): Boolean = enCurso.add(id)

    fun soltar(id: String) {
        enCurso.remove(id)
    }

    // MARK: - El envío

    suspend fun mandar(venueId: String, cuerpo: String): DesenlacePagarDespues {
        val respuesta: OrderRepository.RespuestaCruda
        val desenlace: DesenlacePagarDespues
        try {
            respuesta = orderRepository.enviarPagarDespues(venueId, cuerpo)
            desenlace = OrderRepository.leerPagarDespues(
                respuesta.code, respuesta.contentType, respuesta.ngrokError, respuesta.correlationId, respuesta.body,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Pagar después sin respuesta: ${e.message}")
            return DesenlacePagarDespues.SinRespuesta
        }
        // D12: la marca va ANTES de devolver: quien llama borra la evidencia local (`cerrarAceptada`) después, nunca antes.
        if (desenlace is DesenlacePagarDespues.Creada) {
            cuentasAbiertasAqui?.marcar(venueId, desenlace.orderId)
            avisosDeVentas.subioCuenta(venueId)
        }
        // 🔴 DINERO. hz:f240839f:D14 (Codex r3 a r5): se perdió la respuesta, se cambió de cliente y se reintentó con la misma llave: la
        // deuda es del primero y no se da por enviada a nombre del segundo.
        val deOtro = (desenlace as? DesenlacePagarDespues.Creada)?.orden?.otherCustomer
        if (desenlace is DesenlacePagarDespues.Creada && deOtro != null) return desenlace.copy(motivoRevision = cuentaDeOtroCliente(deOtro))
        // Una cuenta conocida sin prueba de cortesía no es un fallo de red ni un rechazo que diga que no existe.
        return if (desenlace is DesenlacePagarDespues.Creada && CortesiaPersistida.solicitada(cuerpo) &&
            !CortesiaPersistida.confirmada(cuerpo, respuesta.body)) {
            desenlace.copy(motivoRevision = "${CortesiaPersistida.AVISO} Folio: ${desenlace.orderId}.")
        } else desenlace
    }

    // MARK: - La copia guardada (A-5) y la venta por recuperar (A-4): sólo local, nunca se manda nada

    /** Retira la copia [copia] de «Carritos guardados». true si ya no está (o nunca hubo). */
    fun retirarCopia(copia: String?): Boolean =
        copia == null || savedCartsRepository.savedCarts.value.none { it.id == copia } || savedCartsRepository.deleteCart(copia)

    /**
     * La copia [copia] es de una cuenta viva: restaurarla (ni confirmando) la vendería otra vez. Una RECHAZADA también la liga
     * (su «Reintentar» puede crear la cuenta) pero no la retira: si una persona la descarta, la venta sigue en su copia.
     */
    fun copiaLigada(copia: String): Boolean = filas.value.any {
        it.carritoGuardadoId == copia &&
            // RECUPERAR también (Codex r2 #2): su venta se está trasladando a esa misma copia.
            (it.ligaSuCopia || it.estado == PayLaterRow.Estado.RECHAZADA || it.estado == PayLaterRow.Estado.RECUPERAR) ||
            // D3 (29-oct): y la copia que ya se guardó de una RECUPERAR cuyo borrado falló: vendida antes de que la fila se
            // vaya, el traslado la volvería a guardar. Las filas nuevas ya traen ese id en carritoGuardadoId (D3 r2); esto
            // cubre las RECUPERAR escritas por versiones anteriores (venta nueva sin carritoGuardadoId).
            it.estado == PayLaterRow.Estado.RECUPERAR && it.venta?.id == copia
    }

    /** La cuenta [id] ya existe: la fila se borra sólo cuando su copia guardada quedó retirada; si no, espera ese retiro. */
    suspend fun cerrarAceptada(id: String) {
        val fila = leer(id) ?: return
        if (retirarCopia(fila.carritoGuardadoId)) borrar(id) else cambiar(id) { it.copy(estado = PayLaterRow.Estado.RETIRO_PENDIENTE) }
    }

    /**
     * La venta por recuperar va a «Carritos guardados» con su llave, SIEMPRE sobre el id estable de su captura: trasladarla
     * dos veces (el borrado de la fila falló, o la automática y la manual) deja UN solo carrito (Codex r2 #1). La fila se
     * conserva hasta confirmar el traslado: que falte la copia original no prueba que alguien ya la atendió (r2 #2).
     */
    private suspend fun aCarritosGuardados(fila: PayLaterRow): Boolean {
        val venta = fila.venta ?: return false
        // D8 (Codex r1 #2): con la sucursal de SU fila. Las filas de versiones anteriores traen la venta sin sucursal y, en
        // pleno cambio de sucursal, se habría anotado con la que se deja.
        // hz:0fd37c8c:D1 (Codex r1 #2): con el motivo del rechazo, para que la cajera sepa por qué volvió y dónde se cobra.
        val motivo = if (esDeOtraPersona(fila)) detalleDePagarDespues(fila) else fila.motivo
        return savedCartsRepository.saveCart(venta.copy(venueId = venta.venueId ?: fila.venueId, motivoPagarDespues = motivo)) &&
            borrar(fila.id)
    }

    /**
     * «Pasar a carritos guardados» de la cuarentena. Sólo una por recuperar, de esta sucursal. La reclama con la misma marca
     * que la recuperación automática: null = la otra la está trasladando ahora.
     */
    suspend fun pasarACarritosGuardados(id: String): Boolean? {
        if (!marcarEnCurso(id)) return null
        return try {
            leer(id)?.takeIf { it.estado == PayLaterRow.Estado.RECUPERAR && it.venueId == secureStorage.venueId }
                ?.let { aCarritosGuardados(it) } == true
        } finally {
            soltar(id)
        }
    }

    /**
     * Al arrancar y en cada pasada, sin red y SIN mandar nada: retira las copias de las cuentas vivas, borra las filas cuyo
     * retiro ya se confirmó y pasa a «Carritos guardados» las ventas por recuperar. Nunca toca una fila en curso.
     *
     * hz:5e806e4b:D10: la que hizo otra persona se queda en «Operaciones por revisar», con su nombre, hasta que ella vuelva o un gerente la
     * pase: en los carritos de quien está nadie se enteraría de que esa clienta ya no debe.
     */
    suspend fun mantenimientoLocal() {
        for (foto in filas.value) {
            if (!marcarEnCurso(foto.id)) continue
            try {
                val fila = leer(foto.id)
                when {
                    fila == null -> Unit
                    fila.estado == PayLaterRow.Estado.RETIRO_PENDIENTE -> if (retirarCopia(fila.carritoGuardadoId)) borrar(fila.id)
                    fila.ligaSuCopia -> retirarCopia(fila.carritoGuardadoId)
                    fila.estado == PayLaterRow.Estado.RECUPERAR && fila.venueId == secureStorage.venueId && !esDeOtraPersona(fila) ->
                        aCarritosGuardados(fila)
                }
            } finally {
                soltar(foto.id)
            }
        }
    }

    private fun ventaPagadaEn(llave: String): Long? {
        val cobros = cobrosConTarjeta?.get()
            ?: return com.avoqado.pos.payment.domain.VentasCobradasConTarjeta.en(secureStorage.ventasCobradasConTarjetaJson, llave)
        return if (cobros.ventaYaCobrada(llave)) cobros.ventaCobradaEn(llave) else null
    }

    /** Manda una fila YA marcada en curso con su cuerpo de reenvío y deja escrito su desenlace. */
    private suspend fun procesar(fila: PayLaterRow): DesenlacePagarDespues {
        // 🔴 DINERO. hz:83064746:D5 (Codex r4 #1): mientras esperaba en la fila se supo que una tarjeta ya pagó esta venta: no se abre
        // otra cuenta por lo ya cobrado. Se trata como un rechazo: con la llave cerrada vuelve a «Carritos guardados», donde dice «Este
        // carrito ya se cobró con tarjeta…» y no se restaura; si la cuenta ya existía, la revisa una persona, como cualquier rechazo.
        // Codex r8 #1: si su tarjeta sigue en duda (se dejó sin red), antes se le pregunta al SERVIDOR hasta 5 s, como la caja: se
        // espera la consulta, no se corta (r9 #13: la comparte la pantalla de cobro), y su respuesta queda guardada.
        fila.venta?.llaveDeLaMaquina?.let { llave ->
            cobrosConTarjeta?.get()?.takeIf { it.hayDudaDe(llave) }?.let { cobros ->
                val consulta = CoroutineScope(SupervisorJob() + io).launch { cobros.revisarDudasDe(setOf(llave)) }
                kotlinx.coroutines.withTimeoutOrNull(5_000) { consulta.join() }
            }
        }
        fila.venta?.llaveDeLaMaquina
            ?.let(::ventaPagadaEn)
            ?.let { return trasElRechazo(fila, DesenlacePagarDespues.Rechazada(409, com.avoqado.pos.pos.presentation.cart.textoYaCobrado(it), emptyList())) }
        // Va a existir (o ya existe): su copia guardada no se puede volver a fiar. Cubre el intento en línea cancelado.
        retirarCopia(fila.carritoGuardadoId)
        val desenlace = mandar(fila.venueId, fila.cuerpo)
        when (desenlace) {
            is DesenlacePagarDespues.Creada ->
                if (desenlace.motivoRevision == null && desenlace.totalCents == fila.totalEsperadoCents) {
                    cerrarAceptada(fila.id)
                } else {
                    cambiar(fila.id) {
                        it.copy(estado = PayLaterRow.Estado.REVISAR, orderId = desenlace.orderId, totalRegistradoCents = desenlace.totalCents,
                            motivo = desenlace.motivoRevision,
                            intentos = it.intentos + 1)
                    }
                }
            DesenlacePagarDespues.SinRespuesta, is DesenlacePagarDespues.Pendiente -> cambiar(fila.id) {
                it.copy(estado = PayLaterRow.Estado.PENDIENTE, intentos = it.intentos + 1,
                    motivo = (desenlace as? DesenlacePagarDespues.Pendiente)?.motivo ?: "Sin conexión")
            }
            is DesenlacePagarDespues.SesionVencida -> Unit
            // D9 (Codex código r1 #2): lo que se devuelve es el desenlace FINAL: si la cuenta existía, «Reintentar» dice que quedó registrada.
            is DesenlacePagarDespues.Rechazada -> return trasElRechazo(fila, desenlace)
        }
        return desenlace
    }

    /**
     * D9: el SERVIDOR rechazó el reenvío. Si la fila trae su venta, se le pide cerrar la llave: sólo con la llave CERRADA la venta
     * vuelve a «Carritos guardados» (RECUPERAR), sin su llave vieja (fiarla con ella daría 409) ni su marca de cobro iniciado.
     * Si la cuenta existe, es una aceptación cuya respuesta se perdió. Sin saberlo, o con una fila de versión anterior (sin
     * venta), queda RECHAZADA, como antes. Devuelve el desenlace final: `Creada` si la cuenta existía; si no, el rechazo.
     */
    private suspend fun trasElRechazo(fila: PayLaterRow, rechazo: DesenlacePagarDespues.Rechazada): DesenlacePagarDespues {
        val motivo = rechazo.mensaje
        val venta = fila.venta
        val cierre = if (venta == null) CierreDeLlave.NoSeSabe else cerrarLlave(fila)
        when {
            venta != null && cierre == CierreDeLlave.Cerrada -> {
                cambiar(fila.id) {
                    it.copy(
                        estado = PayLaterRow.Estado.RECUPERAR,
                        intentos = it.intentos + 1,
                        motivo = motivo,
                        venta = venta.copy(llavePagarDespues = null, cobroIniciadoEn = null, pagarDespuesSinDesenlace = false),
                    )
                }
                // D1 (full-testing en la SAMSUNG, 31-oct): ya mismo a «Carritos guardados», no hasta la siguiente pasada; mientras,
                // la cajera la veía en «Operaciones por revisar». La fila sigue marcada en curso por quien la mandó. Si no se puede
                // escribir, queda RECUPERAR y la pasa [mantenimientoLocal], como antes.
                // La sucursal se revisa DESPUÉS de releer (Codex D1 r1 #1): leer() suspende y la sesión pudo cambiar mientras.
                // hz:5e806e4b:D10: la de otra persona no: espera a la vista ([mantenimientoLocal]).
                leer(fila.id)?.takeIf { it.estado == PayLaterRow.Estado.RECUPERAR && it.venueId == secureStorage.venueId && !esDeOtraPersona(it) }
                    ?.let { aCarritosGuardados(it) }
            }
            // La cortesía de una cuenta que no creó ESTE envío no se puede comprobar: la revisa una persona, como en el 201.
            cierre is CierreDeLlave.Existe && cierre.otroCliente == null && cierre.totalCents == fila.totalEsperadoCents &&
                !CortesiaPersistida.solicitada(fila.cuerpo) ->
                cerrarAceptada(fila.id)
            cierre is CierreDeLlave.Existe -> cambiar(fila.id) {
                it.copy(estado = PayLaterRow.Estado.REVISAR, orderId = cierre.orderId, totalRegistradoCents = cierre.totalCents,
                    motivo = cierre.otroCliente?.let(::cuentaDeOtroCliente)
                        ?: if (CortesiaPersistida.solicitada(fila.cuerpo)) "${CortesiaPersistida.AVISO} Folio: ${cierre.orderId}." else null,
                    intentos = it.intentos + 1)
            }
            else -> cambiar(fila.id) {
                it.copy(estado = PayLaterRow.Estado.RECHAZADA, intentos = it.intentos + 1, motivo = motivo)
            }
        }
        return if (cierre is CierreDeLlave.Existe) DesenlacePagarDespues.Creada(
            cierre.orderId, cierre.totalCents, motivoRevision = cierre.otroCliente?.let(::cuentaDeOtroCliente),
        ) else rechazo
    }

    private suspend fun cerrarLlave(fila: PayLaterRow): CierreDeLlave = try {
        val r = orderRepository.cerrarLlaveDePagarDespues(fila.venueId, fila.id, fila.customerId)
        OrderRepository.leerCierreDeLlave(r.code, r.contentType, r.ngrokError, r.body)
            // D12: la cuenta existe y la abrió esta llave: se marca antes de que `trasElRechazo` borre la fila.
            .also {
                if (it is CierreDeLlave.Existe) {
                    cuentasAbiertasAqui?.marcar(fila.venueId, it.orderId)
                    avisosDeVentas.subioCuenta(fila.venueId)
                }
            }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Cerrar la llave sin respuesta: ${e.message}")
        CierreDeLlave.NoSeSabe
    }

    /**
     * Sube las filas de la sucursal de la sesión, viejas primero, cada una con la sesión de quien la hizo ([selloPara]). Sin respuesta o
     * con la sesión vencida, en esta pasada se saltan las demás de ESA sesión y lo de otra persona sigue: sin red, `RendirseRapido` la
     * contesta al instante. Una respuesta que no sirve (5xx) deja esa fila pendiente y sigue con la siguiente (un 500 fijo no detiene la cola).
     */
    suspend fun drenar(esperaSuTurno: Boolean = false) {
        if (esperaSuTurno) drenando.lock() else if (!drenando.tryLock()) return
        try {
            // Al cerrar sesión, [stop] cancela a quien llama: la que ya va en camino espera su respuesta y la anota.
            withContext(NonCancellable) { pasada() }
        } finally {
            drenando.unlock()
        }
    }

    private suspend fun pasada(soloDe: String? = null) {
        mantenimientoLocal()
        val venue = secureStorage.venueId ?: return
        val sinContestar = mutableSetOf<Long>()
        for (foto in filas.value.filter { it.porSubir && it.venueId == venue && (soloDe == null || it.operadorId == soloDe) }) {
            if (secureStorage.venueId != venue) return
            if (selloPara(foto) in sinContestar || !marcarEnCurso(foto.id)) continue
            try {
                // Codex A-1: mientras se mandaba otra, un intento en línea pudo rechazarla y soltar su marca. Se relee
                // con la marca ya puesta: si ya no está por subir (o es de otra sucursal), no se manda.
                val fila = leer(foto.id)?.takeIf { it.porSubir && it.venueId == venue } ?: continue
                val sello = selloPara(fila)
                if (!sinSubir(conSuSesion(fila, sello))) continue
                // La caja soltó esa sesión mientras salía (le cambiaron el PIN, se cerró): una vez más, con la de quien está. Con la misma
                // llave: si la anterior sí llegó, el SERVIDOR contesta esa misma cuenta.
                val ahora = selloPara(fila)
                if (ahora == sello || secureStorage.venueId != venue || sinSubir(conSuSesion(fila, ahora))) sinContestar += ahora
            } finally {
                soltar(foto.id)
            }
        }
    }

    private fun sinSubir(d: DesenlacePagarDespues) = d == DesenlacePagarDespues.SinRespuesta || d is DesenlacePagarDespues.SesionVencida

    /** El «no» a lo que hizo otra persona va de fondo: a quien está trabajando no le sale «No tienes permiso» por algo que no hizo. */
    private suspend fun conSuSesion(fila: PayLaterRow, sello: Long): DesenlacePagarDespues =
        withContext(PasadaConSello(sello) + if (esDeOtraPersona(fila)) CargaDeFondo.enElContexto else EmptyCoroutineContext) { procesar(fila) }

    /**
     * hz:5e806e4b:D10: antes de que la caja suelte la sesión de [staffId], intenta subir lo suyo. Como la merma
     * (`WasteSyncCoordinator.vaciarAntesDeCerrarSesion`): el plazo NO retiene la salida, y lo que va en camino no se cancela.
     */
    suspend fun vaciarAntesDeSoltar(staffId: String?, plazoMs: Long = PLAZO_AL_SOLTAR_MS) {
        if (staffId == null || !faltaSubirDe(staffId)) return
        // No hace fila detrás de la pasada en curso (cada cuenta tiene su marca): la de otra persona puede tardar más que el plazo.
        val suya = CoroutineScope(SupervisorJob() + io).launch { pasada(soloDe = staffId) }
        withTimeoutOrNull(plazoMs) {
            suya.join()
            // Y la suya que esa pasada ya traía en camino: su respuesta también se espera.
            while (filas.value.any { it.operadorId == staffId && it.id in enCurso }) delay(50)
        }
    }

    /**
     * «Reintentar» de la cuarentena: la misma llave. null si ya se está mandando, ya no existe, es de otra sucursal (A-8) o no
     * se puede mandar (REVISAR ya existe; RECUPERAR nunca se manda). Sale entero con la sesión de quien lo toca, aunque entre otra persona
     * a la mitad (hz:5e806e4b:D10).
     */
    suspend fun reintentar(id: String): DesenlacePagarDespues? {
        val deQuienLoToca = PasadaConSello(secureStorage.generacion)
        if (!marcarEnCurso(id)) return null
        return try {
            leer(id)?.takeIf { (it.porSubir || it.estado == PayLaterRow.Estado.RECHAZADA) && it.venueId == secureStorage.venueId }
                ?.let { withContext(deQuienLoToca) { procesar(it) } }
        } finally {
            soltar(id)
        }
    }

    /**
     * «Descartar» de la cuarentena (ya confirmado por una persona). Sólo lo que está por revisar, de esta sucursal. Una REVISAR
     * existe en el servidor: sale de la vista, pero su fila espera a que su copia guardada se retire (A-5).
     */
    suspend fun descartar(id: String): Boolean {
        if (!marcarEnCurso(id)) return false
        return try {
            val fila = leer(id)?.takeIf { it.paraRevisar && it.venueId == secureStorage.venueId } ?: return false
            if (fila.estado == PayLaterRow.Estado.REVISAR) {
                cerrarAceptada(id)
                true
            } else {
                borrar(id)
            }
        } finally {
            soltar(id)
        }
    }

    // MARK: - Disparadores (los mismos que la cola del efectivo: arranque, red de vuelta y cada 15 min)

    private var trabajo: Job? = null

    @Synchronized
    fun start() {
        if (trabajo != null) return
        trabajo = CoroutineScope(SupervisorJob() + io).launch {
            // La de la sesión anterior puede seguir esperando su respuesta: si ésta se retirara, lo de quien entra saldría hasta el siguiente tic.
            launch { drenar(esperaSuTurno = true) }
            launch {
                while (isActive) {
                    delay(CADA_MS)
                    // Lo local (retiros y ventas por recuperar) corre con o sin red; lo que se manda, sólo con red.
                    if (connectivityMonitor.isConnected.value) drenar() else mantenimientoLocal()
                }
            }
            PaymentSyncService.alReconectar(
                combine(connectivityMonitor.isConnected, connectivityMonitor.isServerReachable) { red, servidor -> red && servidor },
            ) { drenar() }
        }
    }

    @Synchronized
    fun stop() {
        trabajo?.cancel()
        trabajo = null
    }

    private companion object {
        const val TAG = "🧾 PagarDespues"
        const val CADA_MS = 15L * 60 * 1000
        const val PLAZO_AL_SOLTAR_MS = 3_000L
    }
}
