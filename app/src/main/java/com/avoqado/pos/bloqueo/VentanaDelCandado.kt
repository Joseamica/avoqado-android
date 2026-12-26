package com.avoqado.pos.bloqueo

import android.content.Context
import android.view.KeyEvent
import android.view.Window
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.pos.designsystem.components.ImmersiveWindow
import com.avoqado.pos.navigation.FormatterEntryPoint
import com.avoqado.pos.pos.data.LectorHidBus
import dagger.hilt.android.EntryPointAccessors

// 🔴 Archivo SÓLO de Android (ComponentDialog, AbstractComposeView): el POS de WINDOWS lo excluye en desktop/pos/excluidos.txt y
// compila su reemplazo, desktop/pos/src/main/kotlin/com/avoqado/pos/bloqueo/VentanaDelCandado.kt (ventana propia, hija de la caja).
// Si cambias este archivo, revisa el reemplazo y corre `./gradlew -p desktop :pos:actualizarHuellas`.

/**
 * La ventana del candado (bloqueo de pantalla con PIN, hz:5e806e4b): propia, a pantalla completa, encima de la ventana del POS del
 * personal y en SU pantalla (la del cliente y el kiosco nunca se tapan). Lo de abajo sigue corriendo.
 *
 * - NO se cancela con «Atrás» ni tocando afuera: se quita con el PIN, «Cerrar sesión» o cuando se apaga el ajuste.
 * - NO es un `Dialog` de Compose: en la D3 ése nunca llega a pantalla completa (mide con `screenHeightDp`); es un `ComponentDialog`
 *   con su vista de Compose, como `VisorDeFoto`.
 * - Si algo que se abrió solo queda encima (un aviso que no esperó), el candado se vuelve a poner arriba.
 * - Las teclas pasan primero por el lector de códigos: una ráfaga de la pistola se consume y se descarta (la caja está tapada).
 */
@Composable
fun VentanaDelCandado(contenido: @Composable () -> Unit) {
    val context = LocalContext.current
    val padre = rememberCompositionContext()
    val actual by rememberUpdatedState(contenido)
    val ciclo = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(context) {
        val lector = runCatching {
            EntryPointAccessors.fromApplication(context.applicationContext, FormatterEntryPoint::class.java).lectorHidBus()
        }.getOrNull()
        val dialogo = DialogoDelCandado(context, lector) { ciclo.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        dialogo.setCancelable(false)
        dialogo.setCanceledOnTouchOutside(false)
        // «Atrás» no destapa la caja.
        dialogo.onBackPressedDispatcher.addCallback(dialogo, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = Unit })
        dialogo.setContentView(
            VistaDelCandado(dialogo.context, dialogo.window!!) {
                ImmersiveWindow()
                actual()
            }.apply { setParentCompositionContext(padre) },
        )
        dialogo.show()
        onDispose { dialogo.dismiss() }
    }
}

private class DialogoDelCandado(
    context: Context,
    private val lector: LectorHidBus?,
    private val alFrente: () -> Boolean,
) : ComponentDialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (lector?.procesar(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) window?.decorView?.postDelayed(::subirSiQuedoDebajo, ESPERA_PARA_SUBIR_MS)
    }

    /** Otra ventana de la app quedó encima: se quita y se vuelve a poner, así queda arriba. Fuera del frente no se toca. */
    private fun subirSiQuedoDebajo() {
        val ventana = window ?: return
        val vista = ventana.decorView
        if (!isShowing || vista.hasWindowFocus() || !alFrente()) return
        runCatching {
            ventana.windowManager.removeViewImmediate(vista)
            ventana.windowManager.addView(vista, ventana.attributes)
        }
    }

    private companion object {
        const val ESPERA_PARA_SUBIR_MS = 400L
    }
}

/** La vista da su ventana a [ImmersiveWindow] (que la busca en `LocalView.current.parent`), como en `VisorDeFoto`. */
private class VistaDelCandado(
    context: Context,
    override val window: Window,
    private val contenido: @Composable () -> Unit,
) : AbstractComposeView(context), DialogWindowProvider {
    @Composable
    override fun Content() = contenido()
}
