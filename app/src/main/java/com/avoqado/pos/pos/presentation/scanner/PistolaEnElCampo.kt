package com.avoqado.pos.pos.presentation.scanner

import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import com.avoqado.pos.pos.data.CodigoLeido
import com.avoqado.pos.pos.data.LectorHidBus

/**
 * La pistola con el cursor en un campo (hz:f28a005c:D8, Sunmi D3). Android le da las teclas primero al teclado (Gboard), que las
 * escribe: no llegan a `MainActivity` ni a su `LectorHidBus`, y el código se pegaba a lo que ya estaba («AguaBEBIDAS'001»).
 *
 * Aquí sólo se MIRAN antes del teclado y no se le quita ninguna: a quien escribe rápido en un teclado físico no se le pierden letras, y
 * en una caja que se salta el teclado (Sunmi, opción «pistola») el lector general ve la ráfaga completa, con su Enter. Lo que el
 * teclado alcance a escribir puede llegar después de [alLeer]: quien lo usa lo ignora.
 *
 * En WINDOWS no hace nada: con un campo escribiendo, la pistola teclea ahí a propósito (`LectorDePistola`).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Modifier.pistolaEnElCampo(alLeer: (CodigoLeido) -> Unit): Modifier {
    val actual by rememberUpdatedState(alLeer)
    val mirador = remember { LectorHidBus() }
    LaunchedEffect(mirador) { mirador.leidos.collect { actual(it) } }
    return onPreInterceptKeyBeforeSoftKeyboard { e ->
        (e.nativeKeyEvent as? KeyEvent)?.let(mirador::procesar)
        false
    }
}
