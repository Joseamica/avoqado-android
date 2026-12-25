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
import com.avoqado.pos.pos.presentation.cart.AvisoDelClienteRow
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.domain.ReservationsCapability
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
    private val _anticipos = MutableStateFlow<List<AnticipoSinUsar>>(emptyList())
    val anticipos: StateFlow<List<AnticipoSinUsar>> = _anticipos.asStateFlow()

    /** Su anticipo se atendió en su cita con esta venta abierta: cobrar aquí el mismo servicio lo cobra dos veces. */
    private val _yaSeAtendio = MutableStateFlow<String?>(null)
    val yaSeAtendio: StateFlow<String?> = _yaSeAtendio.asStateFlow()

    private var venta: String? = null
    /** Cuántas hay de cada renglón de la venta. */
    private var piezas: Map<String, Int> = emptyMap()
    private var cliente: String? = null
    private var consulta: Job? = null

    val puedeAbrir: Boolean get() = permisos.get().canRead

    fun texto(anticipo: AnticipoSinUsar): String =
        textoDelAnticipo(anticipo, fechas.toZonedDateTime(anticipo.startsAt)?.hora12().orEmpty(), puedeAbrir)

    /**
     * Con otro cliente (o sin él) lo del anterior se va al instante. Con el mismo, lo que ya se sabía se queda mientras no haya una
     * respuesta mejor: si se cae la red a media venta, el aviso no desaparece justo antes de cobrar.
     */
    fun preguntar(customerId: String?, reservationIdDeLaVenta: String?) {
        consulta?.cancel()
        val esOtro = customerId != cliente
        cliente = customerId
        fun List<AnticipoSinUsar>.deOtraCita() = filterNot { it.reservationId == reservationIdDeLaVenta }
        _anticipos.update { if (esOtro) emptyList() else it.deOtraCita() }
        if (esOtro) _yaSeAtendio.value = null
        if (customerId == null || !red.isOnline()) return
        consulta = viewModelScope.launch {
            val leidos = api.unusedDeposits(customerId)
            ensureActive()   // una respuesta tardía de otro cliente no se pinta
            leidos.onSuccess { todos ->
                if (todos.isNotEmpty()) _yaSeAtendio.value = null
                else if (piezas.isNotEmpty()) _anticipos.value.firstOrNull()?.let { _yaSeAtendio.value = textoYaSeAtendio(it) }
                _anticipos.value = todos.deOtraCita()
            }
        }
    }

    /** Cada cambio de los productos. Quitar uno (o vaciarla) cuenta como que ya lo revisaron, y otra venta empieza de cero. */
    fun carrito(venta: String, piezas: Map<String, Int>) {
        val esOtra = venta != this.venta
        if (esOtra) cliente = null
        if (esOtra || this.piezas.any { (id, antes) -> (piezas[id] ?: 0) < antes }) _yaSeAtendio.value = null
        this.venta = venta
        this.piezas = piezas
    }
}

/** «$300.00», como todo lo demás de la caja; null si no trae un monto que se pueda leer. */
internal fun montoDelAnticipo(amount: String?): String? =
    amount?.takeIf { it.toBigDecimalOrNull() != null }?.let { formatMoneyFromCents(it.moneyToCents()) }

internal fun textoDelAnticipo(a: AnticipoSinUsar, hora: String, puedeAbrir: Boolean): String {
    val quien = a.guestName?.takeIf { it.isNotBlank() } ?: "Este cliente"
    val monto = montoDelAnticipo(a.amount)
    val aLas = if (hora.startsWith("1:")) "a la" else "a las"
    val quehacer =
        if (puedeAbrir) "Cóbrale desde su cita y quita su servicio de esta venta."
        else "Pide a recepción que marque su llegada antes de cobrar."
    return "$quien trae $monto de anticipo de su cita de hoy $aLas $hora $quehacer"
}

private fun textoYaSeAtendio(a: AnticipoSinUsar) =
    "El anticipo de ${a.guestName?.takeIf { it.isNotBlank() } ?: "este cliente"} ya se atendió en su cita. Si su servicio se cobra ahí, quítalo de esta venta."

/** Un renglón por anticipo. «Abrir su cita» sólo si puede ver reservaciones. */
@Composable
internal fun AnticiposDelClienteRows(viewModel: AnticipoDelClienteViewModel, onOpenReservation: (String) -> Unit) {
    val anticipos by viewModel.anticipos.collectAsState()
    val yaSeAtendio by viewModel.yaSeAtendio.collectAsState()
    yaSeAtendio?.let { AvisoDelClienteRow(it, null) {} }
    anticipos.forEach { anticipo ->
        AvisoDelClienteRow(viewModel.texto(anticipo), "Abrir su cita".takeIf { viewModel.puedeAbrir }) { onOpenReservation(anticipo.reservationId) }
    }
}
