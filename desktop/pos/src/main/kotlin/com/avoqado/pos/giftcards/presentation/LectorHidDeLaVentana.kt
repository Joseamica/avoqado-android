package com.avoqado.pos.giftcards.presentation

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

/** La ventana que sí lee la pistola. Windows ya la captura por PistolaDeLaVentana: aquí sólo se anota. El campo con foco envía con Enter/IME. */
@Composable
fun LectorHidDeLaVentana(procesar: (KeyEvent) -> Boolean) = VentanasYPistola.Registrar(lee = true)

/**
 * Como en ANDROID, lo que se lee con una ventana encima es de ella y no entra a la venta de atrás (hz:8ee25992:D1: «Cobro con saldo
 * recuperado» encima y el producto entraba sin verse). Aquí la pistola se capta antes que cualquier ventana, así que se anota cuál está
 * abierta y [VentanasYPistola.frenan] lo mira al entregar el código.
 */
@Composable
fun SinDisparosDeLaPistola() = VentanasYPistola.Registrar(lee = false)

/**
 * Las ventanas abiertas, en el orden en que se abrieron. No se anotan, y dejan leer: los paneles de la caja (pesar: founder, 18-nov, A′ en
 * precedentes.md), los menús y los avisos que se quitan solos (los vales se leen uno tras otro con «¡Vale agregado!» encima).
 */
object VentanasYPistola {
    private class Anotada(val ventana: FocusManager, val lee: Boolean)   // cada ventana trae su propio FocusManager
    private val abiertas = mutableListOf<Anotada>()

    /** La de arriba no lee la pistola: lo leído se tira. */
    fun frenan(): Boolean {
        val arriba = abiertas.map { it.ventana }.distinct().lastOrNull() ?: return false
        return abiertas.none { it.ventana === arriba && it.lee }
    }

    @Composable
    internal fun Registrar(lee: Boolean) {
        val ventana = LocalFocusManager.current
        DisposableEffect(ventana) {
            val anotada = Anotada(ventana, lee)
            abiertas += anotada
            onDispose { abiertas -= anotada }
        }
    }
}

/**
 * Como en ANDROID: el aviso que se quita solo no se queda con el teclado (hz:bddf63f4:D1, Codex r3 #4 y #6). Como diálogo, era la capa
 * con el foco: un disparo con el cursor en «Buscar» caía en él y se perdía. Así las teclas siguen en la pantalla de la caja. Ocupa toda
 * la ventana para que el clic que lo quita no apriete lo de abajo. Con botones es un diálogo como los demás.
 */
@Composable
fun VentanaDeAviso(pasajero: Boolean, alCerrar: () -> Unit, contenido: @Composable () -> Unit) {
    if (!pasajero) {
        Dialog(onDismissRequest = alCerrar, properties = DialogProperties(usePlatformDefaultWidth = false), content = contenido)
        return
    }
    val cerrar by rememberUpdatedState(alCerrar)
    AvisosPasajeros.Registrar { cerrar() }
    Popup(properties = PopupProperties(focusable = false)) {
        Box(Modifier.fillMaxSize().background(DialogProperties().scrimColor), contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { cerrar() } })
            contenido()
        }
    }
}

/**
 * Con un aviso que se quita solo en pantalla, cada Esc quita el más reciente y nunca llega a la ventana. Sin el foco, el Esc caía en la de
 * abajo y cerraba «Nombre y notas» con lo escrito (Codex r4 #1); adivinar qué está encima (el foco, la capa de arriba) dejaba otra esquina
 * cada ronda (r5-r7). Uno por Esc: «Revisa el saldo de la venta» no se va solo y no se lo lleva el Esc de otro aviso (r8 #1). Si un diálogo
 * se abrió después encima del aviso, el Esc quita el aviso y el siguiente es del diálogo (parada tras r7, 17-dic:
 * docs/audit/2026-12-17-pistola-con-aviso-y-buscador/direccion.md). Lo atiende el lector de la ventana ANTES que Compose.
 */
object AvisosPasajeros {
    private val abiertos = mutableListOf<() -> Unit>()
    private var abajo = false          // Esc presionado y todavía sin soltar
    private var ultimoEsc = 0L
    private var esDelAviso = false     // este Esc quitó un aviso: su tipeo, su repetición y su «soltar» tampoco llegan a la ventana
    private var tragarTipeo = false

    fun atenderEsc(e: java.awt.event.KeyEvent): Boolean {
        val tipeo = e.id == java.awt.event.KeyEvent.KEY_TYPED
        if (if (tipeo) e.keyChar != '\u001b' else e.keyCode != java.awt.event.KeyEvent.VK_ESCAPE) return false
        when (e.id) {
            java.awt.event.KeyEvent.KEY_PRESSED -> {
                // Sostenido, Windows lo repite sin soltarlo: la repetición no cierra nada si el Esc quitó un aviso o si llegó uno mientras
                // (cerraba la ventana de abajo, r5 #5 y r8 #2). Si el «soltar» se perdió (cambió de ventana), un Esc 1 s después es nuevo.
                val repetido = abajo && e.`when` - ultimoEsc <= REPETICION_MS
                abajo = true
                ultimoEsc = e.`when`
                if (repetido) {
                    tragarTipeo = esDelAviso || abiertos.isNotEmpty()
                    return tragarTipeo
                }
                val aviso = abiertos.lastOrNull()
                esDelAviso = aviso != null
                tragarTipeo = esDelAviso
                aviso?.invoke()
                return esDelAviso
            }
            java.awt.event.KeyEvent.KEY_TYPED -> return tragarTipeo.also { tragarTipeo = false }
            java.awt.event.KeyEvent.KEY_RELEASED -> { abajo = false; return esDelAviso.also { esDelAviso = false } }
        }
        return false
    }

    @Composable
    internal fun Registrar(cerrar: () -> Unit) = DisposableEffect(Unit) {
        abiertos += cerrar
        onDispose { abiertos -= cerrar }
    }

    private const val REPETICION_MS = 1_100L
}
