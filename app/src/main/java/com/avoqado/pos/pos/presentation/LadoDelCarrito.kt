package com.avoqado.pos.pos.presentation

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.avoqado.pos.settings.domain.LocalAjustesDelAparato

/**
 * Ajustes › Lado del carrito (sólo en tablet). La fila de Cobrar y de la mesa: la entrada primero y el carrito al final.
 * «Derecha» y «Izquierda» son lados FÍSICOS (Codex código r1 #6): la FILA corre de izquierda a derecha o al revés, también en un
 * aparato en árabe, y cada hijo recibe la dirección que traía la pantalla: los textos, importes, teclado e íconos no se voltean.
 * En español (siempre de izquierda a derecha) «Derecha», el default, queda exactamente como hoy.
 */
@Composable
fun FilaConElCarrito(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val deLaPantalla = LocalLayoutDirection.current
    val deLaFila = if (LocalAjustesDelAparato.current.carritoALaIzquierda) LayoutDirection.Rtl else LayoutDirection.Ltr
    if (deLaFila == deLaPantalla) {
        Row(modifier, content = content)
        return
    }
    CompositionLocalProvider(LocalLayoutDirection provides deLaFila) {
        Row(modifier) { CompositionLocalProvider(LocalLayoutDirection provides deLaPantalla) { content() } }
    }
}

/** Dónde se abre el panel que sale del lado del carrito (detalle de un renglón o de un producto). */
@Composable
fun ladoDelPanel(): Alignment =
    if (LocalAjustesDelAparato.current.carritoALaIzquierda) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight
