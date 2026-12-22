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
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.transactions.data.RefundRepository
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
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
    /** Permisos 4e-3 (hz:1c2e2347:D7): el teclado del PIN del gerente. null (pruebas viejas) = apagado, como siempre. */
    coordinador: ManagerOverrideCoordinator? = null,
): ViewModel() {
    /** Permisos 4e-3 (hz:1c2e2347:D7): el PIN del gerente atado a UNA ventana (su `operationKey`) y a quien lo pidió, como en 4e-2. */
    private val pin = pinAtado(coordinador, ajustes, almacen, red)
    private val valor = MutableStateFlow<CuentaDeTarjetas?>(null)
    val cuenta = valor.asStateFlow()
    private val pagos = MutableStateFlow<List<Transaction>>(emptyList())
    val pagosPorDevolver = pagos.asStateFlow()
    private val avisoValor = MutableStateFlow<String?>(null)
    val aviso = avisoValor.asStateFlow()
    private val ocupacion = MutableStateFlow(false)
    val ocupado = ocupacion.asStateFlow()
    private val pasoValor = MutableStateFlow<String?>(null)
    val paso = pasoValor.asStateFlow()
    private val exitoValor = MutableStateFlow<String?>(null)
    val exito = exitoValor.asStateFlow()
    val conectado = red.isConnected
    val servidor = red.isServerReachable
    private data class Contexto(val venue: String, val usuario: String, val orden: String, val generacion: Long)
    private var generacion = 0L
    private var contexto: Contexto? = null
    /** Una ventana es UNA operación: su llave y, al liberar, la cancelación que se revisó. */
    private data class Ventana(val liberar: Boolean, val operationKey: String, val desde: String?)
    private var dialogo: Ventana? = null
    private var dialogoTerminado = false
    fun vigente(): Boolean = contexto?.let(::vigente) == true
    private fun vigente(c: Contexto) = contexto == c && almacen.venueId == c.venue && almacen.userId == c.usuario
    val puedeCancelar: Boolean get() = vigente() && roles.canReadGiftCards && roles.canManageGiftCards && valor.value?.cancel?.allowed == true
    val puedeLiberar: Boolean get() = vigente() && roles.canReadGiftCards && roles.canManageGiftCards && valor.value?.cancel?.reason == "IN_PROGRESS"
    // Permisos 4e-3 (hz:1c2e2347:D7): sin el permiso también se ofrecen si un gerente puede poner su PIN. Apagado, como siempre.
    private val ofrece: Boolean get() = vigente() && roles.canReadGiftCards && (roles.canManageGiftCards || pin.prendido())
    val muestraCancelar: Boolean get() = ofrece && valor.value?.cancel?.allowed == true
    val muestraLiberar: Boolean get() = ofrece && valor.value?.cancel?.reason == "IN_PROGRESS"
    /** Lo de la ventana ya se resolvió: se hizo, o la cancelación cambió mientras se revisaba. La pantalla la cierra con esto. */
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
            valor.value=null;pagos.value=emptyList();pasoValor.value=null
            avisoValor.value=TextosDeTarjetas.SIN_PERMISO_CONSULTAR
            return terminado()
        }
        if (!enLinea()) return terminado()
        return operar(c) { leerCuenta(c) }
    }
    private fun operar(c: Contexto, accion: suspend () -> Unit): Job {
        ocupacion.value=true
        return viewModelScope.launch(start=CoroutineStart.UNDISPATCHED) {
            try { accion() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (vigente(c)) { pagos.value=emptyList();avisoValor.value="No se pudo comprobar esta operación. Reintenta." }
            } finally { if (contexto == c) ocupacion.value=false }
        }
    }
    private suspend fun leerCuenta(c: Contexto) {
        if (!enLinea()) return
        val r = repo.cuenta(c.venue,c.orden)
        if (!vigente(c)) return
        when (r) {
            is Respuesta.Ok -> {
                if (r.valor.orderId != c.orden) { valor.value=null;pagos.value=emptyList();avisoValor.value=TextosDeTarjetas.CUENTA_NO_ENCONTRADA;return }
                valor.value=r.valor
                pagos.value=emptyList();pasoValor.value=null
                avisoValor.value=r.valor.cancel.message
                if (muestraLiberar) prepararDevoluciones(c)
            }
            is Respuesta.Rechazo -> { pagos.value=emptyList();avisoValor.value=r.fallo.message }
            Respuesta.SinRespuesta -> { pagos.value=emptyList();avisoValor.value="No se pudo consultar la cuenta. Reintenta." }
        }
    }
    private suspend fun prepararDevoluciones(c: Contexto) {
        pasoValor.value="DEVUELVE_COMPLETO"
        avisoValor.value=TextosDeTarjetas.DEVUELVE_COMPLETO
        pagos.value=emptyList()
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
        if (vigente(c)) pagos.value=completos
    }
    fun abrirDialogo(liberar: Boolean = false) {
        val desde=valor.value?.cancel?.desde
        if (ocupacion.value || !(if (liberar) muestraLiberar && desde != null else muestraCancelar)) return
        dialogo=Ventana(liberar,UUID.randomUUID().toString(),desde)
        dialogoTerminado=false
    }
    // `dialogoTerminado` se queda: si cierran la ventana mientras se relee la cuenta, la pantalla igual tiene que enterarse.
    fun cerrarDialogo() { dialogo=null }
    private fun rechazo(fallo: FalloDeTarjeta, conPin: Boolean) {
        avisoValor.value=when {
            fallo.http != 403 || fallo.code != null -> fallo.message
            // Permisos 4e-3 (hz:1c2e2347:D7): la petición con PIN no abre el aviso global (`X-Avoqado-Local-Error`): se dice aquí.
            conPin -> ServerErrorText.humanize(fallo.message)
            else -> null
        }
    }
    /**
     * Permisos 4e-3 (hz:1c2e2347:D7): manda lo de la ventana [d], con el PIN del gerente si a quien toca le falta el permiso; con él, sin
     * token y como siempre. null = no salió nada, o la respuesta ya no es para esta ventana.
     */
    private suspend fun <T> autorizarYEnviar(c: Contexto, d: Ventana, enviar: suspend (token: String?, sello: Long?) -> Respuesta<T>): Respuesta<T>? {
        val folio=valor.value?.orderNumber
        val llave=if (d.liberar) LlavesDeTarjetas.liberarCancelacion(c.orden,d.operationKey) else LlavesDeTarjetas.cancelarVenta(c.orden,d.operationKey)
        val texto=if (d.liberar) LlavesDeTarjetas.textoDeLiberar(folio) else LlavesDeTarjetas.textoDeCancelar(folio)
        val sello=pin.sello()
        val token=when (val envio=pin.autorizar(llave,"giftCards:manage",if (d.liberar) puedeLiberar else puedeCancelar,texto)) {
            PinAtado.Envio.SinPin -> null
            is PinAtado.Envio.ConPin -> envio.token
            PinAtado.Envio.SinRed -> { avisoValor.value=TextosPedidosEnLinea.PIN_SIN_RED;return null }
            PinAtado.Envio.NoMandar -> return null
        }
        // Mientras el gerente tecleaba pudieron cerrar la ventana o abrir otra venta: lo autorizado era para ésta.
        if (!vigente(c) || dialogo != d) return null
        val r=enviar(token,sello.takeIf { token != null })
        // Entró o salió alguien con la petición en camino: su respuesta no se pinta y sus PIN se tiran. Si volvió la misma persona, se relee.
        if (token != null && pin.sello() != sello) { pin.olvidarTodo();if (vigente(c)) leerCuenta(c);return null }
        // Una respuesta definitiva gasta el PIN; el 429 frena antes de gastarlo y sin respuesta se queda para reintentar en esta ventana.
        if (r is Respuesta.Ok || r is Respuesta.Rechazo && r.fallo.http != 429) pin.olvidar(llave)
        if (!vigente(c) || dialogo != d) return null
        if (r is Respuesta.Rechazo) rechazo(r.fallo,conPin=token != null)
        return r
    }
    fun confirmarCancelacion(): Job? {
        if (!vigente() || !enLinea() || ocupacion.value || !muestraCancelar || dialogoTerminado) return null
        val c=contexto ?: return null
        val d=dialogo?.takeIf { !it.liberar } ?: return null
        exitoValor.value=null
        return operar(c) {
            when (autorizarYEnviar(c,d) { token,sello -> repo.cancelarVenta(c.venue,c.orden,d.operationKey,token,sello) }) {
                is Respuesta.Ok -> {
                    dialogoTerminado=true
                    pasoValor.value="DEVUELVE_COMPLETO"
                    // Permisos 4e-3 (hz:1c2e2347:D7): la cuenta se relee: trae la fecha que pide «Liberar», o dice que otra caja ya devolvió.
                    // Si no se puede, queda en curso y sin fecha: «Liberar» espera a «Volver a consultar la cuenta».
                    valor.value=valor.value?.copy(cancel=Cancelacion(false,"IN_PROGRESS"))
                    leerCuenta(c)
                }
                Respuesta.SinRespuesta -> avisoValor.value="No se pudo comprobar la cancelación. Reintenta con esta misma ventana."
                is Respuesta.Rechazo, null -> Unit
            }
        }
    }
    fun liberar(confirmado: Boolean): Job? {
        if (!confirmado || !vigente() || !enLinea() || ocupacion.value || !muestraLiberar || valor.value?.cancel?.desde == null ||
            dialogoTerminado) return null
        val c=contexto ?: return null
        val d=dialogo?.takeIf { it.liberar } ?: return null
        exitoValor.value=null
        return operar(c) {
            when (val r=autorizarYEnviar(c,d) { token,sello -> repo.liberarCancelacion(c.venue,c.orden,d.operationKey,d.desde,token,sello) }) {
                is Respuesta.Ok -> {
                    dialogoTerminado=true
                    pagos.value=emptyList();pasoValor.value=null
                    leerCuenta(c)
                    if (vigente(c) && dialogo == d) exitoValor.value="Cancelación liberada"
                }
                // Permisos 4e-3 (hz:1c2e2347:D7): otra caja resolvió la cancelación que se revisaba (y empezó otra): esta ventana ya no sirve.
                // Su fecha se olvida antes de releer, y el aviso va al final porque releer lo pisa.
                is Respuesta.Rechazo -> if (r.fallo.code == "GIFT_CARD_CANCEL_CHANGED" || r.fallo.code == "GIFT_CARD_BLOCKED") {
                    dialogoTerminado=true
                    valor.value=valor.value?.let { it.copy(cancel=it.cancel.copy(desde=null)) }
                    leerCuenta(c)
                    if (vigente(c)) avisoValor.value=r.fallo.message
                }
                Respuesta.SinRespuesta -> avisoValor.value="No se pudo comprobar la liberación. Reintenta con esta misma ventana."
                null -> Unit
            }
        }
    }
    fun consumirExito() { exitoValor.value=null }
    fun cerrar() {
        generacion++;contexto=null;cerrarDialogo()
        valor.value=null;pagos.value=emptyList();avisoValor.value=null
        pasoValor.value=null;exitoValor.value=null;ocupacion.value=false
    }
}
