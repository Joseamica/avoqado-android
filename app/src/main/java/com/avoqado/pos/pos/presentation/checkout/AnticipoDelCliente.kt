package com.avoqado.pos.pos.presentation.checkout

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.areatickets.data.moneyToCents
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.core.util.hora12
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.AvisoDelClienteRow
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.domain.ReservationsCapability
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import javax.inject.Inject
import javax.inject.Provider

/** Un anticipo de una cita de HOY que el cliente ya pagó y nadie ha descontado. [guestName] es el de la cita: el teléfono puede ser compartido. */
@Serializable
data class AnticipoSinUsar(
    val reservationId: String,
    val guestName: String? = null,
    val startsAt: String,
    val amount: String,
    val isTableOrder: Boolean? = null,
)

/** La cuenta de una cita de HOY, con su anticipo ya descontado. [remaining] es lo que le falta: «0» si ya se cobró. [orderNumber]: su folio. */
@Serializable
data class CuentaConAnticipo(
    val reservationId: String,
    val orderId: String,
    val orderNumber: String? = null,
    val isTableOrder: Boolean? = null,
    val guestName: String? = null,
    val startsAt: String,
    val productIds: List<String> = emptyList(),
    val remaining: String,
) {
    val faltan: Int get() = remaining.moneyToCents()
}

/** Lo que contestó el SERVIDOR de las citas de hoy de un cliente. La caja sólo lo pinta: no deduce nada. */
data class AnticiposDeHoy(val sinUsar: List<AnticipoSinUsar> = emptyList(), val cuentas: List<CuentaConAnticipo> = emptyList()) {
    /**
     * Lo que toca decir en una venta. Si ya es de una cita ([reservationId]), nada: lo que trae se debe, aunque el cliente ya haya pagado otra
     * (su segundo lugar en la misma clase). Tampoco de la cuenta de la mesa que está cobrando ([ordenes]), y una cuenta ya cobrada sólo si la
     * venta trae uno de sus [productos].
     */
    fun paraLaVenta(reservationId: String?, ordenes: Set<String>, productos: Set<String>) =
        if (reservationId != null) AnticiposDeHoy()
        else copy(cuentas = cuentas.filter { it.orderId !in ordenes && (it.faltan > 0 || it.productIds.any(productos::contains)) })
}

/**
 * hz:0e9fdf20:D1 (R16): al elegir al cliente en una venta, la caja se entera de su anticipo antes de cobrarle completo. Sólo avisa:
 * sin red no pregunta, y un error, un 403 o más de 5 s no enseñan nada nuevo ni frenan la venta.
 */
@HiltViewModel
class AnticipoDelClienteViewModel @Inject constructor(
    private val api: ReservationApi,
    private val red: ConnectivityMonitor,
    private val permisos: Provider<ReservationsCapability>,
    private val fechas: VenueDateTimeFormatter,
) : ViewModel() {
    private val _deHoy = MutableStateFlow(AnticiposDeHoy())
    val deHoy: StateFlow<AnticiposDeHoy> = _deHoy.asStateFlow()

    private var cliente: String? = null
    private var consulta: Job? = null

    val puedeAbrir: Boolean get() = permisos.get().canRead

    fun texto(anticipo: AnticipoSinUsar): String =
        textoDelAnticipo(anticipo, hora(anticipo.startsAt), puedeAbrir)

    fun texto(cuenta: CuentaConAnticipo): String = textoDeLaCuenta(cuenta, hora(cuenta.startsAt))

    private fun hora(startsAt: String) = fechas.toZonedDateTime(startsAt)?.hora12().orEmpty()

    /**
     * Con otro cliente (o sin él) lo del anterior se va al instante. Con el mismo, lo que ya se sabía se queda mientras no haya una
     * respuesta mejor: si se cae la red a media venta, el aviso no desaparece justo antes de cobrar.
     */
    fun preguntar(customerId: String?) {
        consulta?.cancel()
        if (customerId != cliente) _deHoy.value = AnticiposDeHoy()
        cliente = customerId
        if (customerId == null || !red.isOnline()) return
        consulta = viewModelScope.launch {
            val leidos = api.unusedDeposits(customerId)
            ensureActive()   // una respuesta tardía de otro cliente no se pinta
            leidos.onSuccess { _deHoy.value = it }
        }
    }
}

/** «$300.00», como todo lo demás de la caja; null si no trae un monto que se pueda leer. */
internal fun montoDelAnticipo(amount: String?): String? =
    amount?.takeIf { it.toBigDecimalOrNull() != null }?.let { formatMoneyFromCents(it.moneyToCents()) }

private fun deHoy(hora: String) = "de hoy ${if (hora.startsWith("1:")) "a la" else "a las"} $hora"

/** «Cuentas» también enseña las de una mesa, pero no las cobra. Con [folio], para encontrarla ahí: la lista no dice de quién es. */
private fun dondeSeCobra(isTableOrder: Boolean?, folio: String? = null) =
    if (isTableOrder == true) "Mesas" else "Más › Cuentas" + folio?.ifBlank { null }?.let { " ($it)" }.orEmpty()

internal fun textoDelAnticipo(a: AnticipoSinUsar, hora: String, puedeAbrir: Boolean): String {
    val quien = a.guestName?.ifBlank { null } ?: "Este cliente"
    val monto = montoDelAnticipo(a.amount)
    val quehacer =
        if (puedeAbrir) "Cóbrale desde su cita y quita su servicio de esta venta."
        else "No le cobres aquí ese servicio: quítalo de esta venta, pide que marquen su llegada y cóbrale en ${dondeSeCobra(a.isTableOrder)}, " +
            "ya con el anticipo descontado."
    return "$quien trae $monto de anticipo de su cita ${deHoy(hora)} $quehacer"
}

internal fun textoDeLaCuenta(c: CuentaConAnticipo, hora: String): String {
    val cita = "cita de ${c.guestName?.ifBlank { null } ?: "este cliente"} ${deHoy(hora)}"
    if (c.faltan <= 0) return "La $cita ya se cobró. Si es la que estás cobrando, quítala de esta venta."
    return "La cuenta de la $cita ya está abierta, con su anticipo descontado: faltan ${formatMoneyFromCents(c.faltan)}. " +
        "Cóbrala en ${dondeSeCobra(c.isTableOrder, c.orderNumber)}. Si su servicio está en esta venta, quítalo."
}

/** Un renglón por cita. «Abrir su cita» sólo en el anticipo sin usar y si puede ver reservaciones. [ordenes]: la mesa que se está cobrando. */
@Composable
internal fun AnticiposDelClienteRows(
    viewModel: AnticipoDelClienteViewModel,
    venta: CartState,
    ordenes: Set<String>,
    onOpenReservation: (String) -> Unit,
) {
    val deHoy by viewModel.deHoy.collectAsState()
    val productos = venta.items.mapNotNull { (it.type as? CartItemType.ProductItem)?.productId }.toSet()
    val avisos = deHoy.paraLaVenta(venta.reservationId, ordenes, productos)
    avisos.sinUsar.forEach { anticipo ->
        AvisoDelClienteRow(viewModel.texto(anticipo), "Abrir su cita".takeIf { viewModel.puedeAbrir }) { onOpenReservation(anticipo.reservationId) }
    }
    avisos.cuentas.forEach { AvisoDelClienteRow(viewModel.texto(it), null) {} }
}
