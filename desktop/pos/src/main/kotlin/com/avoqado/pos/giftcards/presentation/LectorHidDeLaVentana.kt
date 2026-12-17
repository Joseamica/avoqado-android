package com.avoqado.pos.giftcards.presentation

import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

// Windows ya captura por PistolaDeLaVentana; el campo con foco envía con Enter/IME.
@Composable
fun LectorHidDeLaVentana(procesar: (KeyEvent) -> Boolean) = Unit

// En Windows la pistola sólo se escucha en la ventana de la caja (LectorDePistola).
@Composable
fun SinDisparosDeLaPistola() = Unit

// El aviso de siempre: en Windows la pistola no depende del foco de esta ventana.
@Composable
fun VentanaDeAviso(@Suppress("UNUSED_PARAMETER") pasajero: Boolean, alCerrar: () -> Unit, contenido: @Composable () -> Unit) =
    Dialog(onDismissRequest = alCerrar, properties = DialogProperties(usePlatformDefaultWidth = false), content = contenido)
