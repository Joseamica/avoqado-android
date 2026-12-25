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
    val serviceName: String? = null,
    val amount: String,
)

/** La cuenta de una cita de HOY, con su anticipo ya descontado. [remaining] es lo que le falta: «0» si ya se cobró. */
@Serializable
data class CuentaConAnticipo(
    val reservationId: String,
    val orderId: String,
    val guestName: String? = null,
    val productIds: List<String> = emptyList(),
    val remaining: String,
) {
    val faltan: Int get() = remaining.moneyToCents()
}

/** Lo que contestó el SERVIDOR de las citas de hoy de un cliente. La caja sólo lo pinta: no deduce nada. */
data class AnticiposDeHoy(val sinUsar: List<AnticipoSinUsar> = emptyList(), val cuentas: List<CuentaConAnticipo> = emptyList()) {
    /**
     * Lo que toca decir en una venta: nada de la cita ([reservationId]) o la cuenta ([ordenes]) que esa venta ya es, y una cuenta ya
     * cobrada sólo si la venta trae uno de sus [productos].
     */
    fun paraLaVenta(reservationId: String?, ordenes: Set<String>, productos: Set<String>) = AnticiposDeHoy(
        sinUsar.filterNot { it.reservationId == reservationId },
        cuentas.filter { cuenta ->
            cuenta.reservationId != reservationId && cuenta.orderId !in ordenes && (cuenta.faltan > 0 || cuenta.productIds.any(productos::contains))
        },
    )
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
        textoDelAnticipo(anticipo, fechas.toZonedDateTime(anticipo.startsAt)?.hora12().orEmpty(), puedeAbrir)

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

internal fun textoDelAnticipo(a: AnticipoSinUsar, hora: String, puedeAbrir: Boolean): String {
    val quien = a.guestName?.ifBlank { null } ?: "Este cliente"
    val monto = montoDelAnticipo(a.amount)
    val aLas = if (hora.startsWith("1:")) "a la" else "a las"
    val quehacer =
        if (puedeAbrir) "Cóbrale desde su cita y quita su servicio de esta venta."
        else "No le cobres aquí ese servicio: quítalo de esta venta, pide que marquen su llegada y cóbrale en Más › Cuentas, ya con el anticipo descontado."
    return "$quien trae $monto de anticipo de su cita de hoy $aLas $hora $quehacer"
}

internal fun textoDeLaCuenta(c: CuentaConAnticipo): String {
    val quien = c.guestName?.ifBlank { null } ?: "este cliente"
    if (c.faltan <= 0) return "La cita de $quien de hoy ya se cobró. Si es el mismo servicio, quítalo de esta venta."
    return "La cuenta de la cita de $quien ya está abierta, con su anticipo descontado: faltan ${formatMoneyFromCents(c.faltan)}. " +
        "Cóbrala en Más › Cuentas. Si su servicio está en esta venta, quítalo."
}

/** Un renglón por cita. «Abrir su cita» sólo en el anticipo sin usar y si puede ver reservaciones. [ordenes]: las que esta venta ya cobra. */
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
    avisos.cuentas.forEach { AvisoDelClienteRow(textoDeLaCuenta(it), null) {} }
}
