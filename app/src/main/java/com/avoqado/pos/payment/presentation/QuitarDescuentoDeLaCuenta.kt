package com.avoqado.pos.payment.presentation

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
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
import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta
import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.TableServiceRepository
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

/*
 * hz:2eb4740a:D15 · La cuenta de una cita nace con el descuento que el dueño marcó para la caja, y Más › Cuentas es el único lugar donde se
 * puede quitar. Sale UNA fila, por su propio id: repetirlo no quita otra, así que no hay llave, versión ni cola. Tras todo lo que no sea «sí»
 * se vuelve a leer la cuenta: si ya no lo trae, quedó quitado.
 */

internal object TextosDeQuitarDescuento {
    const val BOTON = "Quitar descuento"
    const val LISTO = "Descuento quitado"
    const val SIN_TOTAL_NUEVO = "Vuelve a abrir la cuenta para ver el total nuevo."
    const val SIN_RED = "Sin conexión: para quitar el descuento necesitas internet"
    const val COBRO_SIN_SUBIR = "Esta cuenta tiene un cobro de esta caja sin subir o por revisar: quita el descuento cuando se resuelva."
    const val EN_DUDA = "No sabemos si se quitó. Tócalo otra vez: no se quita dos veces."
    const val NO_SE_PUDO = "No se pudo quitar el descuento. Inténtalo de nuevo."
    /** No dice cuánto sube la cuenta: con un cobro por servicio u otro descuento en %, el total no se mueve lo mismo que éste. */
    fun pregunta(cents: Int, producto: String?) = producto?.let { "De $it.\n" }.orEmpty() + "Se quitan ${formatMoneyFromCents(cents)} de descuento. Aquí no se puede volver a poner."
}

/** El descuento que la caja puso sola en ese producto de la cuenta de una cita; null en cualquier otra cuenta o ya cobrada. */
internal fun OrderDetail.automaticoDe(itemId: String): AppliedOrderDiscount? =
    if (aceptaProductos != true) null else discounts.orEmpty().firstOrNull { it.isAutomatic && it.itemId == itemId }

@HiltViewModel
class QuitarDescuentoViewModel @Inject constructor(
    private val repository: TableServiceRepository,
    private val storage: SecureStorage,
    private val planes: PlanManager,
    private val red: ConnectivityMonitor,
    private val cobrosLocales: CobrosLocalesDeLaCuenta,
) : ViewModel() {
    /** La ventana abierta. [hecho]: ya se quitó; sigue en «Quitando…» hasta que atrás se vea la cuenta al día (o 5 s). */
    data class Estado(val orderId: String, val descuento: AppliedOrderDiscount, val enviando: Boolean = false, val aviso: String? = null, val hecho: Boolean = false, val producto: String? = null)

    /** [alDia]: si la cuenta de atrás ya se ve sin él; si no se pudo leer en 5 s, sigue con el total de antes. */
    data class Quitado(val orderId: String, val alDia: Boolean)

    private val _estado = MutableStateFlow<Estado?>(null)
    val estado: StateFlow<Estado?> = _estado.asStateFlow()
    private val _quitado = MutableStateFlow<Quitado?>(null)
    /** La cuenta a la que se le acaba de quitar, para decirlo. */
    val quitado: StateFlow<Quitado?> = _quitado.asStateFlow()
    val conectado: StateFlow<Boolean> get() = red.isConnected
    val servidor: StateFlow<Boolean> get() = red.isServerReachable

    init {
        viewModelScope.launch { storage.generacionDeSesion.drop(1).collect { _estado.value = null; _quitado.value = null } }
    }

    /** Por qué va en gris, o null. Sin el permiso no va en gris: al mandarlo sale el PIN del gerente, como en Mesas. */
    fun porQueNo(enLinea: Boolean): String? = when {
        !planes.hasFeature(FUNCION) -> textoDePlan(planes.requiredTierLabel(FUNCION).orEmpty()) { "Incluido en el Plan $it" }
        !enLinea -> TextosDeQuitarDescuento.SIN_RED
        else -> null
    }

    fun abrir(orderId: String, descuento: AppliedOrderDiscount, producto: String? = null) =
        _estado.update { if (it?.enviando == true) it else Estado(orderId, descuento, producto = producto) }

    /** Mientras viaja no se cierra: en unos segundos ya se sabe. */
    fun cerrar() = _estado.update { if (it?.enviando == true) it else null }

    fun avisoDicho() { _quitado.value = null }

    fun quitar() {
        val antes = _estado.value?.takeUnless { it.enviando } ?: return
        val venue = storage.venueId ?: return
        val sello = storage.generacionDeSesion.value
        val enviando = antes.copy(enviando = true, aviso = null)
        _estado.value = enviando
        viewModelScope.launch {
            // hz:14c40593:D14: ese cobro el SERVIDOR todavía no lo conoce, y subiría una cuenta ya cobrada. Sin poder leerlo, tampoco.
            val sinSubir = try { cobrosLocales.hayPendiente(venue, antes.orderId) } catch (e: CancellationException) { throw e } catch (_: Exception) { true }
            if (sinSubir) { _estado.compareAndSet(enviando, antes.copy(aviso = TextosDeQuitarDescuento.COBRO_SIN_SUBIR)); return@launch }
            val error = conTope { repository.quitarDescuentoDesdeCuentas(venue, antes.orderId, antes.descuento.id, sello) }.exceptionOrNull()
            val leida = if (error == null) null else withTimeoutOrNull(TOPE_DE_LA_RELECTURA_MS) { repository.cuentaEnSegundoPlano(venue, antes.orderId) }
            val yaNoLoTrae = error == null || (leida != null && leida.discounts.none { it.id == antes.descuento.id })
            val aviso = error?.let(::motivoDeNoQuitar)
            val hecha = enviando.copy(hecho = true)
            val sigue = _estado.compareAndSet(enviando, when {
                yaNoLoTrae -> hecha
                // Con otro toque en duda, este «no» no dice nada del primero si no se pudo leer la cuenta.
                aviso != null && (leida != null || antes.aviso != TextosDeQuitarDescuento.EN_DUDA) -> antes.copy(aviso = aviso)
                else -> antes.copy(aviso = TextosDeQuitarDescuento.EN_DUDA)
            })
            if (sigue && yaNoLoTrae) {
                delay(TOPE_DE_LA_RELECTURA_MS)
                cerrarHecha(hecha, alDia = false)
            }
        }
    }

    /** La cuenta de atrás ya se volvió a leer: se cierra y se dice. */
    fun cuentaAlDia() { _estado.value?.takeIf { it.hecho }?.let { cerrarHecha(it, alDia = true) } }

    /** Sólo cierra ESA: los 5 s de una no pueden cerrar la siguiente, que apenas se quitó. */
    private fun cerrarHecha(hecha: Estado, alDia: Boolean) {
        if (_estado.compareAndSet(hecha, null)) _quitado.value = Quitado(hecha.orderId, alDia)
    }

    /** El PIN del gerente se teclea DENTRO de la petición: sin el permiso no se le pone tope. */
    private suspend fun conTope(peticion: suspend () -> Result<Unit>): Result<Unit> =
        if (!RoleManager(storage).canRemoveOrderDiscounts) peticion()
        else withTimeoutOrNull(TOPE_DEL_ENVIO_MS) { peticion() } ?: Result.failure(SocketTimeoutException("Sin respuesta en $TOPE_DEL_ENVIO_MS ms"))

    private companion object {
        /** La que pide el SERVIDOR en esa ruta. */
        const val FUNCION = "TABLE_SERVICE"
        const val TOPE_DEL_ENVIO_MS = 15_000L
        const val TOPE_DE_LA_RELECTURA_MS = 5_000L
    }
}

