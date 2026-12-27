package com.avoqado.pos.pos.presentation.checkout

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.areatickets.data.moneyToCents
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.core.util.hora12
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.AvisoDelClienteRow
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.domain.cosaQueSeReserva
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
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
    /** hz:0e9fdf20:D4: lo pagó al reservar en línea. Un SERVIDOR anterior no lo dice. */
    val paidWhenBooking: Boolean = false,
)

/** La cuenta de una cita de HOY, con su anticipo ya descontado. [remaining] es lo que le falta: «0» si ya se cobró, también si luego se devolvió. */
@Serializable
data class CuentaConAnticipo(
    val orderId: String,
    val orderNumber: String? = null,
    val isTableOrder: Boolean? = null,
    val guestName: String? = null,
    val startsAt: String,
    val productIds: List<String> = emptyList(),
    val remaining: String,
    val paidWhenBooking: Boolean = false,
) {
    val faltan: Int get() = remaining.moneyToCents()
}

/** Lo que contestó el SERVIDOR de las citas de hoy de un cliente. La caja sólo lo pinta: no deduce nada. */
data class AnticiposDeHoy(val sinUsar: List<AnticipoSinUsar> = emptyList(), val cuentas: List<CuentaConAnticipo> = emptyList()) {
    /**
     * Lo que toca decir en una [venta]. Si es nada más la clase que se acaba de inscribir, nada: esos lugares se deben, aunque el cliente ya haya
     * pagado otro. Tampoco de la cuenta de la mesa que está cobrando ([ordenes]), y una ya cobrada sólo si la venta trae uno de sus productos
     * (sin contar los lugares inscritos) o un importe tecleado, que no dice de qué es.
     */
    fun paraLaVenta(venta: CartState, ordenes: Set<String>): AnticiposDeHoy {
        val ademas = venta.fueraDeLaCita
        if (ademas.isEmpty() && !venta.isEmpty) return AnticiposDeHoy()
        val productos = ademas.mapNotNull { (it.type as? CartItemType.ProductItem)?.productId }
        // «Saldo pendiente» nadie lo tecleó: es lo que falta de esta misma venta, dividida.
        val tecleado = ademas.any { it.type is CartItemType.CustomAmount && it.name != "Saldo pendiente" }
        return copy(cuentas = cuentas.filter { it.orderId !in ordenes && (it.faltan > 0 || tecleado || it.productIds.any(productos::contains)) })
    }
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
    private val modo: PosModeManager,
    private val almacen: SecureStorage,
) : ViewModel() {
    /** «reserva» o «cita», según el giro (hz:b0318b41:D9). */
    val cosa: String get() = cosaQueSeReserva(almacen.venueType)

    private val _deHoy = MutableStateFlow(AnticiposDeHoy())
    val deHoy: StateFlow<AnticiposDeHoy> = _deHoy.asStateFlow()

    private var cliente: String? = null
    private var consulta: Job? = null

    val puedeAbrir: Boolean get() = permisos.get().canRead
    private val conMesas get() = modo.currentMode.value == PosMode.RESTAURANT

    fun texto(anticipo: AnticipoSinUsar): String =
        textoDelAnticipo(anticipo, hora(anticipo.startsAt), puedeAbrir, conMesas, cosa)

    fun texto(cuenta: CuentaConAnticipo): String = textoDeLaCuenta(cuenta, hora(cuenta.startsAt), conMesas, cosa)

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

/** Lo que pidió el personal es un «anticipo»; lo que se paga al reservar en línea, un «depósito». */
internal fun palabraDelAnticipo(pagadoAlReservar: Boolean) = if (pagadoAlReservar) "depósito" else "anticipo"

private fun deHoy(hora: String) = "de hoy ${if (hora.startsWith("1:")) "a la" else "a las"} $hora"

/**
 * «Cuentas» también enseña las de una mesa, pero no las cobra; y la pestaña «Mesas» sólo existe en un aparato en ese modo ([conMesas]). Con
 * [folio], para encontrarla en «Cuentas»: la lista no dice de quién es.
 */
internal fun dondeSeCobra(isTableOrder: Boolean?, conMesas: Boolean, folio: String? = null) = when {
    isTableOrder != true -> "en Más › Cuentas" + folio?.ifBlank { null }?.let { " ($it)" }.orEmpty()
    conMesas -> "en Mesas"
    else -> "en Mesas, en un aparato que esté en ese modo"
}

internal fun textoDelAnticipo(a: AnticipoSinUsar, hora: String, puedeAbrir: Boolean, conMesas: Boolean, cosa: String): String {
    val quien = a.guestName?.ifBlank { null } ?: "Este cliente"
    val monto = montoDelAnticipo(a.amount)
    val palabra = palabraDelAnticipo(a.paidWhenBooking)
    val deMesa = cosa == "reserva" // una mesa no lleva «servicio»
    val quehacer = when {
        puedeAbrir && deMesa -> "Cóbrale desde su reserva y quita de esta venta lo que vayas a cobrarle ahí."
        puedeAbrir -> "Cóbrale desde su cita y quita su servicio de esta venta."
        else -> "No le cobres aquí ${if (deMesa) "lo de su reserva" else "ese servicio"}: quítalo de esta venta, pide que marquen su " +
            "llegada y cóbrale ${dondeSeCobra(a.isTableOrder, conMesas)}, ya con el $palabra descontado."
    }
    return "$quien trae $monto de $palabra de su $cosa ${deHoy(hora)} $quehacer"
}

internal fun textoDeLaCuenta(c: CuentaConAnticipo, hora: String, conMesas: Boolean, cosa: String): String {
    val cita = "$cosa de ${c.guestName?.ifBlank { null } ?: "este cliente"} ${deHoy(hora)}"
    if (c.faltan <= 0) return "La $cita ya se cobró. Si es la que estás cobrando, quítala de esta venta. " +
        "Si se la reembolsaron, cobra sólo lo que le devolvieron."
    return "La cuenta de la $cita ya está abierta, con su ${palabraDelAnticipo(c.paidWhenBooking)} descontado: faltan ${formatMoneyFromCents(c.faltan)}. " +
        "Cóbrala ${dondeSeCobra(c.isTableOrder, conMesas, c.orderNumber)}. " +
        "Si ${if (cosa == "reserva") "algo de esa cuenta" else "su servicio"} está en esta venta, quítalo."
}

/** Un renglón por cita o reserva. El botón para abrirla, sólo en el anticipo sin usar y si puede ver reservaciones. [ordenes]: la mesa que se está cobrando. */
@Composable
internal fun AnticiposDelClienteRows(
    viewModel: AnticipoDelClienteViewModel,
    venta: CartState,
    ordenes: Set<String>,
    onOpenReservation: (String) -> Unit,
) {
    val deHoy by viewModel.deHoy.collectAsState()
    val avisos = deHoy.paraLaVenta(venta, ordenes)
    avisos.sinUsar.forEach { anticipo ->
        AvisoDelClienteRow(viewModel.texto(anticipo), "Abrir su ${viewModel.cosa}".takeIf { viewModel.puedeAbrir }) { onOpenReservation(anticipo.reservationId) }
    }
    avisos.cuentas.forEach { AvisoDelClienteRow(viewModel.texto(it), null) {} }
}
