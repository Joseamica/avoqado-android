package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.IntSize

/**
 * La rueda del mouse mueve una fila que se desliza de lado (mesas de una reserva, personal, filtros). Sin esto, en una PC sin
 * pantalla táctil sólo servía Shift+rueda o el tabulador (hz:b0318b41:D12). El dedo no cambia. [fila] es el MISMO estado de
 * la `LazyRow` o del `horizontalScroll`, y va ANTES (por fuera) de ese `horizontalScroll`.
 *
 * La rueda sigue siendo de la hoja que baja cuando la fila ya no tiene a dónde ir, cuando cabe entera, o cuando la hoja
 * venía bajando y la fila sólo pasó por debajo del mouse.
 */
fun Modifier.ruedaDeLado(fila: ScrollableState): Modifier = this then RuedaDeLadoElemento(fila)

/** Una fila que se acaba de mover en la pantalla va a bordo de una hoja que está bajando: en este rato no le quita la rueda. */
internal const val PAUSA_TRAS_MOVERSE_MS = 400L

private data class RuedaDeLadoElemento(val fila: ScrollableState) : ModifierNodeElement<RuedaDeLadoNodo>() {
    override fun create() = RuedaDeLadoNodo(fila)
    override fun update(node: RuedaDeLadoNodo) { node.fila = fila }
    override fun InspectorInfo.inspectableProperties() { name = "ruedaDeLado" }
}

private class RuedaDeLadoNodo(var fila: ScrollableState) :
    Modifier.Node(), PointerInputModifierNode, GlobalPositionAwareModifierNode {
    private var seMovioEn = System.nanoTime()
    private var donde = Offset.Unspecified

    // También avisa cuando la fila se desliza por dentro: eso no es moverse, y contarlo dejaba pasar sólo una vuelta cada 400 ms.
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        val ahora = coordinates.positionInRoot()
        if (ahora != donde) { donde = ahora; seMovioEn = System.nanoTime() }
    }

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        // Main va de adentro hacia afuera: después de la fila (Shift+rueda ya es suya) y antes que la hoja.
        if (pass != PointerEventPass.Main || pointerEvent.type != PointerEventType.Scroll) return
        val cambio = pointerEvent.changes.firstOrNull() ?: return
        if (cambio.isConsumed || cambio.scrollDelta.x != 0f || cambio.scrollDelta.y == 0f) return
        if (System.nanoTime() - seMovioEn < PAUSA_TRAS_MOVERSE_MS * 1_000_000) return
        // Por vuelta, lo mismo que avanza Shift+rueda en Windows: 3 renglones de 1/20 del ancho.
        if (fila.dispatchRawDelta(cambio.scrollDelta.y * bounds.width * 3 / 20) != 0f) pointerEvent.changes.forEach { it.consume() }
    }

    override fun onCancelPointerInput() = Unit
}
