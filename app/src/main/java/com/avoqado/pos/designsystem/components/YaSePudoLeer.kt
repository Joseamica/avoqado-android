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

/**
 * El filtro del doble toque para una hoja que cambia por dentro: va en CADA pantalla suya, el mismo, porque recuerda dónde fue el último toque.
 * Mientras no [ya] (ver [yaSePudoLeerTrasCambiar]) se traga el toque que empieza, entero: contesta al soltar, y soltarlo tarde no lo salva.
 * Con [soloAhiMismo] nada más el que cae donde el anterior, que es el segundo de un doble toque; en otro lugar es de alguien que ya eligió.
 */
@Composable
internal fun sinElSegundoToque(ya: Boolean, soloAhiMismo: Boolean): Modifier {
    val yaAhora by rememberUpdatedState(ya)
    val soloAhi by rememberUpdatedState(soloAhiMismo)
    var aqui by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var ultimo by remember { mutableStateOf<Offset?>(null) }
    return Modifier
        .onGloballyPositioned { aqui = it }
        .onPreviewKeyEvent { !yaAhora && (it.key == Key.Enter || it.key == Key.NumPadEnter) } // el segundo Enter tampoco
        .pointerInput(Unit) {
            awaitPointerEventScope {
                var tragar = false
                while (true) {
                    val evento = awaitPointerEvent(PointerEventPass.Initial)
                    if (evento.type == PointerEventType.Press) {
                        val toque = aqui?.takeIf { it.isAttached }?.localToRoot(evento.changes.first().position)
                        val antes = ultimo
                        val ahiMismo = toque == null || antes == null || (toque - antes).getDistance() < AHI_MISMO.toPx()
                        tragar = !yaAhora && (!soloAhi || ahiMismo)
                        ultimo = toque
                    }
                    if (tragar) evento.changes.forEach { it.consume() }
                    if (evento.changes.none { it.pressed }) tragar = false
                }
            }
        }
}
