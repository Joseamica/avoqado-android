package com.avoqado.pos.escritorio.teclado

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.MovimientoConTab
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.onlineorders.presentation.CobroDePedido
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersScreen
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Modifier as Extra
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.pos.data.model.UpsellCard
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.checkout.CheckoutScreen
import com.avoqado.pos.pos.presentation.upsell.UpsellContext
import com.avoqado.pos.pos.presentation.upsell.UpsellViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * hz:24d26862:D7 (founder, 25-dic: «D»): en la caja de WINDOWS el teclado es siempre de lo que se VE arriba. Pantallas de verdad, una encima
 * de otra como se pintan: Enter nunca toca lo tapado, Tab recorre la de arriba y, al cerrarla, la que queda.
 */
@OptIn(ExperimentalTestApi::class)
class TecladoEnLaCapaDeArribaTest {
    private val banco = BancoDeEscritorio("Avoqado POS capa de arriba")
    private lateinit var carrito: CartViewModel
    private lateinit var algoMas: UpsellViewModel
    @BeforeTest fun sinTab() = MovimientoConTab.alTocar()
    @AfterTest fun soltar() = banco.soltar()

    private val flauta = Product(
        id = "flauta", name = "Flauta", priceValue = 35.0, sku = "FLA-1",
        modifierGroups = listOf(ProductModifierGroupEntry(groupId = "g", group = ModifierGroupData(
            id = "g", name = "Salsa", allowMultiple = true, modifiers = listOf(Extra(id = "m", name = "Verde", price = 0.0))))),
    )
    private val queso = Product(id = "queso", name = "Queso", priceValue = 200.0, sku = "QUE-1", soldByWeight = true, unit = "KILOGRAM")

    // MARK: - Las capas, por algo que sólo ellas dicen

    /** El texto puede ser suyo: en la ventana angosta la caja del panel es también su `clickable`, que se queda con los textos de adentro. */
    private fun dice(texto: String) = hasText(texto, substring = true) or hasAnyDescendant(hasText(texto, substring = true))
    private fun panel(con: String) = hasTestTag("panel-encima") and dice(con)
    private val ficha = panel("Agregar al carrito")
    private val peso = panel("Queso")
    private val detalle = panel("Nota del producto") and dice("Agua")
    private val cobro = hasTestTag("cobro-abierto")

    // MARK: - La escena

