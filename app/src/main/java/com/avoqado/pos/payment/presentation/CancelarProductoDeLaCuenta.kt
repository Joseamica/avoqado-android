package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.nuncaSalio
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.textoDePlan
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderDetailItem
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.restanteCents
import com.avoqado.pos.tables.presentation.RenglonEnviadoDialog
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import java.net.SocketTimeoutException
import javax.inject.Inject
import com.avoqado.pos.tables.data.OrderDetail as CuentaLeida

/*
 * hz:97e5caff:D4 · «Cancelar producto» en la cuenta que nació al llegar una cita (Más › Cuentas): lo que se agregó por error.
 *
 * La regla: sale UN renglón, por su propio id, sólo si el SERVIDOR lo ofrece (`sePuedeCancelar`: lo agregado desde el POS, nunca lo
 * reservado) y si la cuenta sigue como la CAJERA la vio (viaja su versión). Repetir la petición no puede quitar otro: por eso no hay llave,
 * cola sin red ni nada que recordar. Ante la duda se vuelve a leer la cuenta y se dice lo que consta.
 */

internal object TextosDeCancelarProducto {
    const val BOTON = "Cancelar producto"
    const val LISTO = "Producto cancelado"
    const val SIN_RED = "Sin conexión: para cancelar un producto necesitas internet"
    const val CON_ABONO = "Esta cuenta ya tiene un pago hecho en caja: para cancelar un producto, primero devuelve ese pago."
    /** hz:14c40593:D14: en efectivo sin internet, o con la terminal sin contestar. */
    const val COBRO_SIN_SUBIR = "Esta cuenta tiene un cobro de esta caja sin subir o por revisar: cancela el producto cuando se resuelva."
    /** No «se canceló»: lo pudo quitar otra caja, o este mismo toque (Codex r1 #5). */
    const val YA_NO_ESTA = "Ese producto ya no está en la cuenta."
    const val YA_SE_COBRO = "Esta cuenta ya se cobró. El producto no se canceló."
    const val SE_CANCELO = "Esta cuenta ya se canceló completa."
    const val EN_DUDA = "No sabemos si se canceló. Tócalo otra vez: no se quita dos veces."
    const val NO_SE_PUDO = "No se pudo cancelar el producto. Inténtalo de nuevo."
    fun cambio(cuenta: CuentaLeida) =
        "Esta cuenta cambió" + restanteCents(cuenta)?.let { ": ahora dice ${formatMoneyFromCents(it)}" }.orEmpty() + ". Cierra esta ventana y revísala antes de cancelar."
}

/** Por qué va en gris, o null si se puede tocar. Sin el permiso no va en gris: al mandarlo sale el PIN del gerente, como en Mesas. */
internal fun porQueNoSeCancela(enLinea: Boolean, conAbono: Boolean, faltaPlan: String?): String? = when {
    faltaPlan != null -> faltaPlan
    !enLinea -> TextosDeCancelarProducto.SIN_RED
    conAbono -> TextosDeCancelarProducto.CON_ABONO
    else -> null
}

/** El «no» del SERVIDOR en llano, o null si no se sabe si se aplicó (sin respuesta, 5xx) o si la cuenta cambió: eso se decide leyéndola. */
private fun motivoDeNoCancelar(error: Throwable): String? {
    if (nuncaSalio(error)) return TextosDeCancelarProducto.SIN_RED
    val http = error as? HttpException ?: return null
    if (http.code() !in 400..499 || http.code() in setOf(408, 425, 429)) return null
    val cuerpo = try { http.response()?.errorBody()?.string() } catch (_: Exception) { null }
    if (cuerpo?.contains("VERSION_CONFLICT") == true) return null
    return ServerErrorText.humanizeCancelacionDeCuentaDesdeCuerpo(cuerpo, TextosDeCancelarProducto.NO_SE_PUDO)
}

