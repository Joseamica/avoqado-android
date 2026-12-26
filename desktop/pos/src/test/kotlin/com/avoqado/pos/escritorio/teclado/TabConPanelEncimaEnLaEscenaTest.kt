package com.avoqado.pos.escritorio.teclado

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.panelEncima
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.checkout.CheckoutScreen
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * hz:24d26862:D7: un panel de la misma ventana (el detalle de un artículo, la ficha) tapaba los toques, no el teclado: Tab recorría los
 * botones de atrás y Enter quitaba un producto que no se veía. «Cobrar» de verdad, con clic y Tab de verdad.
 */
@OptIn(ExperimentalTestApi::class)
class TabConPanelEncimaEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS tab en panel")
    private lateinit var carrito: CartViewModel
    @AfterTest fun soltar() = banco.soltar()

    private val enElPanel = hasTestTag("panel-encima") or hasAnyAncestor(hasTestTag("panel-encima"))
    private fun SemanticsNodeInteractionsProvider.elegidos() = onAllNodes(isFocused()).fetchSemanticsNodes().map { it.id }.toSet()
    private fun ComposeUiTest.elegidosEnElPanel() = onAllNodes(isFocused() and enElPanel).fetchSemanticsNodes().map { it.id }.toSet()
    private fun ComposeUiTest.tecla(k: Key) { onAllNodes(isRoot()).onFirst().performKeyInput { pressKey(k) }; waitForIdle() }

    @Test fun `con el detalle del carrito abierto Tab se queda en el y Enter no toca la venta`() = runDesktopComposeUiTest(width = 1280, height = 800) {
        banco.preparar()
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio, LocalLifecycleOwner provides RaizDeEscritorio, LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) {
                    AvoqadoTheme(darkTheme = false) {
                        val vm: CartViewModel = hiltViewModel()
                        SideEffect { carrito = vm }
                        CheckoutScreen(isTablet = true, cartViewModel = vm)
                    }
                }
            }
        }
        runOnIdle {
            carrito.addCustomAmount(name = "Agua de jamaica", amountCents = 2_500)
            carrito.addCustomAmount(name = "Pan dulce", amountCents = 1_800)
        }
        waitForIdle()
        onNodeWithText("Agua de jamaica", substring = true).performClick()
        waitForIdle()
        onNodeWithText("Nota del producto").assertExists()
        // La pistola termina en Enter: recién abierto, todavía no hay nada elegido que oprimir.
        tecla(Key.Enter)
        onNodeWithText("Nota del producto").assertExists()

        val vistos = mutableSetOf<Int>()
        repeat(40) { vez ->
            tecla(Key.Tab)
            assertEquals(elegidosEnElPanel(), elegidos(), "Tab ${vez + 1} se fue a lo de atrás")
            vistos += elegidos()
        }
        assertTrue(vistos.size > 3, "Tab sí recorre el detalle: $vistos")
        assertEquals(2, carrito.cartState.value.items.size)
    }

    @Test fun `el panel de encima manda, y al cerrarlo el foco vuelve al que queda`() = runComposeUiTest {
        var segundo by mutableStateOf(false)
        val toques = mutableListOf<String>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                Box(Modifier.fillMaxSize()) {
                    Text("atrás", Modifier.clickable { toques += "atrás" })
                    Box(Modifier.fillMaxSize().panelEncima()) { Text("uno", Modifier.clickable { toques += "uno" }) }
                    if (segundo) Box(Modifier.fillMaxSize().panelEncima()) { Text("dos", Modifier.clickable { toques += "dos" }) }
                }
            }
        }
        waitForIdle()
        repeat(4) { tecla(Key.Tab); tecla(Key.Enter) }
        assertEquals(setOf("uno"), toques.toSet())
        toques.clear(); segundo = true; waitForIdle()
        repeat(4) { tecla(Key.Tab); tecla(Key.Enter) }
        assertEquals(setOf("dos"), toques.toSet())
        toques.clear(); segundo = false; waitForIdle()
        repeat(4) { tecla(Key.Tab); tecla(Key.Enter) }
        assertEquals(setOf("uno"), toques.toSet())
    }

    /**
     * El cobro que se abre debajo de «Clientes» (el cliente tocó «No, gracias») pide el teclado al pintarse. Si lo pide otra vez justo cuando
     * el panel lo acaba de recuperar, el panel se quedaba sin él: Tab y Enter caían en la «✕» del cobro tapado (CI del PR #808).
     */
    @Test fun `si lo de atras pide el teclado dos veces seguidas, el panel lo recupera`() = runComposeUiTest {
        var cobro by mutableStateOf(false)
        val toques = mutableListOf<String>()
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().panelEncima()) { Text("clientes", Modifier.clickable { toques += "clientes" }) }
                    if (cobro) {
                        val foco = remember { FocusRequester() }
                        var vez by remember { mutableIntStateOf(1) }
                        Box(Modifier.focusRequester(foco).focusable()) { Text("cerrar", Modifier.clickable { toques += "cerrar" }) }
                        LaunchedEffect(vez) { foco.requestFocus(); if (vez < 2) vez++ }
                    }
                }
            }
        }
        waitForIdle()
        cobro = true
        waitForIdle()
        repeat(4) { tecla(Key.Tab); tecla(Key.Enter) }
        assertEquals(setOf("clientes"), toques.toSet())
    }

    /** El fondo oscuro de un panel lateral: el que no lleve [panelEncima] deja a Tab en lo tapado; el que se elija con Tab lo cierra con Enter. */
    @Test fun `todo fondo oscuro de un panel encierra a Tab y no se elige`() {
        val fondos = fuentes().flatMap { f ->
            Regex("""([^\n]*)\n[^\n]*\.background\(Color\.Black\.copy\(alpha = 0\.3f\)\)\n(\s*\.sinElegirseConTab\(\)\n)?\s*\.clickable""")
                .findAll(f.readText()).map { f.name to (".panelEncima(" in it.groupValues[1] && it.groupValues[2].isNotEmpty()) }
        }.toList()
        assertTrue(fondos.size >= 4, "se movió lo que busca esta prueba: $fondos")
        assertEquals(emptyList(), fondos.filterNot { it.second })
    }

    /**
     * Un fondo que sólo detiene los toques (`onClick = {}`) es del tamaño del panel: sale sin borde y Enter lo oprime. «Más» apaga sus capas de
     * otra manera (`TabEnPantallasDeMasTest`).
     */
    @Test fun `ningun fondo que solo detiene toques se elige con Tab`() {
        val fondos = fuentes().filter { it.name != "MoreMenuScreen.kt" }.flatMap { f ->
            Regex("""([^\n]*)\n\s*\.clickable\((?=(?:[^{}]|\{ MutableInteractionSource\(\) \})*indication = null)(?:[^{}]|\{ MutableInteractionSource\(\) \})*onClick = \{\},?\s*\)""")
                .findAll(f.readText()).map { f.name to (".sinElegirseConTab()" in it.groupValues[1]) }
        }.toList()
        assertTrue(fondos.size >= 14, "se movió lo que busca esta prueba: $fondos")
        assertEquals(emptyList(), fondos.filterNot { it.second })
    }

    private fun fuentes() = File("../../app/src/main/java/com/avoqado/pos").walk().filter { it.extension == "kt" }
}
