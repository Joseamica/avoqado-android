package com.avoqado.pos.bloqueo

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.avoqado.pos.designsystem.components.MovimientoConTab
import com.avoqado.pos.designsystem.components.anilloDeFoco
import com.avoqado.pos.onlineorders.data.VentanaActiva
import java.awt.Frame
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowStateListener
import javax.swing.WindowConstants

/**
 * La ventana de la caja: la pone `Main.kt` al abrir y la quita al cerrar. Es la dueña del candado, que la sigue (posición, tamaño) y le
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
 * - una ventana PROPIA sin bordes, HIJA de la caja, de su tamaño y que la sigue al moverla: va siempre encima de la caja y de nadie más, y
 *   se minimiza y regresa con ella. Suelta, se podía minimizar sola y dejaba la venta a la vista (hz:f240839f:D3); «siempre encima», tapaba
 *   el programa que la cajera estuviera usando y lo que tecleaba caía en el PIN (hz:f240839f:D4);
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
    CubiertaDeLaCaja()
    // Si la caja ya estaba minimizada al taparse, WINDOWS enseñaría el candado solo: espera a que ella regrese (Codex bloqueo r1 #8).
    // De ahí en adelante WINDOWS lo esconde y lo regresa con la caja; esconderlo aquí le quitaría el teclado al PIN.
    var visible by remember(caja) { mutableStateOf(caja.extendedState and Frame.ICONIFIED == 0) }
    DialogWindow(
        visible = visible,
        create = {
            ComposeDialog(caja).apply {
                title = "Avoqado POS — Pantalla bloqueada"
                isUndecorated = true
                isResizable = false
                defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
                preferredSize = caja.size
                // Con otro programa al frente, aparece sobre la caja sin quitarle el teclado (hz:f240839f:D4).
                isAutoRequestFocus = VentanaActiva.activa.value
            }
        },
        dispose = ComposeDialog::dispose,
        update = { if (!it.isDisplayable) it.pack() }, // Compose pinta el primer cuadro antes de enseñarla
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
            val alRegresar = WindowStateListener { if (caja.extendedState and Frame.ICONIFIED == 0) visible = true }
            // Al volver a la app (clic en la caja o en la barra de tareas), el foco va al candado. Aquí y en todo el archivo, `toFront()` sin
            // `requestFocus()`: éste enfoca el MARCO de la ventana, que no oye teclas, y ni el PIN ni la caja escribían hasta dar un clic. Al pasar
            // al frente, la ventana le devuelve el foco a lo que lo tenía, con lo escrito y su cursor (hz:f240839f:D2, medido en WINDOWS).
            val alEnfocar = object : WindowAdapter() {
                override fun windowGainedFocus(e: WindowEvent?) {
                    // Al minimizarla, la caja recibe el foco un instante: el candado, ya escondido, se quedaría con el teclado.
                    if (caja.extendedState and Frame.ICONIFIED != 0) return
                    candado.isAutoRequestFocus = true
                    seguir()   // si se lo llevaron al otro monitor, un clic en la caja lo regresa
                    candado.toFront()
                }
            }
            caja.addComponentListener(alMover)
            caja.addWindowStateListener(alRegresar)
            caja.addWindowFocusListener(alEnfocar)
            VentanaDelCandadoAbierta.actual = candado
            seguir()
            onDispose {
                if (VentanaDelCandadoAbierta.actual === candado) VentanaDelCandadoAbierta.actual = null
                caja.removeComponentListener(alMover)
                caja.removeWindowStateListener(alRegresar)
                caja.removeWindowFocusListener(alEnfocar)
                // Sólo si el teclado era del candado: si la persona ya está en otro programa, la caja no se le pone encima.
                if (candado.isFocused) caja.toFront()
            }
        }
        Box(Modifier.anilloDeFoco()) { contenido() }
    }
}

/**
 * Bloqueada, la caja también se tapa por dentro (founder, 25-dic: docs/audit/2026-12-25-candado-de-windows/direccion.md). Con dos monitores,
 * Win+Mayús+→ se lleva sólo el candado, y con escalas distintas no la cubre toda: lo que asome no enseña la venta ni recibe el ratón.
 * Va en su propia capa, como el teclado en pantalla (`ConTecladoEnPantalla`): un diálogo ya abierto quedaría encima de un `Box` (auditoría r3).
 */
@Composable
internal fun CubiertaDeLaCaja() {
    val ventanas by PantallaDelPos.ventanasAbiertas.collectAsState()
    // Si se abre otra ventana ya bloqueada, la cubierta se vuelve a poner encima. Sin el foco: lo escrito a medias sigue en su campo (D2).
    key(ventanas) {
        Popup(properties = PopupProperties(focusable = false)) {
            Box(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).pointerInput(Unit) { detectTapGestures { } },
                contentAlignment = Alignment.Center,
            ) { Text("Pantalla bloqueada. Da clic para escribir tu PIN.", color = MaterialTheme.colorScheme.onBackground) }
        }
    }
}
