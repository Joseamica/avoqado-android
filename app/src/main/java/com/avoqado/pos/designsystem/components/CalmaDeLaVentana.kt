package com.avoqado.pos.designsystem.components

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.pos.bloqueo.PantallaDelPos
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private const val CALMA_MS = 1_000L

/**
 * hz:0e9fdf20:D22: una ventana que sale mientras siguen picando con la red lenta no toma los toques que ya venían, caigan donde caigan. Cada toque
 * descartado renueva la espera, como en Chrome, Firefox y las Mesas de la TPV.
 *
 * Decide la hora del propio toque ([hasta]), nunca lo que ya se alcanzó a pintar: entre un toque y su cuadro cabía otro. [quieta] sólo pinta de gris.
 *
 * [hastaConfirmar] (hz:0e9fdf20:D4), para las que mueven dinero: confirmar sólo vale tras un segundo sin tocar nada, también si la ventana ya estaba
 * quieta. Así no importa por qué se volvió a prender el botón (volvió el internet, falló, cambió lo que dice). Elegir una opción también cuenta: picar
 * una sin parar es la misma racha. Y pasado el primer segundo ya no se descarta nada: una elección perdida mandaba la de antes. Sólo espera el botón
 * ([delBoton]), y otra vez si se mueve: al esconderse el teclado queda donde iba el dedo.
 */
internal class CalmaDeLaVentana(private val enEscritorio: Boolean, private val hastaConfirmar: Boolean) {
    var quieta by mutableStateOf(false)
        private set
    /** Ya estuvo quieta una vez: las opciones se pueden tocar. */
    var abierta by mutableStateOf(false)
        private set
    private var hasta by mutableLongStateOf(Long.MAX_VALUE)
    private var descarta by mutableStateOf(false)
    private val dedos = mutableSetOf<PointerId>() // entre las dos partes de una hoja: su cabecera y lo demás
    private var donde by mutableStateOf<Offset?>(null)

    /** Para `enLaVentana` de [AvoqadoDialog], o para `enLaHoja` de [HojaQueEnvia]. */
    val modifier = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val ahora = oye(awaitPointerEvent(PointerEventPass.Initial).changes)
                termina(awaitPointerEvent(PointerEventPass.Main).changes, ahora) // ya lo recibió lo que se tocó
            }
        }
    }

    /** Con [hastaConfirmar], para el botón que confirma. */
    val delBoton = Modifier.pointerInput(Unit) {
        awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.let { if (descarta) it.forEach { c -> c.consume() } } }
    }.onGloballyPositioned { it.positionInWindow().let { ahi -> if (ahi != donde) { donde = ahi; otraPregunta() } } }

    private fun oye(cambios: List<PointerInputChange>): Long {
        // En WINDOWS el ratón y la pantalla táctil traen cada uno su propia hora: ahí vale la de cuando llegó. También si Android cancela el toque:
        // Compose lo suelta ya consumido y con la hora en que bajó, y el segundo empezaría en el pasado.
        val ahora = if (enEscritorio || cambios.any { it.isConsumed }) SystemClock.uptimeMillis() else cambios.maxOf { it.uptimeMillis }
        cambios.forEach { if (it.pressed) dedos += it.id else dedos -= it.id }
        if (cambios.any { it.pressed && !it.previousPressed }) {
            if (ahora < hasta || hastaConfirmar && dedos.size > 1) descarta = true
        }
        if (descarta && !(hastaConfirmar && abierta)) cambios.forEach { it.consume() }
        return ahora
    }

    private fun termina(cambios: List<PointerInputChange>, ahora: Long) {
        if (dedos.isNotEmpty() || cambios.none { it.previousPressed }) return
        if ((hastaConfirmar || descarta) && hasta != Long.MAX_VALUE) hasta = ahora + CALMA_MS // si no ha empezado (falta que se levante el dedo de antes), éste no la empieza
        descarta = false
    }

    /** Lo que se lee cambió: lo que quede del toque en curso era para lo de antes. */
    private fun otraPregunta() {
        hasta = Long.MAX_VALUE
        descarta = dedos.isNotEmpty()
    }

    @Composable
    internal fun Vigila(loQueDice: Any?, dedoDeAntes: State<Boolean>) {
        DisposableEffect(loQueDice, donde) {
            otraPregunta()
            onDispose {}
        }
        LaunchedEffect(loQueDice, donde) {
            snapshotFlow { dedoDeAntes.value }.first { !it }
            val salio = withFrameMillis { if (enEscritorio) SystemClock.uptimeMillis() else it }
            if (hasta == Long.MAX_VALUE) hasta = salio + CALMA_MS
        }
        LaunchedEffect(hasta, descarta) {
            quieta = false
            if (descarta || hasta == Long.MAX_VALUE) return@LaunchedEffect
            delay(CALMA_MS)
            quieta = true
            abierta = true
        }
    }
}