@HiltViewModel
class CancelarProductoViewModel @Inject constructor(
    private val repository: TableServiceRepository,
    private val storage: SecureStorage,
    private val planes: PlanManager,
    private val red: ConnectivityMonitor,
    private val cobrosLocales: CobrosLocalesDeLaCuenta,
) : ViewModel() {
    /**
     * La ventana abierta. [version]: la de la cuenta que se tenía a la vista. [terminado]: ya no hay nada que repetir, sólo cerrar y ver la cuenta.
     * [hecho]: ya se canceló; sigue en «Cancelando…» hasta que atrás se vea la cuenta al día (con red lenta quedaba «Producto cancelado» y el
     * producto todavía ahí).
     */
    data class Estado(
        val orderId: String,
        val version: Int?,
        val itemId: String,
        val nombre: String,
        val extras: String? = null,
        val enviando: Boolean = false,
        val aviso: String? = null,
        val terminado: Boolean = false,
        val hecho: Boolean = false,
    )

    private val _estado = MutableStateFlow<Estado?>(null)
    val estado: StateFlow<Estado?> = _estado.asStateFlow()
    private val _cancelado = MutableStateFlow<String?>(null)
    /** La cuenta cuyo producto se acaba de cancelar, para decirlo. */
    val cancelado: StateFlow<String?> = _cancelado.asStateFlow()
    val conectado: StateFlow<Boolean> get() = red.isConnected
    val servidor: StateFlow<Boolean> get() = red.isServerReachable

    init {
        // Otra persona u otra sucursal: la ventana era de quien se fue. Una petición en camino la resuelve el SERVIDOR; la cuenta dirá.
        viewModelScope.launch { storage.generacionDeSesion.drop(1).collect { _estado.value = null; _cancelado.value = null } }
    }

    fun porQueNo(order: OrderDetail, enLinea: Boolean): String? = porQueNoSeCancela(
        enLinea = enLinea,
        // El anticipo pagado en línea no lo frena: lo que lo frena es un pago hecho en la caja.
        conAbono = (order.preBillBalance?.totalPaidCents ?: 0) > (order.pagadoEnLineaCents ?: 0),
        faltaPlan = if (planes.hasFeature(FUNCION)) null else textoDePlan(planes.requiredTierLabel(FUNCION).orEmpty()) { "Incluido en el Plan $it" },
    )

    fun abrir(order: OrderDetail, item: OrderDetailItem) = _estado.update {
        if (it?.enviando == true) it
        else Estado(order.id, order.version, item.id, if (item.quantity > 1) "${item.quantity} × ${item.productName}" else item.productName, item.extras)
    }

    /** Mientras viaja no se cierra: en unos segundos ya se sabe. */
    fun cerrar() = _estado.update { if (it?.enviando == true) it else null }

    fun cancelacionDicha() { _cancelado.value = null }

    fun cancelar(motivo: String) {
        val antes = _estado.value ?: return
        val venue = storage.venueId ?: return
        if (antes.enviando || antes.terminado) return
        val enviando = antes.copy(enviando = true, aviso = null)
        _estado.value = enviando
        viewModelScope.launch {
            // hz:14c40593:D14: ese cobro el SERVIDOR todavía no lo conoce, y quitaría el producto de una cuenta ya cobrada. Sin poder leerlo, tampoco.
            val sinSubir = try { cobrosLocales.hayPendiente(venue, antes.orderId) } catch (e: CancellationException) { throw e } catch (_: Exception) { true }
            if (sinSubir) { _estado.compareAndSet(enviando, antes.copy(aviso = TextosDeCancelarProducto.COBRO_SIN_SUBIR)); return@launch }
            val respuesta = conTope { repository.voidItem(venue, antes.orderId, antes.itemId, motivo, antes.version) }
            val error = respuesta.exceptionOrNull()
            val leida = if (error == null) null else withTimeoutOrNull(TOPE_DE_LA_RELECTURA_MS) { repository.cuentaEnSegundoPlano(venue, antes.orderId) }
            // Si cambió la persona, la ventana ya se cerró y a ella no se le dice nada.
            val sigue = _estado.compareAndSet(enviando, if (error == null) enviando.copy(hecho = true) else sinConfirmar(antes, motivoDeNoCancelar(error), leida))
            if (sigue && error == null) {
                delay(TOPE_DE_LA_RELECTURA_MS)
                cuentaAlDia()
            }
        }
    }

    /** La cuenta de atrás ya se volvió a leer (o no se pudo en 5 s): se cierra y se dice. */
    fun cuentaAlDia() {
        val hecha = _estado.value?.takeIf { it.hecho } ?: return
        if (_estado.compareAndSet(hecha, null)) _cancelado.value = hecha.orderId
    }

    /** Qué se le dice tras una petición que no contestó «sí»: primero lo que consta en la cuenta, luego el «no» del SERVIDOR, y si no, la duda. */
    private fun sinConfirmar(antes: Estado, motivo: String?, leida: CuentaLeida?): Estado {
        fun termina(aviso: String) = antes.copy(aviso = aviso, terminado = true)
        return when {
            leida != null && leida.items.none { it.id == antes.itemId } -> termina(TextosDeCancelarProducto.YA_NO_ESTA)
            leida?.paymentStatus == "PAID" -> termina(TextosDeCancelarProducto.YA_SE_COBRO)
            leida?.status == "CANCELLED" || leida?.status == "DELETED" -> termina(TextosDeCancelarProducto.SE_CANCELO)
            // Con otro toque en duda, este «no» no dice nada del primero si no se pudo leer la cuenta.
            motivo != null && (leida != null || antes.aviso != TextosDeCancelarProducto.EN_DUDA) -> antes.copy(aviso = motivo)
            leida != null && leida.version != antes.version -> termina(TextosDeCancelarProducto.cambio(leida))
            else -> antes.copy(aviso = TextosDeCancelarProducto.EN_DUDA)
        }
    }

    /** El PIN del gerente se teclea DENTRO de la petición (`ForbiddenInterceptor`): sin el permiso no se le pone tope, ya lo tiene el teclado. */
    private suspend fun conTope(peticion: suspend () -> Result<Int?>): Result<Int?> =
        if (!RoleManager(storage).hasVenuePermission("orders:void")) peticion()
        else withTimeoutOrNull(TOPE_DEL_ENVIO_MS) { peticion() } ?: Result.failure(SocketTimeoutException("Sin respuesta en $TOPE_DEL_ENVIO_MS ms"))

    private companion object {
        /** La que pide el SERVIDOR en esa ruta. */
        const val FUNCION = "TABLE_SERVICE"
        const val TOPE_DEL_ENVIO_MS = 15_000L
        const val TOPE_DE_LA_RELECTURA_MS = 5_000L
    }
}