    private fun ComposeUiTest.cobrar(ancho: Int = 1280) {
        banco.preparar()
        Escritorio.inyector.getInstance(SecureStorage::class.java)
            .saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "OWNER", "a", "r")
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio, LocalLifecycleOwner provides RaizDeEscritorio, LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(ancho.dp, 800.dp) {
                    AvoqadoTheme(darkTheme = false) {
                        val vm: CartViewModel = hiltViewModel()
                        val sugerencias: UpsellViewModel = hiltViewModel()
                        SideEffect { carrito = vm; algoMas = sugerencias }
                        CheckoutScreen(isTablet = ancho > 600, cartViewModel = vm)
                    }
                }
            }
        }
        runOnIdle {
            @Suppress("UNCHECKED_CAST")
            (ProductsRepository::class.java.getDeclaredField("_products").apply { isAccessible = true }
                .get(carrito.productsRepository) as MutableStateFlow<List<Product>>).value = listOf(flauta, queso)
            carrito.addCustomAmount(name = "Agua", amountCents = 2_500)
            carrito.addCustomAmount(name = "Pan", amountCents = 1_800)
        }
        waitForIdle()
    }

    private fun ComposeUiTest.pistola(codigo: String) {
        runOnIdle { emisorDelBus(Escritorio.inyector.getInstance(LectorHidBus::class.java))(codigo) }
        waitForIdle()
    }

    private fun ComposeUiTest.tocar(texto: String) {
        onAllNodes(hasClickAction() and hasText(texto, substring = true)).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
    }

    private fun ComposeUiTest.abrirDetalle() { onAllNodesWithText("Agua").onFirst().performClick(); waitForIdle() }

    /** El cobro lo abre OTRO con el panel puesto (el «No, gracias» del cliente en su pantalla): el botón, sin pasar por el panel. */
    private fun ComposeUiTest.abrirCobro() = tocar("Cobrar")

    // MARK: - Lo que se le pide a cada una

    /** La bandeja de pedidos consulta cada pocos segundos, para siempre: con el reloj solo, `waitForIdle()` no vuelve nunca. Ahí va a mano. */
    private fun ComposeUiTest.quieto() = if (mainClock.autoAdvance) waitForIdle() else mainClock.advanceTimeBy(100)

    private fun ComposeUiTest.nodos(m: SemanticsMatcher) = onAllNodes(m).fetchSemanticsNodes()
    private fun ComposeUiTest.tecla(k: Key) { onAllNodes(isRoot()).onFirst().performKeyInput { pressKey(k) }; quieto() }
    private fun ComposeUiTest.tab(atras: Boolean) {
        onAllNodes(isRoot()).onFirst().performKeyInput { if (atras) withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } else pressKey(Key.Tab) }
        quieto()
    }

    /** Lo que se vería marcado con el borde: lo elegido, si no está tapado ni es casi tan alto como la ventana (`anilloDeFoco`). */
    private fun ComposeUiTest.conBorde(): SemanticsNode? =
        nodos(isFocused()).lastOrNull()?.takeIf { !MovimientoConTab.loTapaElCobro() && it.boundsInRoot.height < 800 * 0.8f }

    private fun ComposeUiTest.tecladoSoloEn(capa: SemanticsMatcher, nombre: String) {
        fun foto() = Triple(carrito.cartState.value.items.map { it.id to it.quantity }, nodos(hasTestTag("panel-encima")).size, nodos(capa).size)
        val antes = foto()
        assertEquals(1, antes.third, "$nombre no está arriba")
        tecla(Key.Enter)
        assertEquals(antes, foto(), "$nombre: Enter recién abierto")
        val adentro = { nodos(hasAnyAncestor(capa)).map { it.id }.toSet() }
        val vistos = mutableSetOf<Int>()
        for (atras in listOf(false, true)) repeat(60) { vez ->
            tab(atras)
            val marcado = conBorde()
            if (marcado != null) {
                assertTrue(marcado.id in adentro(), "$nombre: Tab ${vez + 1} (atrás=$atras) marca algo que no se ve: ${marcado.config}")
                vistos += marcado.id
            } else {
                tecla(Key.Enter)
                assertEquals(antes, foto(), "$nombre: Tab ${vez + 1} (atrás=$atras) sin borde y Enter tocó algo")
            }
        }
        val botones = nodos(hasClickAction() and isEnabled() and hasAnyAncestor(capa)).filter { it.boundsInRoot.height in 1f..800 * 0.8f }
        val sinLlegar = botones.filter { it.id !in vistos }
        assertTrue(sinLlegar.isEmpty(), "$nombre: Tab no llega a ${sinLlegar.map { it.config }}")
    }

    private fun ComposeUiTest.cerrar(capa: SemanticsMatcher) {
        onAllNodes(hasClickAction() and hasAnyAncestor(capa) and androidx.compose.ui.test.hasContentDescription("Cerrar")).onFirst()
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
    }

    @Test fun `la ficha`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); pistola("FLA-1"); tecladoSoloEn(ficha, "ficha")
    }

    @Test fun `el peso`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); pistola("QUE-1"); tecladoSoloEn(peso, "peso")
    }

    @Test fun `el detalle`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); abrirDetalle(); tecladoSoloEn(detalle, "detalle")
    }

    @Test fun `el cobro que se abre sobre la ficha`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); pistola("FLA-1"); abrirCobro(); tecladoSoloEn(cobro, "cobro sobre la ficha")
    }

    @Test fun `el cobro que se abre sobre el detalle`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); abrirDetalle(); abrirCobro(); tecladoSoloEn(cobro, "cobro sobre el detalle")
    }

    @Test fun `la pistola abre la ficha debajo del detalle`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); abrirDetalle(); pistola("FLA-1")
        assertEquals(1, nodos(ficha).size, "la ficha sí se abrió, debajo")
        tecladoSoloEn(detalle, "detalle sobre la ficha")
        cerrar(detalle)
        tecladoSoloEn(ficha, "ficha al cerrar el detalle")
    }

    @Test fun `la pistola abre el peso debajo del detalle`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); abrirDetalle(); pistola("QUE-1")
        assertEquals(1, nodos(peso).size, "el peso sí se abrió, debajo")
        tecladoSoloEn(detalle, "detalle sobre el peso")
        cerrar(detalle)
        tecladoSoloEn(peso, "peso al cerrar el detalle")
    }

    @Test fun `la pistola abre la ficha debajo del peso`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); pistola("QUE-1"); pistola("FLA-1")
        assertEquals(1, nodos(ficha).size, "la ficha sí se abrió, debajo")
        tecladoSoloEn(peso, "peso sobre la ficha")
        // Y en su campo se escribe: al darle clic, el foco no se lo lleva la ficha tapada (teclear «1.5» se midió en WINDOWS).
        val campo = hasSetTextAction() and hasAnyAncestor(peso)
        onNode(campo).performClick(); waitForIdle()
        assertEquals(1, nodos(campo and isFocused()).size, "la ficha tapada le quitó el teclado al campo del peso")
    }

    @Test fun `clientes, tambien si el cobro se abre debajo`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); tocar("Agregar cliente"); tecladoSoloEn(hasTestTag("panel-encima"), "clientes")
        abrirCobro()
        assertEquals(1, nodos(cobro).size, "el cobro sí se abrió, debajo")
        tecladoSoloEn(hasTestTag("panel-encima"), "clientes sobre el cobro")
    }

    @Test fun `la tira de Algo mas no se pinta sobre un panel, y Tab no cae en lo que tapa`() = runDesktopComposeUiTest(1280, 800) {
        cobrar()
        runOnIdle {
            @Suppress("UNCHECKED_CAST")
            (UpsellViewModel::class.java.getDeclaredField("_moment").apply { isAccessible = true }.get(algoMas) as MutableStateFlow<UpsellViewModel.Moment?>)
                .value = UpsellViewModel.Moment("i", listOf(UpsellCard("r", "flauta", "Flauta", 3_500, null, null, null)), emptySet(), UpsellContext.COUNTER, 4_300)
        }
        waitForIdle()
        val tira = hasText("No, gracias")
        assertEquals(1, nodos(tira).size)
        // Con la tira sola, hacia atrás recién salida y luego en los dos sentidos: nunca marca algo de la venta.
        val vistos = mutableSetOf<String>()
        fun marcado() = conBorde()?.config?.getOrElse(SemanticsProperties.Text) { emptyList() }?.joinToString().orEmpty()
        for (atras in listOf(true, false, true)) repeat(20) { tab(atras); vistos += marcado() }
        assertTrue(vistos.any { "No, gracias" in it } && vistos.any { "¿Algo más?" in it } && vistos.any { "Flauta" in it }, "Tab no recorre la tira: $vistos")
        assertTrue(vistos.none { "Cobrar" in it || "Guardar" in it || "Agua" in it || "Pan" in it }, "Tab cayó en lo que tapa: $vistos")
        // Un clic en la venta se lleva el foco (se sigue escribiendo ahí); Tab regresa a la tira y no baja a lo que ella tapa.
        onAllNodes(hasClickAction() and hasText("Agregar cliente", substring = true)).onFirst().performSemanticsAction(SemanticsActions.RequestFocus); waitForIdle()
        assertTrue("Agregar cliente" in marcado(), "la venta sigue viva con la tira: ${marcado()}")
        tab(atras = false)
        assertTrue("¿Algo más?" in marcado(), "Tab desde la venta no siguió en la tira: ${marcado()}")
        tocar("¿Algo más?") // minimizada
        // Con un panel: espera, y regresa al cerrarlo.
        abrirDetalle()
        assertEquals(0, nodos(tira).size, "la tira tapa los botones del detalle")
        tecladoSoloEn(detalle, "detalle con la tira esperando")
        cerrar(detalle)
        assertEquals(1, nodos(tira).size)
        assertEquals(1, nodos(hasText("1 sugerencia", substring = true)).size, "la tira minimizada se abrió sola")
    }

    @Test fun `en la ventana angosta, el carrito y el detalle encima`() = runDesktopComposeUiTest(500, 800) {
        cobrar(ancho = 500); tocar("Ver carrito")
        val hoja = panel("Carrito")
        tecladoSoloEn(hoja, "carrito angosto")
        abrirDetalle()
        tecladoSoloEn(detalle, "detalle sobre el carrito angosto")
    }

    @Test fun `el cobro de un pedido en linea`() = runDesktopComposeUiTest(1280, 800) {
        banco.preparar()
        Escritorio.inyector.getInstance(SecureStorage::class.java)
            .saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "OWNER", "a", "r")
        mainClock.autoAdvance = false
        lateinit var bandeja: OnlineOrdersViewModel
        var cerrada = 0
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio, LocalLifecycleOwner provides RaizDeEscritorio, LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) {
                    AvoqadoTheme(darkTheme = false) {
                        val vm: OnlineOrdersViewModel = hiltViewModel()
                        SideEffect { bandeja = vm }
                        OnlineOrdersScreen(onDismiss = { cerrada++ }, viewModel = vm)
                    }
                }
            }
        }
        mainClock.advanceTimeBy(500)
        onNodeWithTag("cerrar-pedidos").performSemanticsAction(SemanticsActions.RequestFocus)
        runOnUiThread {
            @Suppress("UNCHECKED_CAST")
            (OnlineOrdersViewModel::class.java.getDeclaredField("_cobroAbierto").apply { isAccessible = true }.get(bandeja) as MutableStateFlow<CobroDePedido?>)
                .value = CobroDePedido(orderId = "o1", orderNumber = "W4K7", saldoCents = 8_400)
        }
        mainClock.advanceTimeBy(500)
        val capa = hasTestTag("cobro-pedido-o1")
        assertEquals(1, nodos(capa).size)
        tecla(Key.Enter)
        assertEquals(0, cerrada, "Enter cerró la bandeja tapada")
        val vistos = mutableSetOf<Int>()
        for (atras in listOf(false, true)) repeat(60) { vez ->
            tab(atras)
            val marcado = conBorde()
            if (marcado != null) {
                assertTrue(marcado.id in nodos(hasAnyAncestor(capa)).map { it.id }, "Tab ${vez + 1} marca lo tapado: ${marcado.config}")
                vistos += marcado.id
            } else { tecla(Key.Enter); assertEquals(0, cerrada, "Tab ${vez + 1} sin borde y Enter cerró la bandeja") }
        }
        assertEquals(1, nodos(capa).size)
        assertTrue(vistos.size > 1, "Tab no recorre el cobro")
    }
}
