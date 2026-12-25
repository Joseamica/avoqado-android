package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.onFocusedBoundsChanged
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.dp

/** ¿Quien usa la caja se está moviendo con Tab? Lo alimenta la ventana de WINDOWS con cada tecla; escribir un carácter lo apaga. */
object MovimientoConTab {
    var activo by mutableStateOf(false)
        private set

    /** Lo elegido quedó detrás del cobro ([sinTeclasDetrasDelCobro]): ahí no se pinta, sería un recuadro vacío sobre la pantalla. */
    internal var tapado by mutableStateOf<(() -> Boolean)?>(null)

    fun loTapaElCobro() = tapado?.invoke() == true

    fun alTocar() { activo = false }

    fun alPresionar(e: KeyEvent) {
        if (e.type != KeyEventType.KeyDown) return
        val caracter = e.utf16CodePoint
        when {
            e.key == Key.Tab -> activo = true
            caracter in 33..0xFFFE && caracter != 127 -> activo = false // con Enter, espacio, flechas y Esc sigue
        }
    }
}

/**
 * WINDOWS (hz:24d26862:D7): un borde alrededor de lo elegido al moverse con Tab. El gris de Material casi no se nota sobre un botón blanco, y
 * en «modo rápido» no hay ninguno. Va una vez por ventana (la caja, cada diálogo, hoja o menú), no en cada botón: así marca también renglones,
 * casillas y tarjetas. Con el mouse o el dedo no sale. Sólo la caja mira [tapado]: lo elegido de la venta se conserva detrás del cobro, y las
 * ventanas encima de él sí pintan el suyo.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.anilloDeFoco(tapado: () -> Boolean = { false }): Modifier {
    if (!LocalEsEscritorio.current) return this
    val color = MaterialTheme.colorScheme.onSurface
    var ventana by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // Llega el mismo objeto cada vez que lo elegido se mueve (al deslizar): siempre se vuelve a pintar.
    var elegido by remember { mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()) }
    return onPlaced { ventana = it }
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) MovimientoConTab.alTocar()
            }
        }
        .onFocusedBoundsChanged { elegido = it }
        .drawWithContent {
            drawContent()
            if (!MovimientoConTab.activo || tapado()) return@drawWithContent
            val aqui = ventana?.takeIf { it.isAttached } ?: return@drawWithContent
            val lugar = elegido?.takeIf { it.isAttached }?.let { aqui.localBoundingBoxOf(it) } ?: return@drawWithContent
            // El ancla de una hoja y el fondo del cobro miden casi lo que la ventana: no son algo que se pueda tocar.
            if (lugar.isEmpty || (lugar.width >= size.width && lugar.height >= size.height * 0.8f)) return@drawWithContent
            val marco = lugar.inflate(3.dp.toPx())
            drawRoundRect(color, marco.topLeft, marco.size, CornerRadius(12.dp.toPx()), Stroke(2.dp.toPx()))
        }
}
