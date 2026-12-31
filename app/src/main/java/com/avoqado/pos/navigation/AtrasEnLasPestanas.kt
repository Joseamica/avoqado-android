package com.avoqado.pos.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable

/** Lo que se quita de encima de «Más» para abrir la bandeja de pedidos. Una cita a medio capturar NO: la bandeja se abre al volver a «Más». */
private val SOLO_CONSULTA = setOf("waitlist", "my-class-now", "activate-reservations")

/**
 * Cierra la pantalla de la mesa y nada más: si el MESERO ya está en otra pestaña cuando el SERVIDOR contesta, no le quita la que está viendo
 * (hz:dcc82294:D6). Al volver a «Mesas», la mesa que ya no está abierta se cierra sola.
 */
internal fun NavController.cerrarLaMesa() { popBackStack(RUTA_DE_LA_MESA, inclusive = true) }
internal const val RUTA_DE_LA_MESA = "table-order"

/** El plano o la cuenta de una mesa: ahí se atiende a la mesa, no a la venta de «Cobrar» (hz:2eb4740a:D8). */
internal fun esDeMesas(ruta: String): Boolean = ruta == MainTab.TABLES.route || ruta == RUTA_DE_LA_MESA

/**
 * Abrir o cerrar, sólo si [desde] sigue siendo la pantalla de encima: mientras una sale o se cierra, sus botones siguen tomando toques. En la CPAD,
 * picando «Cancelar» en la ficha de una cita se encimaban cuatro hojas y a veces la caja quedaba en blanco (hz:0e9fdf20:D4).
 */
internal fun NavController.abreDesde(desde: NavBackStackEntry, ruta: String) { if (estaEncima(desde)) navigate(ruta) }
internal fun NavController.cierraDesde(desde: NavBackStackEntry) { if (estaEncima(desde)) popBackStack() }
internal fun NavController.estaEncima(pantalla: NavBackStackEntry) = currentBackStackEntry?.id == pantalla.id

/**
 * Ir a una pestaña: la que se deja guarda su estado y la que se abre recupera el suyo. Con [aSuRaiz] se quita la pantalla de consulta que
 * tuviera encima: la bandeja de pedidos la abre la pestaña, no lo de encima (hz:d4b40380:D3).
 */
internal fun NavController.irAPestana(ruta: String, aSuRaiz: Boolean = false) {
    // Un alta a medio guardar se cancelaría al salir (hz:94a235df:D3). Todo cambio de pestaña pasa por aquí.
    if (com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta.value) return
    // Con el cobro de una mesa a la vista, irse lo desmontaba con la mesa todavía «cobrando», y «Cobrar» vaciaba su venta para poner la de
    // la mesa (hz:d4b40380:D3). Se sale con la ✕ o «Cancelar».
    if (com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.value) return
    navigate(ruta) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
    if (aSuRaiz && currentDestination?.route in SOLO_CONSULTA) popBackStack(ruta, inclusive = false)
}

/**
 * «Atrás» cierra lo que «Más» tiene encima, como su flecha (hz:94a235df:D12). Va ANTES de esas pantallas: las de adentro (una sección,
 * un detalle, el corte) se registran después y ganan. Con un cobro abierto o un alta a medio guardar no se sale, igual que las pestañas.
 */
@Composable
internal fun AtrasCierraLoDeEncima(hayAlgo: Boolean, cerrar: () -> Unit) = BackHandler(enabled = hayAlgo) {
    if (!com.avoqado.pos.payment.domain.PaymentOverlayState.isPaying.value &&
        !com.avoqado.pos.bloqueo.PantallaDelPos.guardandoAlta.value
    ) cerrar()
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
    /** A cuál vuelve «atrás». El grafo pasa la primera a la vista si quitaron la de inicio de la barra (hz:d3f49dab:D1). */
    regreso: () -> String? = { navController.graph.findStartDestination().route },
    /** Cómo se vuelve a la de inicio. El grafo pasa la que además la marca en la barra (hz:94a235df:D6). */
    volver: (String) -> Unit = navController::irAPestana,
    contenido: @Composable () -> Unit,
) = composable(ruta) {
    val inicio = navController.graph.findStartDestination().route
    // También en la de inicio si ya la quitaron de la barra: sin esto, «atrás» en la agenda mandaba la app al fondo (Codex código r2 #2).
    BackHandler(enabled = cobrando() || ruta != inicio || regreso()?.let { it != ruta } == true) {
        // Se vuelve a preguntar al tocar: entre abrir el cobro y repintar, lo de arriba todavía es lo viejo (Codex r1 #1).
        if (!cobrando()) regreso()?.takeIf { it != ruta }?.let(volver)
    }
    contenido()
}

/**
 * La pestaña de inicio que recibe Navigation. Si cambia, la librería vacía la pila y salta a la nueva: mientras la que había siga
 * [permitida] se queda, aunque pongan o quiten «Calendario» en la barra; mover a la cajera le borraba el importe que estaba tecleando
 * (hz:d3f49dab:D1). La nueva entra al abrir otra vez la app. Si le quitaron el permiso sí cambia, y con una venta en «Cobrar» espera a que
 * ya no haya (hz:d4b40380:D1). También al girar la tablet, que vuelve a armar la pantalla con la venta viva (auditoría r2 #1).
 */
@Composable
internal fun inicioSinBorrarLaVenta(inicio: MainTab, permitida: (MainTab) -> Boolean, hayVenta: () -> Boolean): MainTab {
    val vigente = rememberSaveable { mutableStateOf(inicio) }
    // Después de pintar, no antes: al volver a armarse, Navigation restaura su pila guardada y tiene que recibir el inicio de esa pila.
    SideEffect { if (vigente.value != inicio && !permitida(vigente.value) && !hayVenta()) vigente.value = inicio }
    return vigente.value
}
