package com.avoqado.pos.bloqueo

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.avoqado.pos.designsystem.components.MovimientoConTab
import com.avoqado.pos.designsystem.components.anilloDeFoco
import java.awt.Frame
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowStateListener

/**
 * La ventana de la caja: la pone `Main.kt` al abrir y la quita al cerrar. El candado la sigue (posición, tamaño, minimizada) y le
 * devuelve el foco al destapar.
 */
object VentanaDeLaCaja {
    @Volatile var actual: ComposeWindow? = null
}

/** La ventana del candado mientras está abierta: con la caja tapada, sólo ella oye el teclado físico (`PistolaDeLaVentana`). */
object VentanaDelCandadoAbierta {
    @Volatile var actual: java.awt.Window? = null
}

/**
 * Reemplazo de escritorio de `app/src/main/java/.../bloqueo/VentanaDelCandado.kt` (ver excluidos.txt). Bloqueo de pantalla con PIN
 * (hz:5e806e4b), en WINDOWS:
 *
 * - una ventana PROPIA sin bordes, siempre encima, del tamaño de la ventana de la caja y que la sigue al moverla;
 * - tiene el foco; el PIN se escribe con clic, con el dedo o con el teclado de la PC (dígitos, Retroceso, Enter = «Entrar»;
 *   hz:4e87da3e:D12). Lo que el PIN no atiende (Esc, los atajos de la caja) se traga aquí. La pistola de códigos no llega: el
 *   lector (`PistolaDeLaVentana`) la reconoce por su ritmo y, con la caja tapada, tira el código en vez de entregarlo;
 * - al volver a la app, el foco va al candado; los atajos de la caja no hacen nada (`AtajosDeTeclado.atender`).
 *
 * Sin la ventana de la caja (pruebas), una capa a toda la ventana que no se cierra con Esc ni tocando afuera.
 */
@Composable
fun VentanaDelCandado(contenido: @Composable () -> Unit) {
    val caja = VentanaDeLaCaja.actual?.takeIf { it.isShowing }
    if (caja == null) {
        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false),
        ) { Box(Modifier.anilloDeFoco()) { contenido() } }
        return
    }
    val inicial = remember(caja) { caja.bounds }
    val estado = rememberWindowState(
        position = WindowPosition(inicial.x.dp, inicial.y.dp),
        size = DpSize(inicial.width.dp, inicial.height.dp),
    )
    // La caja minimizada: el candado se esconde con ella, también si ya lo estaba al taparse (Codex bloqueo r1 #8); siempre encima
    // taparía el programa que la cajera usa. Vuelve a aparecer cuando ella regresa a la caja.
    var visible by remember(caja) { mutableStateOf(caja.extendedState and Frame.ICONIFIED == 0) }
    Window(
        onCloseRequest = {},
        state = estado,
        visible = visible,
        title = "Avoqado POS — Pantalla bloqueada",
        undecorated = true,
        resizable = false,
        alwaysOnTop = true,
        focusable = true,
        // Primero atiende el teclado del PIN; lo que no le toca no sale de la ventana (hz:4e87da3e:D12: antes se tragaba TODO aquí,
        // antes de llegar al PIN, y la cajera sin pantalla táctil sólo podía destapar con el mouse).
        onKeyEvent = { true },
        onPreviewKeyEvent = { MovimientoConTab.alPresionar(it); false }, // es otra ventana: sus teclas no pasan por la de la caja
    ) {
        val candado = window
        DisposableEffect(caja, candado) {
            fun seguir() {
                if (candado.bounds != caja.bounds) candado.bounds = caja.bounds
            }
            val alMover = object : ComponentAdapter() {
                override fun componentMoved(e: ComponentEvent?) = seguir()
                override fun componentResized(e: ComponentEvent?) = seguir()
            }
            val alMinimizar = WindowStateListener { visible = caja.extendedState and Frame.ICONIFIED == 0 }
            // Al volver a la app (clic en la caja o en la barra de tareas), el foco va al candado. Aquí y en todo el archivo, `toFront()` sin
            // `requestFocus()`: éste enfoca el MARCO de la ventana, que no oye teclas, y ni el PIN ni la caja escribían hasta dar un clic. Al pasar
            // al frente, la ventana le devuelve el foco a lo que lo tenía, con lo escrito y su cursor (hz:f240839f:D2, medido en WINDOWS).
            val alEnfocar = object : WindowAdapter() {
                override fun windowGainedFocus(e: WindowEvent?) = candado.toFront()
            }
            caja.addComponentListener(alMover)
            caja.addWindowStateListener(alMinimizar)
            caja.addWindowFocusListener(alEnfocar)
            VentanaDelCandadoAbierta.actual = candado
            seguir()
            candado.toFront()
            onDispose {
                if (VentanaDelCandadoAbierta.actual === candado) VentanaDelCandadoAbierta.actual = null
                caja.removeComponentListener(alMover)
                caja.removeWindowStateListener(alMinimizar)
                caja.removeWindowFocusListener(alEnfocar)
                // Sólo si el teclado era del candado: si la persona ya está en otro programa, la caja no se le pone encima.
                if (candado.isFocused) caja.toFront()
            }
        }
        Box(Modifier.anilloDeFoco()) { contenido() }
    }
}
