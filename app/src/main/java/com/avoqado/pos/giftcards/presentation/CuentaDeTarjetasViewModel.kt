package com.avoqado.pos.giftcards.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.domain.PinAtado
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.pinAtado
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.LlavesDeTarjetas
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.transactions.data.DesenlaceDeReembolso
import com.avoqado.pos.transactions.data.PendingRefund
import com.avoqado.pos.transactions.data.RefundPendingStore
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.transactions.data.RefundRepository
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import java.util.UUID

@HiltViewModel
class CuentaDeTarjetasViewModel @Inject constructor(
    private val repo: GiftCardsRepository,
    private val ordenes: OrdersRepository,
    private val transacciones: TransactionRepository,
    private val almacen: SecureStorage,
    val roles: RoleManager,
    private val red: ConnectivityMonitor,
    val refundRepository: RefundRepository,
    val terminalPaymentService: TerminalPaymentService,
    val ajustes: TpvSettingsRepository,
    private val reembolsos: RefundPendingStore,
    /** Permisos 4e-3 (hz:1c2e2347:D7): el teclado del PIN del gerente. null (pruebas viejas) = apagado, como siempre. */
    coordinador: ManagerOverrideCoordinator? = null,
): ViewModel() {
    /** Permisos 4e-3 (hz:1c2e2347:D7): el PIN del gerente atado a UNA ventana (su `operationKey`) y a quien lo pidió, como en 4e-2. */
    private val pin = pinAtado(coordinador, ajustes, almacen, red)
    private val valor = MutableStateFlow<CuentaDeTarjetas?>(null)
    val cuenta = valor.asStateFlow()
    private val pagos = MutableStateFlow<List<Transaction>>(emptyList())
    val pagosPorDevolver = pagos.asStateFlow()
    private val sinConfirmarValor = MutableStateFlow<PendingRefund?>(null)
    /** hz:801a9cf9:D2: el reembolso de esta venta que se quedó sin respuesta. Mientras siga, no se hace otro ni se libera la cancelación. */
    val sinConfirmar = sinConfirmarValor.asStateFlow()
    private val avisoValor = MutableStateFlow<String?>(null)
    val aviso = avisoValor.asStateFlow()
    private val avisoDeVentanaValor = MutableStateFlow<String?>(null)
    /** Sólo lo que nació en la ventana abierta: lo que ya decía la página («Ahora reembolsa completo…») la contradiría. */
    val avisoDeVentana = avisoDeVentanaValor.asStateFlow()
    private val ocupacion = MutableStateFlow(false)
    val ocupado = ocupacion.asStateFlow()
    private val exitoValor = MutableStateFlow<String?>(null)
    val exito = exitoValor.asStateFlow()
    val conectado = red.isConnected
    val servidor = red.isServerReachable
    private data class Contexto(val venue: String, val usuario: String, val orden: String, val generacion: Long)
    private var generacion = 0L
    private var contexto: Contexto? = null
    /** Una ventana es UNA operación: su llave y, al liberar, la cancelación que se revisó. */
    private data class Ventana(val liberar: Boolean, val operationKey: String, val desde: String?) {
        /** Ya salió algo de ella: al acabar, la cuenta se relee UNA vez, conteste lo que conteste el SERVIDOR. */
        var salio = false
    }
    private var dialogo: Ventana? = null
    private var dialogoTerminado = false
    /** hz:801a9cf9:D2: la canceló ESTA ventana. Con un «no», que otra caja la tenga en curso no abre aquí la hoja de reembolso. */
    var laCancelo = false
        private set
    /** El trabajo que tiene abierto el teclado del gerente. Al irse la pantalla (salir o girar la tableta) se va con ella: su PIN no serviría. */
    private var conTeclado: Job? = null
    fun vigente(): Boolean = contexto?.let(::vigente) == true
    private fun vigente(c: Contexto) = contexto == c && almacen.venueId == c.venue && almacen.userId == c.usuario
    val puedeCancelar: Boolean get() = vigente() && roles.canReadGiftCards && roles.canManageGiftCards && valor.value?.cancel?.allowed == true
    val puedeLiberar: Boolean get() = vigente() && roles.canReadGiftCards && roles.canManageGiftCards && valor.value?.cancel?.reason == "IN_PROGRESS"
    // Permisos 4e-3 (hz:1c2e2347:D7): sin el permiso también se ofrecen si un gerente puede poner su PIN. Apagado, como siempre.
    private val ofrece: Boolean get() = vigente() && roles.canReadGiftCards && (roles.canManageGiftCards || pin.prendido())
    val muestraCancelar: Boolean get() = ofrece && valor.value?.cancel?.allowed == true
    val muestraLiberar: Boolean get() = ofrece && valor.value?.cancel?.reason == "IN_PROGRESS"
    /** La ventana ya no sirve: se hizo, hubo un 409, volvió la misma persona o la cerraron a medio intento. La pantalla la cierra con esto. */
    val ventanaTerminada: Boolean get() = dialogoTerminado
    val confirmacion: String? get() = valor.value?.let {
        TextosDeTarjetas.cancelarVentaConfirmacion(it.orderNumber,it.sobres.size,it.sobres.sumOf { s -> s.monto.aCentavos() })
    }
    fun abrir(orderId: String): Job {
        val venue = almacen.venueId
        val usuario = almacen.userId
        if (contexto?.let { it.orden != orderId || it.venue != venue || it.usuario != usuario } != false) {
            cerrar()
            if (!venue.isNullOrBlank() && !usuario.isNullOrBlank()) contexto = Contexto(venue,usuario,orderId,generacion)
        }
        return refrescar()
    }
    private fun enLinea(): Boolean {
        if (conectado.value && servidor.value) return true
        avisoValor.value = TextosDeTarjetas.SIN_RED
        return false
    }
    private fun terminado() = Job().apply { complete() }
    fun refrescar(): Job {
        val c = contexto ?: return terminado()
        if (!vigente(c) || ocupacion.value) return terminado()
        if (!roles.canReadGiftCards) {
            valor.value=null;pagos.value=emptyList()
            avisoValor.value=TextosDeTarjetas.SIN_PERMISO_CONSULTAR
            return terminado()
        }
        return operar(c) { leerCuenta(c) }
    }
    /** [d]: su ventana. Si la cerraron a medio intento y de ella salió algo, la cuenta se relee aquí al acabar: nadie más lo haría. */
    private fun operar(c: Contexto, d: Ventana? = null, accion: suspend () -> Unit): Job {
        ocupacion.value=true
        return viewModelScope.launch(start=CoroutineStart.UNDISPATCHED) {
            try { accion();if (d?.salio == true && dialogo != d && !dialogoTerminado && vigente(c)) terminarVentana(c) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (vigente(c)) { pagos.value=emptyList();avisarEnVentana("No se pudo comprobar esta operación. Reintenta.") }
            } finally { if (contexto == c) ocupacion.value=false }
        }
    }
    /** Permisos 4e-3 (hz:1c2e2347:D7): la página sólo ofrece lo que acaba de leer: lo de antes se olvida al empezar. */
    private suspend fun leerCuenta(c: Contexto) {
        valor.value=valor.value?.let { it.copy(cancel=it.cancel.copy(allowed=false,desde=null)) }
        pagos.value=emptyList()
        val sabido=ReembolsoEnPantalla.sabido(almacen.generacion)
        val guardado=reembolsos.deLaSucursal(c.venue).firstOrNull { it.orderId == c.orden && it.idempotencyKey != sabido }
        if (!vigente(c)) return
        sinConfirmarValor.value=guardado
        if (!enLinea()) return
        val r = repo.cuenta(c.venue,c.orden)
        if (!vigente(c)) return
        when (r) {
            is Respuesta.Ok -> {
                if (r.valor.orderId != c.orden) { valor.value=null;avisoValor.value=TextosDeTarjetas.CUENTA_NO_ENCONTRADA;return }
                valor.value=r.valor
                avisoValor.value=r.valor.cancel.message
                // Con el PRIMER reembolso el SERVIDOR ya la da por cancelada: si se pagó en dos cobros, falta el otro (hz:801a9cf9:D2).
                val cancelada=ofrece && r.valor.cancel.reason == "ALREADY_CANCELLED"
                if ((muestraLiberar || cancelada) && guardado == null) prepararDevoluciones(c,cancelada)
            }
            // Sin aviso, la pantalla no enseña «Volver a consultar la cuenta».
            else -> avisoValor.value=(r as? Respuesta.Rechazo)?.fallo?.message?.ifBlank { null } ?: "No se pudo consultar la cuenta. Reintenta."
        }
    }
    private suspend fun prepararDevoluciones(c: Contexto, cancelada: Boolean) {
        if (!cancelada) avisoValor.value=TextosDeTarjetas.DEVUELVE_COMPLETO
        if (!enLinea()) return
        // D22: `fetchOrderDetail` lanza si no se pudo saber; aquí sigue contando como no tener los cobros.
        val detalle=try { ordenes.fetchOrderDetail(c.orden) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        if (!vigente(c)) return
        val lista=detalle?.takeIf { it.id == c.orden }?.payments
        if (lista == null) { avisoValor.value="No se pudieron consultar todos los cobros. Reintenta antes de reembolsar.";return }
        val completos=mutableListOf<Transaction>()
        for (pago in lista.filter { it.status == "COMPLETED" }.distinctBy { it.id }) {
            if (!enLinea()) return
            val tx=transacciones.fetchTransactionDetail(pago.id)
            if (!vigente(c)) return
            if (tx == null || tx.id != pago.id) { avisoValor.value="No se pudieron consultar todos los cobros. Reintenta antes de reembolsar.";return }
            if (tx.remainingRefundable.aCentavos() > 0) completos.add(tx)
        }
        if (!vigente(c)) return
        pagos.value=completos
        if (cancelada && completos.isNotEmpty()) avisoValor.value=TextosDeTarjetas.FALTA_DEVOLVER
    }
    fun abrirDialogo(liberar: Boolean = false) {
        val desde=valor.value?.cancel?.desde
        if (ocupacion.value || !(if (liberar) muestraLiberar && desde != null else muestraCancelar)) return
        dialogo=Ventana(liberar,UUID.randomUUID().toString(),desde)
        dialogoTerminado=false;laCancelo=false;avisoDeVentanaValor.value=null
    }
    /**
     * Permisos 4e-3 (hz:1c2e2347:D7): si de la ventana salió algo y no había terminado, la cuenta se relee y devuelve ese trabajo.
     * A medio intento no: lo hace `operar` al acabar, y `dialogoTerminado` se queda para que la pantalla se entere.
     */
    fun cerrarDialogo(): Job? {
        val salio=dialogo?.salio == true
        dialogo=null
        return if (salio && !dialogoTerminado && !ocupacion.value) refrescar() else null
    }
    /** Lo dicen la ventana y la página: ésta, hasta que la cuenta se relea. */
    private fun avisarEnVentana(texto: String?) { avisoValor.value=texto;avisoDeVentanaValor.value=texto }
    private fun rechazo(fallo: FalloDeTarjeta, conPin: Boolean) {
        avisarEnVentana(when {
            fallo.http != 403 || fallo.code != null -> fallo.message
            // Permisos 4e-3 (hz:1c2e2347:D7): la petición con PIN no abre el aviso global (`X-Avoqado-Local-Error`): se dice aquí.
            conPin -> ServerErrorText.humanize(fallo.message)
            else -> null
        })
    }
    /** Permisos 4e-3 (hz:1c2e2347:D7): esa ventana ya no sirve y la cuenta se relee; [texto] va al final porque releer lo pisa. */
    private suspend fun terminarVentana(c: Contexto, texto: String? = null) {
        dialogoTerminado=true
        leerCuenta(c)
        // Ya cancelada por otra caja: que falte un cobro, o que no se pudo saber, importa más que el «no» de esta ventana.
        val cancelada=valor.value?.cancel?.takeIf { it.reason == "ALREADY_CANCELLED" }
        if (texto != null && vigente(c) && (cancelada == null || avisoValor.value == cancelada.message)) avisoValor.value=texto
    }
    /**
     * Permisos 4e-3 (hz:1c2e2347:D7): manda lo de la ventana [d], con el PIN del gerente si a quien toca le falta el permiso; con él, sin
     * token y como siempre. null = no salió nada, o la respuesta ya no es de esta persona, sucursal o venta.
     */
    private suspend fun <T> autorizarYEnviar(c: Contexto, d: Ventana, enviar: suspend (token: String?, sello: Long?) -> Respuesta<T>): Respuesta<T>? {
        val folio=valor.value?.orderNumber
        val llave=if (d.liberar) LlavesDeTarjetas.liberarCancelacion(c.orden,d.operationKey) else LlavesDeTarjetas.cancelarVenta(c.orden,d.operationKey)
        val texto=if (d.liberar) LlavesDeTarjetas.textoDeLiberar(folio) else LlavesDeTarjetas.textoDeCancelar(folio)
        val sello=pin.sello()
        conTeclado=currentCoroutineContext()[Job]
        val envio=try { pin.autorizar(llave,"giftCards:manage",if (d.liberar) puedeLiberar else puedeCancelar,texto) } finally { conTeclado=null }
        val token=when (envio) {
            PinAtado.Envio.SinPin -> null
            is PinAtado.Envio.ConPin -> envio.token
            PinAtado.Envio.SinRed -> { avisarEnVentana(TextosPedidosEnLinea.PIN_SIN_RED);return null }
            PinAtado.Envio.NoMandar -> return null
        }
        // Mientras el gerente tecleaba pudieron cerrar la ventana o abrir otra venta: lo autorizado era para ésta.
        if (!vigente(c) || dialogo != d) return null
        d.salio=true
        val r=enviar(token,sello.takeIf { token != null })
        // Entró o salió alguien con la petición en camino: su respuesta no se pinta y sus PIN se tiran. Si volvió la misma persona, la
        // ventana termina: lo que se revisó en ella pudo cambiar.
        if (token != null && pin.sello() != sello) { pin.olvidarTodo();if (vigente(c)) terminarVentana(c);return null }
        // Con una respuesta definitiva se olvida el PIN (si se gastó lo decide el SERVIDOR). El 429 frena antes de gastarlo y sin respuesta no
        // se sabe: ahí se queda para reintentar en esta ventana.
        if (r is Respuesta.Ok || r is Respuesta.Rechazo && r.fallo.http != 429) pin.olvidar(llave)
        // Codex código 4e-3 r1 #1: que ya hayan cerrado la ventana no tira la respuesta: el SERVIDOR ya contestó.
        if (!vigente(c)) return null
        if (r is Respuesta.Rechazo) {
            rechazo(r.fallo,conPin=token != null)
            // 409: la cuenta ya no es la que enseña la ventana (otra caja la canceló, la devolvió, la liberó…). Cualquier otro se reintenta
            // en ella, si sigue abierta.
            if (r.fallo.http == 409 || dialogo != d) terminarVentana(c,avisoValor.value)
        }
        return r
    }
    fun confirmarCancelacion(): Job? {
        if (!vigente() || !enLinea() || ocupacion.value || !muestraCancelar || dialogoTerminado) return null
        val c=contexto ?: return null
        val d=dialogo?.takeIf { !it.liberar } ?: return null
        exitoValor.value=null
        return operar(c,d) {
            when (autorizarYEnviar(c,d) { token,sello -> repo.cancelarVenta(c.venue,c.orden,d.operationKey,token,sello) }) {
                is Respuesta.Ok -> {
                    // Permisos 4e-3 (hz:1c2e2347:D7): queda en curso, y la relectura trae la fecha que pide «Liberar» o dice que otra caja
                    // ya devolvió.
                    laCancelo=true
                    valor.value=valor.value?.copy(cancel=Cancelacion(false,"IN_PROGRESS"))
                    terminarVentana(c)
                }
                // Sólo en la ventana: al cerrarla, la cuenta releída dice si se hizo.
                Respuesta.SinRespuesta -> avisoDeVentanaValor.value="No se pudo comprobar la cancelación. Reintenta con esta misma ventana."
                is Respuesta.Rechazo, null -> Unit
            }
        }
    }
    fun liberar(confirmado: Boolean): Job? {
        if (!confirmado || !vigente() || !enLinea() || ocupacion.value || !muestraLiberar || dialogoTerminado) return null
        val c=contexto ?: return null
        val d=dialogo?.takeIf { it.liberar } ?: return null
        exitoValor.value=null
        return operar(c,d) {
            when (autorizarYEnviar(c,d) { token,sello -> repo.liberarCancelacion(c.venue,c.orden,d.operationKey,d.desde,token,sello) }) {
                is Respuesta.Ok -> { terminarVentana(c);if (vigente(c)) exitoValor.value="Cancelación liberada" }
                Respuesta.SinRespuesta -> avisoDeVentanaValor.value="No se pudo comprobar la liberación. Reintenta con esta misma ventana."
                is Respuesta.Rechazo, null -> Unit
            }
        }
    }
    /** hz:801a9cf9:D2: el reembolso completo de un cobro, por el mismo camino que los de Ventas. Girar la tableta quita la hoja, pero no lo corta. */
    fun enviarReembolso(pedido: PendingRefund): Deferred<DesenlaceDeReembolso> {
        val sesion=almacen.generacion
        val suyo=pedido.loPide(almacen).copy(orderId=pedido.orderId ?: contexto?.orden)
        return viewModelScope.async { ReembolsoEnPantalla.reembolsar(refundRepository,reembolsos,suyo,sesion,reenvio=false) }
    }
    /** «Confirmar estado»: lo mismo, con su misma llave. Nunca hace otro. */
    fun confirmarReembolso(): Job? {
        val c=contexto?.takeIf(::vigente) ?: return null
        val guardado=sinConfirmarValor.value ?: return null
        val sesion=almacen.generacion
        if (ocupacion.value || !enLinea()) return null
        return operar(c) {
            ReembolsoEnPantalla.reembolsar(refundRepository,reembolsos,guardado,sesion,reenvio=true)
            if (vigente(c)) leerCuenta(c)
        }
    }
    fun consumirExito() { exitoValor.value=null }
    fun cerrar() {
        conTeclado?.cancel()
        generacion++;contexto=null;dialogo=null
        valor.value=null;pagos.value=emptyList();sinConfirmarValor.value=null;avisoValor.value=null
        exitoValor.value=null;ocupacion.value=false
    }
}