/**
 * [loQueDice]: si cambia sin cerrarse la ventana, la espera empieza otra vez. [dedoDeAntes]: el que ya estaba en la pantalla al salir la ventana, que
 * a ella no le llega; lo dice [avisaSiHayDedo].
 */
@Composable
internal fun rememberCalmaDeLaVentana(loQueDice: Any?, dedoDeAntes: State<Boolean>, hastaConfirmar: Boolean = false): CalmaDeLaVentana {
    val enEscritorio = LocalEsEscritorio.current
    return remember { CalmaDeLaVentana(enEscritorio, hastaConfirmar) }.also { it.Vigila(loQueDice, dedoDeAntes) }
}

/** Para la pantalla de abajo: sólo mira, no se queda con ningún toque. */
internal fun Modifier.avisaSiHayDedo(hayDedo: MutableState<Boolean>) = pointerInput(hayDedo) {
    awaitPointerEventScope { while (true) hayDedo.value = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed } }
}

/** Los toques de TODA la ventana del POS: también los de las franjas y la barra de abajo. [modifier] va una vez, en su raíz: MainActivity y AppEscritorio. */
internal object ToquesDelPos {
    var cuantos by mutableIntStateOf(0)
        private set
    var dedos = emptySet<PointerId>()
        private set

    val modifier = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val cambios = awaitPointerEvent(PointerEventPass.Initial).changes
                if (cambios.none { it.pressed != it.previousPressed }) continue // sólo se movió
                cuantos++
                dedos = cambios.filter { it.pressed }.map { it.id }.toSet()
            }
        }
    }
}

private const val SIN_TOQUES_MS = 400L

/**
 * hz:01434b10:D2: lo que alguien abre para ELEGIR (una hoja, un formulario) no puede descartar toques: el descartado podía ser su elección. Aquí espera
 * la apertura: sale cuando pasan [SIN_TOQUES_MS] sin toques, así que los de más caen en el botón que la pidió, y ya abierta acepta todo.
 * Cuenta toques ([ToquesDelPos]), no horas: en WINDOWS el ratón y la pantalla táctil traen cada uno la suya.
 */
internal class AperturaSinToques {
    private var abre by mutableStateOf<(() -> Unit)?>(null)
    private var deAntes = emptySet<PointerId>()
    private var ventanas = 0

    val enCamino get() = abre != null

    /** El dedo que ya estaba puesto (el pulgar que detiene la tableta, la mano que desliza la lista) no la hace esperar. */
    fun pide(que: () -> Unit) {
        deAntes = ToquesDelPos.dedos
        ventanas = PantallaDelPos.ventanasAbiertas.value
        abre = que
    }

    fun olvida() {
        abre = null
    }

    @Composable
    fun Vigila() {
        val pantalla = LocalLifecycleOwner.current.lifecycle
        val vistos = ToquesDelPos.cuantos
        val abiertas by PantallaDelPos.ventanasAbiertas.collectAsState()
        LaunchedEffect(abre, vistos, abiertas) {
            val que = abre ?: return@LaunchedEffect
            if (PantallaDelPos.ventanasAbiertas.value > ventanas) return@LaunchedEffect olvida() // «Reloj checador», «Cambiar usuario»: aunque la cierren enseguida
            delay(SIN_TOQUES_MS)
            if (ToquesDelPos.cuantos != vistos || (ToquesDelPos.dedos - deAntes).isNotEmpty()) return@LaunchedEffect // el siguiente cambio la empieza otra vez
            olvida()
            // Se abrió otra ventana en este cuadro, o ya van saliendo y la pantalla se sigue pintando mientras se desvanece.
            if (PantallaDelPos.ventanasAbiertas.value <= ventanas && pantalla.currentState.isAtLeast(Lifecycle.State.STARTED)) que()
        }
    }
}
