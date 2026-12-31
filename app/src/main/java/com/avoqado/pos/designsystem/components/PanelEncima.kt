package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag

/**
 * Algo que se pinta encima de la pantalla SIN ser otra ventana. [lugar] = qué tan arriba se pinta: en su [ventana] gana el más alto y, si
 * empatan, la última.
 */
private class Capa(val lugar: Int, val ventana: FocusManager) {
    val ancla = FocusRequester()
    fun esLaDeArriba(): Boolean {
        val suyas = capas.filter { it.ventana === ventana }
        return suyas.lastOrNull { capa -> suyas.none { it.lugar > capa.lugar } } === this
    }
}

private val capas = mutableStateListOf<Capa>()

/** ¿Hay una capa encima de la pantalla? Lo de atrás lo mira para no recibir teclas ([sinTeclasDetrasDelCobro]). En ANDROID, nunca. */
fun hayCapaEncima(): Boolean = capas.isNotEmpty()

@Composable
private fun recordarCapa(lugar: Int): Capa {
    val ventana = LocalFocusManager.current // uno por ventana: un diálogo trae el suyo
    val capa = remember(lugar, ventana) { Capa(lugar, ventana) }
    DisposableEffect(capa) {
        capas += capa
        onDispose { capas -= capa }
    }
    return capa
}

/** El cobro: cuenta como capa (lo que tapa no recibe teclas), pero no toma el foco ni encierra a Tab: trae adentro sus propios paneles. */
@Composable
fun CapaDelCobro() {
    if (LocalEsEscritorio.current) recordarCapa(lugar = 1)
}

/**
 * WINDOWS (hz:24d26862:D7): un panel que se pinta encima de la pantalla SIN ser otra ventana. Tapaba los toques, pero Tab y Enter seguían en lo
 * de atrás: con el detalle de un artículo abierto, Enter quitaba un producto del carrito que no se veía. El teclado es siempre del que se VE
 * arriba (founder, 25-dic): toma el foco al abrir (en ninguno de sus botones: Enter todavía no hace nada), Tab da la vuelta adentro y, si lo
 * elegido desaparece, el foco vuelve a él. El que quedó tapado no recibe ni Enter ni letras hasta que vuelve a verse.
 *
 * [lugar]: sólo si se pinta más abajo (0, -1) o más arriba (2) que los demás aunque se haya abierto en otro orden. Uno mal puesto se queda sin
 * teclado.
 * Va en la caja de afuera del panel, ANTES de su `clickable`, y nunca un panel DENTRO de otro. En ANDROID no hace nada.
 */
@Composable
fun Modifier.panelEncima(lugar: Int = 1): Modifier {
    if (!LocalEsEscritorio.current) return this
    val capa = recordarCapa(lugar)
    var conFoco by remember { mutableStateOf(false) }
    val arriba = capa.esLaDeArriba()
    LaunchedEffect(arriba, conFoco) { if (arriba && !conFoco) runCatching { capa.ancla.requestFocus() } }
    return testTag("panel-encima")
        .sinTeclasDetrasDelCobro { !capa.esLaDeArriba() }
        .focusRequester(capa.ancla)
        .onFocusChanged { conFoco = it.hasFocus }
        .tabDaLaVuelta(capa.ancla) { capa.esLaDeArriba() }
        .focusable()
}

/** El ancla de la [tiraEncima] mientras se ve. */
private var tira by mutableStateOf<FocusRequester?>(null)

/** Las anclas de los cobros abiertos ([tabEntraAqui]); manda el último: una cuenta puede abrirse encima de otra. */
private val cobros = mutableStateListOf<FocusRequester>()

/**
 * Tab desde la pantalla de atrás sigue en lo que se ve: la tira, o el cobro si la tiene [tapada]. De botón en botón recorría los que no se ven.
 * No consume la tecla. Mayús+Tab no salta al cobro: desde su ancla regresaría a lo tapado sin llegar nunca a sus últimos botones.
 */
internal fun tabSigueEnLoDeArriba(e: KeyEvent, tapada: Boolean): Boolean {
    if (e.key == Key.Tab && e.type == KeyEventType.KeyDown) {
        (cobros.lastOrNull().takeIf { tapada && !e.isShiftPressed } ?: tira)?.let { runCatching { it.requestFocus() } }
    }
    return false
}

/**
 * WINDOWS (hz:2d85d6fc:D6): el cobro no toma el teclado al abrir (trae sus propios campos y paneles), pero el primer Tab desde la venta tapada
 * entra a él. Sin esto, tras elegir la propina con Enter, Tab recorría la venta de atrás sin marcar nada. Va en la caja de afuera del cobro.
 */
@Composable
fun Modifier.tabEntraAqui(): Modifier {
    if (!LocalEsEscritorio.current) return this
    val ancla = remember { FocusRequester() }
    DisposableEffect(ancla) {
        cobros += ancla
        onDispose { cobros -= ancla }
    }
    return focusRequester(ancla).focusable()
}

/**
 * Una tira que deja viva la pantalla de atrás («¿Algo más?»). Toma el foco al salir y Tab da la vuelta en ella, para no caer en lo que tapa; un
 * clic en la venta se lo lleva y se escribe normal, así que no es un [panelEncima]. En la caja de afuera, del alto de la ventana.
 */
@Composable
fun Modifier.tiraEncima(): Modifier {
    if (!LocalEsEscritorio.current) return this
    val ancla = remember { FocusRequester() }
    DisposableEffect(ancla) {
        tira = ancla
        onDispose { if (tira === ancla) tira = null }
    }
    LaunchedEffect(ancla) { runCatching { ancla.requestFocus() } }
    return focusRequester(ancla).tabDaLaVuelta(ancla) { true }.focusable()
}

@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.tabDaLaVuelta(ancla: FocusRequester, siempreQue: () -> Boolean): Modifier = focusProperties {
    // Desde el ancla misma no hay `exit`: Mayús+Tab recién abierto caía en el botón tapado de atrás. Ahí se queda (hacia atrás no da la vuelta).
    previous = if (siempreQue()) FocusRequester.Cancel else FocusRequester.Default
    exit = { if (siempreQue() && (it == FocusDirection.Next || it == FocusDirection.Previous)) ancla else FocusRequester.Default }
}

/** Un fondo que se toca (cerrar al tocar afuera, detener el toque) pero no se elige con Tab: es enorme, sale sin borde y Enter lo oprimía. */
fun Modifier.sinElegirseConTab(): Modifier = focusProperties { canFocus = false }
