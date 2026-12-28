package com.avoqado.pos.designsystem.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Lo que tarda el segundo toque de un doble toque. */
private const val DOBLE_TOQUE_MS = 500L

/** Qué tan lejos puede caer del primero: un dedo. */
private val AHI_MISMO = 48.dp

/**
 * hz:446f6f48:D9: false el primer medio segundo desde que [loQueSeVe] SE VE. La ventana que acaba de salir queda bajo el segundo toque de un
 * doble toque, que la contestaba sin leer: la pregunta en un teléfono, y sin internet el aviso, con «Entendido» donde estaba «Quitar» (visto en
 * una tableta). También sirve para una lista que se acomoda sola bajo el dedo (hz:99e19f75:D12).
 */
@Composable
internal fun yaSePudoLeer(loQueSeVe: Any): Boolean {
    var ya by remember(loQueSeVe) { mutableStateOf(false) }
    LaunchedEffect(loQueSeVe) {
        withFrameNanos { }
        delay(DOBLE_TOQUE_MS)
        ya = true
    }
    return ya
}

/** [yaSePudoLeer] para una hoja que cambia por dentro: recién abierta contesta luego luego; después de cada cambio de [pantalla] espera. */
@Composable
internal fun yaSePudoLeerTrasCambiar(pantalla: Any): Boolean {
    val cambios = remember { intArrayOf(-1) }
    remember(pantalla) { cambios[0]++ }
    return yaSePudoLeer(pantalla) || cambios[0] == 0
}

private class Toque(val donde: Offset?, val soltado: Long)

/**
 * El filtro del doble toque para una hoja que cambia por dentro: va en CADA pantalla suya, el mismo, porque recuerda el último toque.
 * Se traga un toque desde que empieza, entero: contesta al soltar, y soltarlo tarde no lo salva.
 * - Con [soloAhiMismo], sólo el segundo del doble toque que ABRIÓ esta pantalla: donde aquél y recién soltado. Quien entró con el teclado, o ya
 *   eligió otro lugar, no espera (Codex r6 #2, r8 #1).
 * - Sin él, cualquiera mientras no [ya] (ver [yaSePudoLeerTrasCambiar]).
 */
@Composable
internal fun sinElSegundoToque(ya: Boolean, soloAhiMismo: Boolean): Modifier {
    val ultimo = remember { arrayOf(Toque(null, 0)) }
    val yaAhora by rememberUpdatedState(ya)
    val soloAhi by rememberUpdatedState(soloAhiMismo)
    val elQueAbrio by rememberUpdatedState(remember(soloAhiMismo) { ultimo[0] })
    var aqui by remember { mutableStateOf<LayoutCoordinates?>(null) }
    return Modifier
        .onGloballyPositioned { aqui = it }
        .onPreviewKeyEvent { !yaAhora && (it.key == Key.Enter || it.key == Key.NumPadEnter) } // el segundo Enter tampoco
        .pointerInput(Unit) {
            fun esElSegundo(donde: Offset?, cuando: Long): Boolean {
                val primero = elQueAbrio.donde
                return donde != null && primero != null && cuando - elQueAbrio.soltado < DOBLE_TOQUE_MS && (donde - primero).getDistance() < AHI_MISMO.toPx()
            }
            awaitPointerEventScope {
                var tragar = false
                var donde: Offset? = null
                while (true) {
                    val evento = awaitPointerEvent(PointerEventPass.Initial)
                    if (evento.type == PointerEventType.Press) {
                        val dedo = evento.changes.firstOrNull { it.changedToDownIgnoreConsumed() } ?: evento.changes.first()
                        donde = aqui?.takeIf { it.isAttached }?.localToRoot(dedo.position)
                        tragar = if (soloAhi) esElSegundo(donde, dedo.uptimeMillis) else !yaAhora
                    }
                    if (evento.type == PointerEventType.Release) ultimo[0] = Toque(donde, evento.changes.first().uptimeMillis)
                    if (tragar) evento.changes.forEach { it.consume() }
                    if (evento.changes.none { it.pressed }) tragar = false
                }
            }
        }
}
