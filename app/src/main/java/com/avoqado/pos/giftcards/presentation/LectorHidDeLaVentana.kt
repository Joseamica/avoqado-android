package com.avoqado.pos.giftcards.presentation

import android.app.Dialog as DialogoDeAndroid
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.avoqado.pos.designsystem.components.ImmersiveWindow
import com.avoqado.pos.timeclock.presentation.PinEnPantalla
import java.util.WeakHashMap

@Composable
fun LectorHidDeLaVentana(procesar: (KeyEvent) -> Boolean) {
    val actual by rememberUpdatedState(procesar)
    val dialogo = (LocalView.current.parent as? DialogWindowProvider)?.window?.callback as? DialogoDeAndroid
    DisposableEffect(dialogo) {
        val soltar = dialogo?.let { escucharLectorEnDialogo(it) { evento -> actual(evento) } }
        onDispose { soltar?.invoke() }
    }
}

/**
 * Con una ventana encima, las teclas de la pistola no pasan por `MainActivity`: su Enter apretaba el botón con el foco. En «Cambio» un
 * disparo con «Elige cómo se paga la diferencia» abierta cobró en efectivo sin que nadie lo tocara (Sunmi D3, 15-dic).
 *
 * Los botones de una ventana se aprietan con el dedo: ningún Enter los aprieta. No se intenta saber si es de la pistola o de una persona
 * (por ritmo, por las letras de antes): cada regla dejaba pasar un disparo o le quitaba el Enter a la persona (PR #561, cinco rondas), y
 * en ANDROID no hay teclado (founder, 17-nov). Con el cursor en un campo o un PIN en ESTA ventana, el Enter llega como siempre.
 */
@Composable
fun SinDisparosDeLaPistola() {
    val vista = LocalView.current
    LectorHidDeLaVentana { e -> enterParaUnBoton(e, vista) }
}

/**
 * La ventana de los avisos de la casa. Uno [pasajero] (se quita solo, sin botones) NO toma el foco: al tomarlo a media ráfaga, Android le
 * daba unas letras del código a la caja y otras al aviso, o las tiraba, y el disparo se perdía (hz:bddf63f4:D1, Sunmi D3). Así la pistola
 * sigue entrando en la ventana que ya la tenía, con la regla de esa ventana.
 *
 * Sin el foco, lo que se toca fuera pasaría a la pantalla de abajo (cerrar el aviso apretaría «Cobrar») y «atrás» también: por eso ocupa
 * toda la pantalla y los dos se atienden aquí. El que no es pasajero es el diálogo de siempre, igual que en `develop` (Codex r11 #1: a toda
 * la pantalla, tocar el margen junto al recuadro lo cerraba).
 */
