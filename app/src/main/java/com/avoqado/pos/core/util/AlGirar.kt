package com.avoqado.pos.core.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.currentCompositeKeyHash
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel

internal class LoQueAguantaElGiro : ViewModel() { val cosas = HashMap<List<Any?>, Any?>() }

/**
 * Un `remember` que aguanta girar la tablet (Android rehace la pantalla) y nada más: se borra al salir de la pantalla y
 * muere con la app. No usar `rememberSaveable` para lo de un cobro: tras matar la app restaura sin mirar las llaves y el
 * efectivo o la tarjeta de un cliente aparecían en el cobro de otro (hz:254955fc:D1).
 */
@Suppress("UNCHECKED_CAST")
@Composable
fun <T : Any> rememberAlGirar(vararg llaves: Any?, inicial: () -> T): T {
    if (LocalViewModelStoreOwner.current == null) return remember(*llaves) { inicial() } // previews
    val almacen: LoQueAguantaElGiro = viewModel()
    val actividad = LocalContext.current.findActivity()
    val lugar = listOf<Any?>(currentCompositeKeyHash) + llaves
    val valor = remember(lugar) { almacen.cosas.getOrPut(lugar) { inicial() } as T }
    DisposableEffect(lugar) { onDispose { if (actividad?.isChangingConfigurations != true) almacen.cosas.remove(lugar) } }
    return valor
}
