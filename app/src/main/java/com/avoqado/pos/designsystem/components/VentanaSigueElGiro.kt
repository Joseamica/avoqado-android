package com.avoqado.pos.designsystem.components

import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider

/**
 * Para las ventanas a pantalla completa (`usePlatformDefaultWidth = false`). La caja ya no se rehace al girar, y Compose deja la
 * ventana con el ancho con el que nació: tras girar se quedaba angosta (CPAD, hz:254955fc:D1). Sólo actúa si de verdad cambió el ancho.
 */
@Composable
fun VentanaSigueElGiro() {
    val ventana = (LocalView.current.parent as? DialogWindowProvider)?.window
    val ancho = LocalConfiguration.current.screenWidthDp
    val alNacer = remember { ancho }
    LaunchedEffect(ventana, ancho) { if (ancho != alNacer) ventana?.setLayout(MATCH_PARENT, MATCH_PARENT) }
}
