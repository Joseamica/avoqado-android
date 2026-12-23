package com.avoqado.pos.designsystem.components

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalView
import java.util.WeakHashMap

/**
 * Mientras esté compuesta, la pantalla no se apaga sola (en WINDOWS, la PC no se duerme). La piden a la vez la raíz —con un pedido de salida de hoy
 * esperando, hz:a5bfc2b4:D1—, «Pedidos en línea» y la pantalla de cocina, y las tres están en la MISMA vista: se cuenta quién la pide y sólo la
 * apaga la última que la suelta. 🔴 Nadie más prende `keepScreenOn` a mano: al salir se la apagaría a las demás.
 *
 * Con la `keepScreenOn` de la vista, nunca FLAG_KEEP_SCREEN_ON: no existe en el adaptador de escritorio.
 */
@Composable
fun PantallaPrendida() {
    val vista = LocalView.current
    DisposableEffect(vista) {
        peticiones.merge(vista, 1, Int::plus)
        onDispose { vista.keepScreenOn = peticiones.merge(vista, -1, Int::plus)!! > 0 }
    }
    // 🔴 Un cuadro después, nunca al componerse: con la ventana a medio abrir ANDROID deja la bandera para la siguiente pasada sin pedirla, y en una
    // pantalla quieta (la del candado) esa pasada no llega: la tablet se dormía con comandas por salir (SAMSUNG, 23-dic).
    LaunchedEffect(vista) {
        withFrameNanos { }
        vista.keepScreenOn = true
    }
}

/** Cuántas la piden en cada vista: cada ventana tiene la suya (la del candado es otra). Sólo se toca en el hilo de la pantalla. */
private val peticiones = WeakHashMap<View, Int>()