/** El «no» del SERVIDOR en llano, o null si no se sabe si se aplicó (sin respuesta, 5xx). */
private fun motivoDeNoQuitar(error: Throwable): String? {
    if (nuncaSalio(error)) return TextosDeQuitarDescuento.SIN_RED
    val http = error as? HttpException ?: return null
    if (http.code() !in 400..499 || http.code() in setOf(408, 425, 429)) return null
    val cuerpo = try { http.response()?.errorBody()?.string() } catch (_: Exception) { null }
    return ServerErrorText.humanizeCancelacionDeCuentaDesdeCuerpo(cuerpo, TextosDeQuitarDescuento.NO_SE_PUDO)
}

/** Bajo el producto que lo trae. */
@Composable
internal fun BotonQuitarDescuento(order: OrderDetail, descuento: AppliedOrderDiscount, viewModel: QuitarDescuentoViewModel) {
    // hz:2d85d6fc:D3: con sus extras, para no quitárselo a otro producto igual.
    val producto = order.items.orEmpty().firstOrNull { it.id == descuento.itemId }?.let { "«${it.productName}»" + it.extras?.let { e -> " ($e)" }.orEmpty() }
    TextButton(onClick = { viewModel.abrir(order.id, descuento, producto) }, enabled = viewModel.motivoDelGris() == null) { Text(TextosDeQuitarDescuento.BOTON) }
}

@Composable
private fun QuitarDescuentoViewModel.motivoDelGris(): String? {
    val conectado by conectado.collectAsState()
    val servidor by servidor.collectAsState()
    return porQueNo(controlDeRedDeCuenta(conectado, servidor, true))
}

/** La ventana que pregunta y lo que se dice al volver. [alCerrar] vuelve a leer la cuenta. */
@Composable
internal fun QuitarDescuentoEncima(order: OrderDetail, alCerrar: () -> Unit, viewModel: QuitarDescuentoViewModel = hiltViewModel()) {
    val estado by viewModel.estado.collectAsState()
    val quitado by viewModel.quitado.collectAsState()
    val abierta = estado?.takeIf { it.orderId == order.id }
    val volverALeer by rememberUpdatedState(alCerrar)
    LaunchedEffect(abierta?.hecho == true) { if (abierta?.hecho == true) volverALeer() }
    LaunchedEffect(abierta?.hecho == true, order.discounts) {
        if (abierta?.hecho == true && order.discounts.orEmpty().none { it.id == abierta.descuento.id }) viewModel.cuentaAlDia()
    }
    if (order.items.orEmpty().any { order.automaticoDe(it.id) != null }) viewModel.motivoDelGris()?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    abierta?.let {
        AvoqadoAlertDialog(
            onDismissRequest = viewModel::cerrar,
            title = { Text("¿Quitar «${it.descuento.nombreParaElCliente}»?") },
            text = { Text(it.aviso ?: TextosDeQuitarDescuento.pregunta(it.descuento.amount.aCentavos(), it.producto)) },
            confirmButton = {
                TextButton(onClick = viewModel::quitar, enabled = !it.enviando) { Text(if (it.enviando) "Quitando…" else TextosDeQuitarDescuento.BOTON) }
            },
            dismissButton = { TextButton(onClick = viewModel::cerrar, enabled = !it.enviando) { Text("Dejarlo") } },
        )
    }
    quitado?.takeIf { it.orderId == order.id }?.let {
        if (it.alDia) AvoqadoSuccessToast(message = TextosDeQuitarDescuento.LISTO, onDismiss = viewModel::avisoDicho)
        else AvoqadoSuccessToast(TextosDeQuitarDescuento.LISTO, viewModel::avisoDicho, subtitle = TextosDeQuitarDescuento.SIN_TOTAL_NUEVO, durationMs = 4_000)
    }
}
