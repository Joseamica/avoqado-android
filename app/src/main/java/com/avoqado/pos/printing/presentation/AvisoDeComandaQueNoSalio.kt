package com.avoqado.pos.printing.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * hz:ffa5d034:D1. La comanda que no salió, para una pantalla que no es Cobrar (hoy, el plano de mesas). No guarda nada suyo:
 * observa la misma libreta ([ComandasPendientesStore]) y reimprime con el mismo ejecutor que el reloj y Cobrar.
 */
@HiltViewModel
class AvisoDeComandaViewModel @Inject constructor(
    private val store: ComandasPendientesStore,
    private val replay: ReplayDeComandasPendientes,
) : ViewModel() {
    private val ocultos = MutableStateFlow<List<EstadoDeComanda.NoSalio>>(emptyList())
    private val _reintentando = MutableStateFlow(false)
    val reintentando: StateFlow<Boolean> = _reintentando.asStateFlow()

    /**
     * Las que nadie ha escondido aquí, la más VIEJA primero: se enseña la primera y una que falle después no le quita el lugar. Dos
     * rondas de la misma mesa se leen igual: si la nueva la sustituyera, «Ya la canté» tacharía la que nadie ha cantado (Codex r2 #1).
     */
    val avisos: StateFlow<List<EstadoDeComanda.NoSalio>> = combine(store.pendientes, ocultos) { pendientes, escondidos ->
        pendientes.filter { p -> escondidos.none { store.mismaComanda(p, it) } }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Tocar fuera o Atrás: la quita de la vista sin resolverla; la caja la sigue intentando. */
    fun ocultar(visto: EstadoDeComanda.NoSalio) { ocultos.value += visto }

    /** Con el aviso que se PINTÓ: otra comanda pudo llegar entre que se vio y el toque. */
    fun yaLaCante(visto: EstadoDeComanda.NoSalio) { store.yaLaCante(visto) }

    fun volverAImprimir() {
        if (_reintentando.value) return
        _reintentando.value = true
        viewModelScope.launch {
            try { replay.intentarAhora() } finally { _reintentando.value = false }
        }
    }
}

/**
 * Lo que trae la comanda, para saber cuál cantar: dos rondas de una mesa comparten folio y estación, y sin esto el aviso de una pasaba a
 * ser el de la otra sin que se notara (Codex r3 #1). Con los mismos productos da igual cuál se canta.
 */
internal fun loQueTrae(aviso: EstadoDeComanda.NoSalio): String? {
    val productos = aviso.trabajo?.planes.orEmpty().flatMap { it.lines }
        .map { (listOf("${it.quantity}× ${it.productName}") + it.modifiers + listOfNotNull(it.notes)).joinToString(" ") }
        .distinct()
    if (productos.isEmpty()) return null
    return productos.take(4).joinToString(", ") + if (productos.size > 4) " y ${productos.size - 4} más" else ""
}

/**
 * El aviso del plano de mesas, con su propio ViewModel (vive lo que viva el plano en la navegación). No se le encima a nadie: espera a
 * que no haya ninguna hoja ni diálogo en la app (todos se cuentan en `ventanasAbiertas`; éste no) ni un cobro abierto, que enseña el
 * suyo, y a que el plano sea la pantalla activa: al cambiar de pestaña, la que sale y la que entra conviven un momento y saldrían dos.
 */
@Composable
fun AvisoDeComandaEnElPlano(viewModel: AvisoDeComandaViewModel = hiltViewModel()) {
    val avisos by viewModel.avisos.collectAsState()
    val reintentando by viewModel.reintentando.collectAsState()
    val ventanas by PantallaDelPos.ventanasAbiertas.collectAsState()
    val cobrando by PaymentOverlayState.isPaying.collectAsState()
    val ciclo by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (ventanas > 0 || cobrando || !ciclo.isAtLeast(Lifecycle.State.RESUMED)) return
    avisos.firstOrNull()?.let {
        AvisoDeComandaQueNoSalio(
            aviso = it,
            otras = avisos.size - 1,
            reintentando = reintentando,
            onVolverAImprimir = viewModel::volverAImprimir,
            onYaLaCante = { viewModel.yaLaCante(it) },
            onOcultar = { viewModel.ocultar(it) },
        )
    }
}

/** El ÚNICO «No salió la comanda»: dentro del cobro, en Cobrar y en el plano de mesas. */
@Composable
fun AvisoDeComandaQueNoSalio(
    aviso: EstadoDeComanda.NoSalio,
    reintentando: Boolean,
    onVolverAImprimir: () -> Unit,
    onYaLaCante: () -> Unit,
    onOcultar: () -> Unit,
    /** Cuántas más siguen sin salir: dos rondas de una mesa se leen igual y, sin esto, resolver una parecería no hacer nada. */
    otras: Int = 0,
) {
    // Se abre solo: con la pantalla bloqueada, o mientras el arranque decide, espera (si no, la caja arrancaría sin PIN).
    val avisosEsperan by PantallaDelPos.avisosEsperan.collectAsState()
    if (avisosEsperan) return
    AvoqadoWarningToast(
        message = "No salió la comanda de: ${aviso.estaciones.joinToString(", ")} · folio ${aviso.orderNumber}",
        subtitle = listOfNotNull(
            loQueTrae(aviso),
            aviso.causa ?: "La impresora no respondió.",
            when (otras) {
                0 -> null
                1 -> "Hay otra comanda sin salir."
                else -> "Hay otras $otras comandas sin salir."
            },
        ).joinToString("\n"),
        // Sin trabajo pendiente (camino legado, o estaciones sin impresora) no hay nada que reenviar: el botón quedaría muerto.
        primaryLabel = "Volver a imprimir".takeIf { aviso.trabajo != null },
        onPrimary = onVolverAImprimir.takeIf { aviso.trabajo != null },
        // Un doble toque no puede disparar DOS reintentos en paralelo: duplicaría el ticket de cocina.
        primaryLoading = reintentando,
        secondaryLabel = "Ya la canté",
        onDismiss = onYaLaCante,
        // Un dedazo fuera del recuadro NO es «ya la canté»: oculta, no resuelve.
        onCerrarSinResolver = onOcultar,
        dejaBloquear = true,
    )
}