@Composable
fun VentanaDeAviso(pasajero: Boolean, alCerrar: () -> Unit, contenido: @Composable () -> Unit) {
    if (!pasajero) {
        Dialog(onDismissRequest = alCerrar, properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true, usePlatformDefaultWidth = false)) {
            SinDisparosDeLaPistola()
            contenido()
        }
        return
    }
    val cerrar by rememberUpdatedState(alCerrar)
    // Con otra ventana de la caja abierta («Nombre y notas», «Ordenar») la pistola ya no iba a la caja: el aviso toma el foco como antes y
    // «atrás» lo cierra a él, no a la ventana de abajo con lo escrito (Codex r3 #5). Se cuentan las ventanas de la caja y no el foco: la
    // barra de notificaciones también se lo quita y no es una ventana de la caja (r4 #2).
    BackHandler(enabled = pasajero && otrasVentanas.intValue == 0) { cerrar() }
    Dialog(onDismissRequest = { cerrar() }) {
        // Se lee aquí, al mostrarse: una ventana que se cierra en ese mismo cambio («¡Cliente guardado!») ya no cuenta.
        val sinFoco = pasajero && otrasVentanas.intValue == 0
        val ventana = (LocalView.current.parent as? DialogWindowProvider)?.window
        if (pasajero) DisposableEffect(ventana) {
            val dialogo = ventana?.callback as? DialogoDeAndroid
            dialogo?.let { pasajeros += it }
            // Con el foco, las teclas siguen siendo de la ventana de abajo (la ficha en el teléfono lee la pistola); sólo «atrás» es del aviso
            // (Codex r5 #1). Sin el foco no le llega ninguna. Se queda en `pasajeros` hasta que se va: así nunca cuenta como otra ventana.
            val soltar = dialogo?.let { escucharLectorEnDialogo(it) { e -> e.keyCode != KeyEvent.KEYCODE_BACK && ventanaDeAbajo()?.let { abajo -> abajo.dispatchKeyEvent(e); true } == true } }
            onDispose { soltar?.invoke() }
        }
        // En la composición y no en un efecto: antes de que la ventana se muestre (como `ImmersiveWindow`).
        remember(ventana, sinFoco) {
            ventana?.setFlags(if (sinFoco) FLAG_NOT_FOCUSABLE else 0, FLAG_NOT_FOCUSABLE)
            // Con `usePlatformDefaultWidth = false` Compose le pone la medida sin las barras del sistema: sobraban 126 px de la caja (D3).
            ventana?.setLayout(MATCH_PARENT, MATCH_PARENT)
        }
        ImmersiveWindow()   // a toda la pantalla sacaba el dock y las barras de Android; trae también el filtro de la pistola
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { cerrar() } })
            contenido()
        }
    }
}

/** La misma regla para las ventanas y para la pantalla principal (`MainActivity`), donde va el cobro del mostrador: «Pagar con saldo». */
internal fun enterParaUnBoton(e: KeyEvent, conElFoco: View?): Boolean =
    (e.keyCode == KeyEvent.KEYCODE_ENTER || e.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
        (conElFoco == null || !conElFoco.onCheckIsTextEditor() && conElFoco !in PinEnPantalla.ventanas)

/** Android guarda UN oyente por ventana y el segundo borraba al primero: aquí caben el lector de la hoja y el filtro de la pistola. */
private val oyentes = WeakHashMap<DialogoDeAndroid, MutableList<(KeyEvent) -> Boolean>>()

/** Las ventanas de la caja abiertas (todas pasan por aquí con `ImmersiveWindow`) que no son un aviso pasajero (hz:bddf63f4:D1). */
private val pasajeros = java.util.Collections.newSetFromMap(WeakHashMap<DialogoDeAndroid, Boolean>())
private val otrasVentanas = mutableIntStateOf(0)
private fun recontar() { otrasVentanas.intValue = oyentes.keys.count { it !in pasajeros } }

/** En qué orden se abrieron: la de más arriba es la última (hz:bddf63f4:D1). */
private val llegada = WeakHashMap<DialogoDeAndroid, Long>()
private var turno = 0L
private fun ventanaDeAbajo() = oyentes.keys.filter { it !in pasajeros }.maxByOrNull { llegada[it] ?: -1L }

internal fun escucharLectorEnDialogo(dialogo: DialogoDeAndroid, procesar: (KeyEvent) -> Boolean): () -> Unit {
    val deEstaVentana = oyentes.getOrPut(dialogo) { mutableListOf() }
    llegada.getOrPut(dialogo) { turno++ }
    deEstaVentana += procesar
    recontar()
    // Todos ven cada tecla, aunque otro ya se la haya quedado: el lector necesita el Enter que cierra el código.
    dialogo.setOnKeyListener { _, _, evento -> deEstaVentana.toList().map { it(evento) }.any { it } }
    return {
        deEstaVentana -= procesar
        if (deEstaVentana.isEmpty()) {
            oyentes -= dialogo
            llegada -= dialogo
            dialogo.setOnKeyListener(null)
        }
        recontar()
    }
}