/** Bajo el producto que el SERVIDOR deja cancelar. La razón del gris se dice una vez, en [CancelarProductoEncima]. */
@Composable
internal fun BotonCancelarProducto(order: OrderDetail, item: OrderDetailItem, viewModel: CancelarProductoViewModel) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = { viewModel.abrir(order, item) }, enabled = viewModel.porQueNo(order) == null) { Text(TextosDeCancelarProducto.BOTON) }
    }
}

@Composable
private fun CancelarProductoViewModel.porQueNo(order: OrderDetail): String? {
    val conectado by conectado.collectAsState()
    val servidor by servidor.collectAsState()
    return porQueNo(order, controlDeRedDeCuenta(conectado, servidor, true))
}

/** Bajo la lista de productos: por qué está en gris, la ventana del motivo y lo que se dice al volver. [alCerrar] vuelve a leer la cuenta. */
@Composable
internal fun CancelarProductoEncima(order: OrderDetail, alCerrar: () -> Unit, viewModel: CancelarProductoViewModel = hiltViewModel()) {
    val estado by viewModel.estado.collectAsState()
    val cancelado by viewModel.cancelado.collectAsState()
    val abierta = estado?.takeIf { it.orderId == order.id }
    var estuvoAbierta by rememberSaveable(order.id) { mutableStateOf(false) }
    val volverALeer by rememberUpdatedState(alCerrar)
    LaunchedEffect(abierta != null, abierta?.hecho == true) {
        if (abierta?.hecho == true) {
            estuvoAbierta = false
            volverALeer()
        } else if (abierta != null) estuvoAbierta = true
        else if (estuvoAbierta) {
            estuvoAbierta = false
            volverALeer()
        }
    }
    LaunchedEffect(abierta?.hecho == true, order.version) { if (abierta?.hecho == true && order.version != abierta.version) viewModel.cuentaAlDia() }
    if (order.items.orEmpty().any { it.sePuedeCancelar == true }) viewModel.porQueNo(order)?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    abierta?.let {
        RenglonEnviadoDialog(
            productName = it.nombre, sinAnular = it.aviso.takeIf { _ -> it.terminado }, onDismiss = viewModel::cerrar, onAnular = viewModel::cancelar,
            onCortesia = null, anulando = it.enviando, aviso = it.aviso.takeUnless { _ -> it.terminado }, extras = it.extras,
        )
    }
    if (cancelado == order.id) AvoqadoSuccessToast(message = TextosDeCancelarProducto.LISTO, onDismiss = viewModel::cancelacionDicha)
}
