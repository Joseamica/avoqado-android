package com.avoqado.pos.designsystem.components

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private const val CALMA_MS = 1_000L

/**
 * hz:0e9fdf20:D22: una ventana que sale mientras siguen picando con la red lenta no toma los toques que ya venían, caigan donde caigan. Cada toque
 * descartado renueva la espera, como en Chrome, Firefox y las Mesas de la TPV.
 *
 * Decide la hora del propio toque ([hasta]), nunca lo que ya se alcanzó a pintar: entre un toque y su cuadro cabía otro. [quieta] sólo pinta de gris.
 */
internal class CalmaDeLaVentana(private val enEscritorio: Boolean, private val calmaMs: Long) {
    var quieta by mutableStateOf(false)
        private set
    private var hasta by mutableLongStateOf(Long.MAX_VALUE)
    private var descarta by mutableStateOf(false)
    private var hayDedos = false

    /** Para `enLaVentana` de [AvoqadoDialog], o para el contenido de una hoja o una pantalla. */
    val modifier = Modifier.pointerInput(Unit) {
        awaitPointerEventScope { while (true) oye(awaitPointerEvent(PointerEventPass.Initial).changes) }
    }

    private fun oye(cambios: List<PointerInputChange>) {
        // En WINDOWS el ratón y la pantalla táctil traen cada uno su propia hora: ahí vale la de cuando llegó. También si Android cancela el toque:
        // Compose lo suelta ya consumido y con la hora en que bajó, y el segundo empezaría en el pasado.
        val ahora = if (enEscritorio || cambios.any { it.isConsumed }) SystemClock.uptimeMillis() else cambios.maxOf { it.uptimeMillis }
        if (ahora < hasta && cambios.any { it.pressed && !it.previousPressed }) descarta = true
        if (descarta) cambios.forEach { it.consume() }
        hayDedos = cambios.any { it.pressed }
        if (descarta && !hayDedos) {
            if (hasta != Long.MAX_VALUE) hasta = ahora + calmaMs // si no ha empezado (falta que se levante el dedo de antes), éste no la empieza
            descarta = false
        }
    }

    /** Lo que se lee cambió: lo que quede del toque en curso era para lo de antes. */
    private fun otraPregunta() {
        hasta = Long.MAX_VALUE
        descarta = hayDedos
    }

    @Composable
    internal fun Vigila(loQueDice: Any?, dedoDeAntes: State<Boolean>) {
        DisposableEffect(loQueDice) {
            otraPregunta()
            onDispose {}
        }
        LaunchedEffect(loQueDice) {
            snapshotFlow { dedoDeAntes.value }.first { !it }
            val salio = withFrameMillis { if (enEscritorio) SystemClock.uptimeMillis() else it }
            if (hasta == Long.MAX_VALUE) hasta = salio + calmaMs
        }
        LaunchedEffect(hasta, descarta) {
            quieta = false
            if (descarta || hasta == Long.MAX_VALUE) return@LaunchedEffect
            delay(calmaMs)
            quieta = true
        }
    }
}

/**
 * [loQueDice]: si cambia sin cerrarse la ventana, la espera empieza otra vez. [dedoDeAntes]: el que ya estaba en la pantalla al salir la ventana, que
 * a ella no le llega; lo dice [avisaSiHayDedo]. [calmaMs]: un segundo para lo que sale solo y hay que leer; menos para lo que alguien abrió.
 */
@Composable
internal fun rememberCalmaDeLaVentana(loQueDice: Any?, dedoDeAntes: State<Boolean>, calmaMs: Long = CALMA_MS): CalmaDeLaVentana {
    val enEscritorio = LocalEsEscritorio.current
    return remember { CalmaDeLaVentana(enEscritorio, calmaMs) }.also { it.Vigila(loQueDice, dedoDeAntes) }
}

/** Para la pantalla de abajo: sólo mira, no se queda con ningún toque. */
internal fun Modifier.avisaSiHayDedo(hayDedo: MutableState<Boolean>) = pointerInput(hayDedo) {
    awaitPointerEventScope { while (true) hayDedo.value = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed } }
}
