package com.avoqado.pos.escritorio.teclado

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.InternalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.AtajosDeTeclado
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.presentation.TableOrderScreen
import com.avoqado.pos.tables.presentation.TableOrderViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * hz:f240839f:D8: en Mesas de WINDOWS, Esc cierra «Buscar» como su flecha «←» y se queda en la mesa. Con algo encima, Esc es de lo que se ve
 * arriba.
 */
@OptIn(ExperimentalTestApi::class)
class EscCierraBuscarEnMesasTest {
    private val banco = BancoDeEscritorio("Avoqado POS buscar en mesas")
    private lateinit var catalogo: CartViewModel
    private lateinit var cuenta: TableOrderViewModel
    private var salidas = 0

    @AfterTest fun soltar() {
        runCatching { Escritorio.inyector.getInstance(TableSession::class.java).clear() }
        banco.soltar()
    }

    /** El reloj de `TecladoEnLaCapaDeArribaTest`: con el de siempre, «Buscar» pedía el cursor antes de que existiera su campo. */
    @OptIn(InternalTestApi::class, InternalComposeUiApi::class)
    private fun enLaVentana(ancho: Int, prueba: SkikoComposeUiTest.() -> Unit) =
        SkikoComposeUiTest(ancho, 800, density = Density(1f), semanticsOwnerListener = null, coroutineDispatcher = StandardTestDispatcher()).runTest {
            mesa(ancho)
            prueba()
        }

    /** El reloj va a mano, como en `AvisoDeComandaEnElPlanoRealTest`: la mesa trae uno de 30 s y con `autoAdvance` la prueba no acaba nunca. */
    private fun ComposeUiTest.cuadros() { mainClock.advanceTimeBy(500); waitForIdle() }

