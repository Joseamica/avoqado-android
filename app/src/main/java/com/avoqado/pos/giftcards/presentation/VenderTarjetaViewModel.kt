package com.avoqado.pos.giftcards.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PinAtado
import com.avoqado.pos.core.domain.pinAtado
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import javax.inject.Inject

@HiltViewModel class VenderTarjetaViewModel @Inject constructor(
    private val repo: GiftCardsRepository,
    private val store: SolicitudesDeTarjetaStore,
    private val almacen: SecureStorage,
    private val red: ConnectivityMonitor,
    /**
     * Task 16 (hz:de3ca3e4:D1): la puerta de la caja ANTES de crear la orden de la venta (M3). Default null = sin puerta (pruebas que
     * arman el VM a mano); Hilt y Guice inyectan siempre el singleton.
     */
    private val puertaDeLaCaja: com.avoqado.pos.cashdrawer.data.PuertaDelCobro? = null,
    /** Permisos 4e-3 (hz:1c2e2347:D7): quién vende, el interruptor «PIN de gerente» y su teclado. null (pruebas viejas) = como siempre. */
    private val roles: com.avoqado.pos.core.domain.RoleManager? = null,
    tpvSettings: com.avoqado.pos.tpvsettings.data.TpvSettingsRepository? = null,
    coordinador: com.avoqado.pos.core.data.network.ManagerOverrideCoordinator? = null,
) : ViewModel() {
    private val hojaDeLaCaja = puertaDeLaCaja?.let { com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja(it, viewModelScope) }

    /** La hoja «Abrir caja «X»» o el aviso «La caja «X» está cerrada…» antes de crear la venta de tarjetas. */
    val puertaDeLaCajaEnPantalla: kotlinx.coroutines.flow.StateFlow<com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja.Estado?> =
        hojaDeLaCaja?.estado ?: MutableStateFlow(null)

    fun abrirCajaDesdeLaVenta(fondoCents: Int, papel: com.avoqado.pos.cashdrawer.data.PedidoDelPapel) { hojaDeLaCaja?.abrir(fondoCents, papel) }

    /** Cerrar la hoja o el aviso: no se creó la orden y el formulario queda como estaba. */
    fun cerrarPuertaDeLaCaja() { hojaDeLaCaja?.descartar() }

    /** Permisos 4e-3 (hz:1c2e2347:D7): el PIN del gerente atado a ESTA venta (su llave y su total) y a quien lo pidió, como en 4e-2. */
    private val pin = pinAtado(coordinador, tpvSettings, almacen, red)

    sealed interface Estado {
        data object Editando : Estado
        /** Permisos 4e-3 (hz:1c2e2347:D7): el gerente teclea su PIN. Todavía no ha salido nada, pero el formulario y otro toque esperan. */
        data object Autorizando : Estado
        data object Enviando : Estado
        data class Error(val texto: String) : Estado
        /** vc-r5 #4: el cobro de la cuenta usa la caja que el aparato tenga AL COBRAR, como Square: la venta no guarda la suya. */
        data class Cobro(val orderId: String) : Estado
        data class ResultadoPendiente(val orderId: String) : Estado
        val enCurso: Boolean get() = this == Autorizando || this == Enviando
    }
    private val valor = MutableStateFlow<Estado>(Estado.Editando)
    val estado = valor.asStateFlow()
    private val campos = MutableStateFlow(FormularioDeVenta(listOf(SobreEnFormulario(null, "PRINTED", "", "", "", "")), ""))
    val formulario = campos.asStateFlow()
    val solicitudes = store.solicitudes
    val conectado = red.isConnected
    val servidor = red.isServerReachable
    val cambiosDeAjustes = repo.cambiosDeAjustes
    fun ajustesVigentes(venueId: String): AjustesDeTarjetas? = repo.ajustesParaEntrada(venueId)
    val conservaOperacion: Boolean get() = bloqueado || valor.value is Estado.Cobro || valor.value is Estado.ResultadoPendiente ||
        solicitudes.value.any { it.venueId == (venue ?: almacen.venueId) && it.tipo == "GIFT_CARD_SALE" }
    var llave: String = UUID.randomUUID().toString()
        private set
    private var venue: String? = null
    private var ajustes: AjustesDeTarjetas? = null
    val bloqueado: Boolean get() = valor.value.enCurso || pendiente() != null
    /** Ya salió o quedó guardada. Mientras el gerente teclea no ha salido nada: el formulario se sigue viendo y no hay qué reintentar. */
    val reintenta: Boolean get() = bloqueado && valor.value != Estado.Autorizando
    private fun pendiente() = venue?.let { v -> store.delNegocio(v).firstOrNull { it.llave == llave } }
    fun alAbrir(venueId: String, ajustes: AjustesDeTarjetas) {
        if (venue != null) return
        venue = venueId; this.ajustes = ajustes
    }
    fun cambiar(nuevo: FormularioDeVenta) {
        if (bloqueado || nuevo == campos.value) return
        campos.value = nuevo
        llave = UUID.randomUUID().toString()
        valor.value = Estado.Editando
    }
    fun reanudar(llave: String): Boolean {
        if (valor.value.enCurso) return false
        val v = venue ?: return false
        if (store.delNegocio(v).none { it.llave == llave && it.tipo == "GIFT_CARD_SALE" }) return false
        this.llave = llave
        valor.value = Estado.Editando
        return true
    }
    private fun mostrarCuenta(venueId: String, orderId: String, estados: List<String?>) {
        if (almacen.venueId != venueId) { valor.value = Estado.Error(TextosDeTarjetas.SIN_RED); return }
        valor.value = when {
            estados.isNotEmpty() && estados.all { it == "ACTIVE" } -> Estado.ResultadoPendiente(orderId)
            estados.isNotEmpty() && estados.all { it == "DEACTIVATED" } -> {
                if (!store.quitar(llave)) Estado.Error(TextosDeTarjetas.NO_SE_PUDO_GUARDAR)
                else { llave = UUID.randomUUID().toString(); Estado.Editando }
            }
            else -> Estado.Cobro(orderId)
        }
    }
    // La pantalla puede dejar de esperar; la creación conserva su dueño hasta terminar.
    internal suspend fun cobrarDesdePantalla() = viewModelScope.async(start = CoroutineStart.UNDISPATCHED) { cobrar() }.await()

    suspend fun cobrar() {
        if (valor.value.enCurso) return
        val v = venue ?: return
        if (almacen.venueId != v || !red.isConnected.value || !red.isServerReachable.value) {
            valor.value = Estado.Error(TextosDeTarjetas.SIN_RED); return
        }
        val estabaGuardada = pendiente() != null
        val a = (if (estabaGuardada) ajustes else repo.ajustesParaEntrada(v)) ?: return
        // 🔴 Task 16 (M3): la venta NUEVA pasa por la puerta de la caja ANTES de crear su orden (el SERVIDOR le asigna turno con la caja
        // del aparato al crearla). Una ya guardada sigue su camino: su orden ya existe o ya salió. Al abrir, la venta sigue sola.
        val hoja = hojaDeLaCaja
        if (!estabaGuardada && hoja != null && hoja.revisar(llave) { cobrarDesdePantalla() } == null) return
        val llaveEnVuelo = llave
        if (!store.enVueloDeEsteProceso.add(llaveEnVuelo)) return
        try {
            if (llave != llaveEnVuelo) return
            val previa = pendiente()
            if (estabaGuardada && previa == null) return
            if (previa != null && previa.tipo != "GIFT_CARD_SALE") return
            if (previa == null && (!a.vende || !a.sale.sellable || campos.value.invalidos(a).isNotEmpty())) return
            if (previa?.orderId != null) {
                valor.value = Estado.Enviando
                when (val r = repo.cuenta(v, previa.orderId)) {
                    is Respuesta.Ok -> mostrarCuenta(v, previa.orderId, r.valor.sobres.map { it.status })
                    is Respuesta.Rechazo -> valor.value = Estado.Error(r.fallo.message ?: TextosDeTarjetas.SIN_RED)
                    Respuesta.SinRespuesta -> valor.value = Estado.Error(TextosDeTarjetas.SIN_RED)
                }
                return
            }
            val sello = pin.sello()
            val s = previa ?: run {
                valor.value = Estado.Autorizando
                val autor = almacen.userId
                if (autor.isNullOrBlank()) { valor.value = Estado.Error(TextosDeTarjetas.SIN_PERMISO_VENDER); return }
                val nombre = listOfNotNull(almacen.userFirstName, almacen.userLastName).joinToString(" ").trim()
                val total = campos.value.sobres.sumOf { (it.montoCents ?: 0).toLong() }
                // Con el PIN apagado sale como siempre, y el SERVIDOR dice si falta el permiso.
                val autorizacion = when (val envio = pin.autorizar(LlavesDeTarjetas.vender(llave, total), "giftCards:sell",
                    (roles?.canSellGiftCards ?: true) || !pin.prendido(), LlavesDeTarjetas.textoDeVender(total))) {
                    PinAtado.Envio.SinPin -> null
                    is PinAtado.Envio.ConPin -> envio.token
                    PinAtado.Envio.SinRed -> {
                        valor.value = Estado.Error(com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.PIN_SIN_RED); return
                    }
                    PinAtado.Envio.NoMandar -> { valor.value = Estado.Editando; return }
                }
                // Mientras el gerente tecleaba pudo cambiar la sucursal o la venta: lo autorizado era para la de antes.
                if (almacen.venueId != v || llave != llaveEnVuelo) { valor.value = Estado.Editando; return }
                SolicitudDeTarjeta(tipo = "GIFT_CARD_SALE", llave = llave, venueId = v,
                    creadaEn = System.currentTimeMillis(), cuerpo = campos.value.cuerpo(llave, autor, nombre, autorizacion),
                    iniciadoPor = autor, iniciadoPorNombre = nombre).also {
                    if (!store.guardar(it)) { valor.value = Estado.Error(TextosDeTarjetas.NO_SE_PUDO_GUARDAR); return }
                }
            }
            valor.value = Estado.Enviando
            // Una venta con PIN, nueva o guardada, sale con la sesión de quien toca o no sale.
            val conPin = autorizacionDelCuerpo(s.cuerpo) != null
            val r = repo.vender(v, s.cuerpo, sello.takeIf { conPin })
            // Entró o salió alguien con la petición en camino: su respuesta no se pinta y sus PIN se tiran. Si la venta entró, su folio sí
            // se guarda (a quien entró ese PIN no le sirve para volver a preguntarlo); si no, la resuelve el recuperador.
            if (conPin && pin.sello() != sello) {
                if (r is Respuesta.Ok) store.anotarOrden(s.llave, r.valor.orderId, r.valor.orderNumber)
                pin.olvidarTodo(); valor.value = Estado.Editando; return
            }
            // Una respuesta definitiva gasta el PIN; el 429 frena antes de gastarlo y sin respuesta se queda para el siguiente toque.
            if (r is Respuesta.Ok || r is Respuesta.Rechazo && r.fallo.http != 429) pin.olvidarTodo()
            when (r) {
                is Respuesta.Ok -> {
                    if (!store.anotarOrden(llave, r.valor.orderId, r.valor.orderNumber)) {
                        valor.value = Estado.Error(TextosDeTarjetas.NO_SE_PUDO_GUARDAR); return
                    }
                    mostrarCuenta(v, r.valor.orderId, r.valor.sobres.map { it.status })
                }
                is Respuesta.Rechazo -> {
                    // Permisos 4e-3 (hz:1c2e2347:D7): el PIN es de quien empezó la venta. Si toca otra persona no se borra: ella la retoma.
                    if (r.fallo.code == "AUTORIZACION_NO_SIRVE" && s.iniciadoPor != almacen.userId) {
                        valor.value = Estado.Error(TextosDeTarjetas.ventaDeOtraPersona(s.iniciadoPorNombre)); return
                    }
                    // El 401 y el 429 frenan antes de procesar: la venta se queda guardada, con su PIN.
                    if (r.fallo.http !in setOf(401, 429)) store.quitar(llave)
                    val texto = when {
                        r.fallo.http == 401 -> TextosDeTarjetas.SIN_RED
                        r.fallo.http == 403 && r.fallo.code == null && !r.fallo.sinAcceso -> TextosDeTarjetas.SIN_PERMISO_VENDER
                        else -> r.fallo.message ?: TextosDeTarjetas.SIN_RED
                    }
                    valor.value = Estado.Error(texto)
                }
                Respuesta.SinRespuesta -> valor.value = Estado.Error(TextosDeTarjetas.SIN_RED)
            }
        } finally { store.enVueloDeEsteProceso.remove(llaveEnVuelo) }
    }
}
