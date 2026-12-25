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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag

/** Los paneles abiertos, el de encima al final: sólo ése se queda con Tab (la ficha sobre el carrito del teléfono). */
private val panelesEncima = mutableStateListOf<FocusRequester>()

/**
 * WINDOWS (hz:24d26862:D7): un panel que se pinta encima de la pantalla SIN ser otra ventana. Tapaba los toques, pero Tab y Enter seguían en lo
 * de atrás: con el detalle de un artículo abierto, Enter quitaba un producto del carrito que no se veía. El panel toma el foco al abrir (en
 * ninguno de sus botones: Enter todavía no hace nada), Tab da la vuelta adentro y, si lo elegido desaparece, el foco vuelve a él. Va en el
 * panel y no atrás (`canFocus = false`, como en «Más»): las listas cortan esa regla y sus renglones seguían recibiendo Tab.
 *
 * Va en la caja de afuera del panel, ANTES de su `clickable`. En ANDROID no hace nada.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Modifier.panelEncima(): Modifier {
    if (!LocalEsEscritorio.current) return this
    val ancla = remember { FocusRequester() }
    var conFoco by remember { mutableStateOf(false) }
    DisposableEffect(ancla) {
        panelesEncima += ancla
        onDispose { panelesEncima -= ancla }
    }
    val arriba = panelesEncima.lastOrNull() === ancla
    LaunchedEffect(arriba, conFoco) { if (arriba && !conFoco) runCatching { ancla.requestFocus() } }
    return testTag("panel-encima")
        .focusRequester(ancla)
        .onFocusChanged { conFoco = it.hasFocus }
        .focusProperties { exit = { if (it == FocusDirection.Next || it == FocusDirection.Previous) ancla else FocusRequester.Default } }
        .focusable()
}