    private fun ComposeUiTest.mesa(ancho: Int) {
        mainClock.autoAdvance = false
        banco.preparar()
        Escritorio.inyector.getInstance(SecureStorage::class.java)
            .saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "OWNER", "a", "r")
        Escritorio.inyector.getInstance(TableSession::class.java).start(
            TableSession.Active(tableId = "t1", tableNumber = "5", areaName = null, orderId = "o1", orderNumber = "ORD-1", version = 1,
                totalCents = 0, mode = TableSession.Mode.ORDERING), "venue-a")
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio, LocalLifecycleOwner provides RaizDeEscritorio, LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(ancho.dp, 800.dp) {
                    AvoqadoTheme(darkTheme = false) {
                        val vm: CartViewModel = hiltViewModel()
                        val mesa: TableOrderViewModel = hiltViewModel()
                        SideEffect { catalogo = vm; cuenta = mesa }
                        // Como la ventana de Main.kt: a los atajos les llega lo que la pantalla no usó.
                        val atajos = remember { AtajosDeLaVentana(AtajosDeTeclado::atender) }
                        Box(Modifier.fillMaxSize().onPreviewKeyEvent(atajos::antes).onKeyEvent(atajos::despues)) {
                            TableOrderScreen(isTablet = ancho > 600, onExit = { salidas++ }, onPagar = {}, onRevisarCobro = {}, viewModel = mesa,
                                catalogViewModel = vm)
                        }
                    }
                }
            }
        }
        cuadros()
    }

    private fun ComposeUiTest.cuantos(m: SemanticsMatcher) = onAllNodes(m).fetchSemanticsNodes().size
    private fun ComposeUiTest.tocar(m: SemanticsMatcher) {
        onAllNodes(hasClickAction() and m).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        cuadros()
    }

    private fun ComposeUiTest.buscarCaf() {
        tocar(hasText("Buscar") or hasContentDescription("Buscar"))
        onNode(hasSetTextAction() and isFocused()).performTextInput("caf")
        cuadros()
        assertEquals("caf", catalogo.searchQuery.value)
    }

    /** Esc de verdad, desde el campo donde se escribe. */
    private fun ComposeUiTest.escEscribiendo() {
        onNode(hasSetTextAction() and isFocused()).performKeyInput { pressKey(Key.Escape) }
        cuadros()
    }

    /** Esc con el teclado en lo que se ve arriba: la ventana se lo pasa a los atajos si nadie lo usó. */
    private fun ComposeUiTest.esc() {
        runOnIdle { AtajosDeTeclado.atender(Key.Escape) }
        cuadros()
    }

    private fun ComposeUiTest.sigueBuscando(porque: String) {
        assertEquals(1, cuantos(hasSetTextAction() and hasText("caf")), porque)
        assertEquals("caf", catalogo.searchQuery.value, porque)
    }

    private fun ComposeUiTest.cerroBuscarYSigueEnLaMesa() {
        assertEquals(0, cuantos(hasSetTextAction()), "«Buscar» sigue abierto")
        assertEquals("", catalogo.searchQuery.value, "la flecha «←» vacía el texto; Esc también")
        assertEquals(0, salidas, "Esc sacó de la mesa")
    }

    @Test fun `Esc cierra Buscar y se queda en la mesa`() = enLaVentana(1280) {
        buscarCaf()
        escEscribiendo()
        cerroBuscarYSigueEnLaMesa()
        esc() // sin nada que cerrar, no hace nada
        assertEquals(0, salidas)
    }

    @Test fun `Esc cierra Buscar en la ventana angosta`() = enLaVentana(500) {
        buscarCaf()
        escEscribiendo()
        cerroBuscarYSigueEnLaMesa()
    }

    private val clientes = hasTestTag("panel-encima")
    private fun ComposeUiTest.abrirClientes() {
        tocar(hasText("Cliente"))
        tocar(hasText("Asignar cliente"))
        assertEquals(1, cuantos(clientes))
    }

    /** hz:f240839f:D13: Esc hace lo de la X de «Clientes»; el «Buscar» que tapa se queda como estaba y no se sale de la mesa. */
    @Test fun `con Clientes encima, Esc cierra Clientes y no el Buscar que tapa`() = enLaVentana(1280) {
        buscarCaf()
        abrirClientes()
        esc()
        assertEquals(0, cuantos(clientes), "Clientes sigue abierto")
        sigueBuscando("tras Clientes")
        assertEquals(0, salidas)
    }

    @Test fun `Esc cierra Clientes con texto escrito y se queda en la mesa`() = enLaVentana(1280) {
        abrirClientes()
        val campo = hasSetTextAction() and hasAnyAncestor(clientes)
        onNode(campo).performTextInput("lup")
        onNode(campo).performKeyInput { pressKey(Key.Escape) }
        cuadros()
        assertEquals(0, cuantos(clientes), "Clientes sigue abierto")
        esc()
        assertEquals(0, salidas, "Esc sacó de la mesa")
    }

    @Test fun `con una ventana encima, Esc no cierra el Buscar que tapa`() = enLaVentana(1280) {
        buscarCaf()
        tocar(hasText("Acciones"))
        tocar(hasText("Calculadora"))
        esc()
        sigueBuscando("tras la calculadora")
    }

    @Test fun `con el cobro abierto, Esc es del cobro`() = enLaVentana(1280) {
        buscarCaf()
        runOnIdle {
            cuenta.tableSession.cambiar { it.copy(mode = TableSession.Mode.PAYING) } // como `preparePagar`, que siempre va antes
            cuenta.cobroDeLaMesa.abrir()
        }
        cuadros()
        assertEquals(0, cuantos(hasText("Cliente") and hasClickAction()), "el cobro tapa la mesa")
        esc()
        runOnIdle { cuenta.cobroDeLaMesa.abierto = false }
        cuadros()
        sigueBuscando("al cerrar el cobro")
    }

    /** «Cuenta abierta · Falta $20 de $100» sale sola encima de la mesa («Cobro con saldo recuperado») y no es barrera de atajos (hz:f61f7158:D1). */
    private fun ComposeUiTest.cobrandoOtra(encima: Boolean) { runOnIdle { PaymentOverlayState.setPaying(encima) }; cuadros() }

    @Test fun `con el cobro de otra cuenta encima, Esc no cierra el Buscar que tapa`() = enLaVentana(1280) {
        buscarCaf()
        try {
            cobrandoOtra(true)
            esc()
            sigueBuscando("con la cuenta encima")
            cobrandoOtra(false)
            esc()
            cerroBuscarYSigueEnLaMesa()
        } finally { PaymentOverlayState.setPaying(false) }
    }

    @Test fun `con el cobro de otra cuenta encima, la pistola no agrega a la mesa`() = enLaVentana(1280) {
        runOnIdle {
            @Suppress("UNCHECKED_CAST")
            (ProductsRepository::class.java.getDeclaredField("_products").apply { isAccessible = true }
                .get(catalogo.productsRepository) as MutableStateFlow<List<Product>>).value = listOf(Product(id = "agua", name = "Agua fresca", priceValue = 25.0, sku = "AGU-1"))
        }
        cuadros()
        fun pistola() { runOnIdle { emisorDelBus(Escritorio.inyector.getInstance(LectorHidBus::class.java))("AGU-1") }; cuadros() }
        fun sinMandar() = cuantos(hasText("Sin mandar", substring = true))
        try {
            cobrandoOtra(true)
            pistola()
            assertEquals(0, sinMandar(), "entró a la mesa tapada")
            cobrandoOtra(false)
            pistola()
            assertTrue(sinMandar() > 0, "al cerrarla, la pistola vuelve a servir")
        } finally { PaymentOverlayState.setPaying(false) }
    }
}
