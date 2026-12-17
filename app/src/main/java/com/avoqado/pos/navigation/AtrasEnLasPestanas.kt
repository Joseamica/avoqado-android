package com.avoqado.pos.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable

/** Ir a una pestaña: la que se deja guarda su estado y la que se abre recupera el suyo. */
internal fun NavController.irAPestana(ruta: String) {
    navigate(ruta) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

/**
 * Una pestaña de la barra. «Atrás» (botón o gesto) en una que no es la de inicio va a la de inicio guardando ésta, igual que tocarla.
 * Sin esto la librería la saca de la pila y borra lo capturado: en modo Mesas, la venta a medias de Cobrar (hz:7bbc2870:D1).
 * Con el cobro abierto no hace nada: de ahí se sale con la ✕ o «Cancelar» ([PestanaDeLaBarra.cobrandoEnCobrar]).
 * 🔴 El `BackHandler` va ANTES del contenido: gana el último en registrarse, así que las hojas y pantallas de adentro se cierran primero.
 */
internal fun NavGraphBuilder.pestana(
    navController: NavController,
    ruta: String,
    cobrando: () -> Boolean = { false },
    contenido: @Composable () -> Unit,
) = composable(ruta) {
    val inicio = navController.graph.findStartDestination().route
    val enCobro = cobrando()
    BackHandler(enabled = enCobro || ruta != inicio) {
        if (!enCobro && inicio != null) navController.irAPestana(inicio)
    }
    contenido()
}
