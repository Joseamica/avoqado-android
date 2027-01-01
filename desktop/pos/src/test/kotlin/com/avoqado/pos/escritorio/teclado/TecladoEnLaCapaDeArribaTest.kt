package com.avoqado.pos.escritorio.teclado

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.InternalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.AtajoDeTeclado
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.designsystem.components.AtajosDeTeclado
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.MovimientoConTab
import com.avoqado.pos.designsystem.components.sinTeclasDetrasDelCobro
import com.avoqado.pos.designsystem.components.tabEntraAqui
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.loyalty.data.CotizacionDelCombo
import com.avoqado.pos.onlineorders.presentation.CobroDePedido
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersScreen
import com.avoqado.pos.onlineorders.presentation.OnlineOrdersViewModel
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Modifier as Extra
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.pos.data.model.UpsellCard
import com.avoqado.pos.pos.presentation.cart.AccionesDelCombo
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.cart.ConfirmacionSinPartes
import com.avoqado.pos.pos.presentation.cart.PremioDeCartillaRow
import com.avoqado.pos.pos.presentation.checkout.CheckoutScreen
import com.avoqado.pos.pos.presentation.upsell.UpsellContext
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.pos.presentation.upsell.UpsellViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        quieto()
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

    /** hz:2d85d6fc:D6: sin ratón, Tab recorría los botones de la venta tapada (sin borde): 8 toques y nada marcado. */
    @Test fun `tras elegir la propina con Enter, Tab entra al cobro y llega a Dividir importe`() = comoEnLaVentana {
        fun rotulo() = conBorde()?.config?.getOrElse(SemanticsProperties.Text) { emptyList() }?.joinToString { it.text }.orEmpty()
        cobrar()
        onNodeWithText("Agua").performSemanticsAction(SemanticsActions.RequestFocus)
        runOnIdle { assertTrue(AtajosDeTeclado.atender(Key.F12), "F12 cobra") }
        waitForIdle()
        val sinPropina = hasClickAction() and hasText("Sin propina")
        onNode(sinPropina).performSemanticsAction(SemanticsActions.RequestFocus)
        onNode(sinPropina).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(0, nodos(sinPropina).size, "la propina sigue abierta")
        val vistos = List(4) { tab(atras = false); rotulo() }
        assertTrue(vistos.any { "Dividir importe" in it }, "Tab marcó $vistos")
    }

    /** Una cuenta abierta encima del cobro («saldo recuperado»): al cerrarla, Tab vuelve a entrar al cobro que queda. */
    @Test fun `al cerrar el cobro de encima, Tab entra al que queda`() = runDesktopComposeUiTest(400, 300) {
        val encima = mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                Column {
                    Box(Modifier.sinTeclasDetrasDelCobro { true }) { Box(Modifier.testTag("venta").size(40.dp).focusable()) }
                    Box(Modifier.tabEntraAqui()) { Box(Modifier.testTag("abajo").size(40.dp).focusable()) }
                    if (encima.value) Box(Modifier.tabEntraAqui()) { Box(Modifier.testTag("encima").size(40.dp).focusable()) }
                }
            }
        }
        fun tabDesdeLaVenta(llegaA: String) {
            onNodeWithTag("venta").performSemanticsAction(SemanticsActions.RequestFocus)
            onNodeWithTag("venta").performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
            assertEquals(1, nodos(hasTestTag(llegaA) and isFocused()).size, "Tab no llegó a «$llegaA»")
        }
        tabDesdeLaVenta("encima")
        encima.value = false; waitForIdle()
        tabDesdeLaVenta("abajo")
    }

    /** hz:15ec4b14:D13: la ventana del cobro de una cuenta no es barrera de atajos; los números caían en la venta de atrás. */
    @Test fun `con el cobro de otra cuenta encima los numeros no escriben en Teclado`() = runDesktopComposeUiTest(1280, 800) {
        cobrar()
        fun ocho() = runOnIdle { AtajosDeTeclado.atender(Key.Eight) }.also { waitForIdle() }
        try {
            PaymentOverlayState.setPaying(true); waitForIdle()
            assertFalse(ocho(), "cayó en la venta de atrás")
            PaymentOverlayState.setPaying(false); waitForIdle()
            assertTrue(ocho(), "al cerrarlo, escribe")
            assertEquals(1, nodos(hasText("$0.08")).size)
        } finally { PaymentOverlayState.setPaying(false) }
    }

    /** hz:e2e4d9ec:D1: …y F12 abría por debajo el cobro de la venta de atrás, F3 su «Buscar», y Esc se lo cerraba. */
    @Test fun `con el cobro de otra cuenta encima F12, F3 y Esc no llegan a la venta de atras`() = comoEnLaVentana {
        cobrar()
        fun llega(k: Key) = runOnIdle { AtajosDeTeclado.atender(k) }.also { waitForIdle() }
        fun conOtraCuenta(prueba: () -> Unit) {
            PaymentOverlayState.setPaying(true); waitForIdle()
            prueba()
            PaymentOverlayState.setPaying(false); waitForIdle()
        }
        try {
            conOtraCuenta {
                assertEquals(emptyList(), listOf(Key.F12, Key.F3).filter { llega(it) }, "llegaron a la venta de atrás")
            }
            assertEquals(0, nodos(cobro).size)
            assertTrue(llega(Key.F3), "al cerrarla, F3 abre «Buscar»")
            onNode(hasSetTextAction() and isFocused()).performTextInput("caf"); waitForIdle()
            conOtraCuenta {
                assertEquals(emptyList(), listOf(Key.F3, Key.Escape).filter { llega(it) }, "llegaron al «Buscar» de atrás")
            }
            assertEquals(1, nodos(campoDeBuscar).size, "«Buscar» sigue abierto")
            assertTrue(llega(Key.Escape), "al cerrarla, Esc cierra «Buscar»")
            assertTrue(llega(Key.F12), "al cerrarla, F12 cobra")
            assertEquals(1, nodos(cobro).size)
        } finally { PaymentOverlayState.setPaying(false) }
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

    /** hz:f61f7158:D1: con «Falta $20 de $100» encima, lo leído entraba a la venta tapada, o abría su ficha detrás, sin que nadie lo viera. */
    @Test fun `con el cobro de otra cuenta encima la pistola no toca la venta de atras`() = runDesktopComposeUiTest(1280, 800) {
        cobrar()
        val agua = Product(id = "agua", name = "Agua fresca", priceValue = 25.0, sku = "AGU-1")
        runOnIdle {
            @Suppress("UNCHECKED_CAST")
            (ProductsRepository::class.java.getDeclaredField("_products").apply { isAccessible = true }
                .get(carrito.productsRepository) as MutableStateFlow<List<Product>>).value = listOf(flauta, queso, agua)
        }
        waitForIdle()
        fun renglones() = carrito.cartState.value.items.map { it.name to it.quantity }
        val antes = renglones()
        try {
            PaymentOverlayState.setPaying(true); waitForIdle()
            listOf("AGU-1", "FLA-1", "QUE-1", "NO-EXISTE").forEach { codigo ->
                pistola(codigo)
                assertEquals(antes, renglones(), "$codigo entró a la venta tapada")
                assertEquals(0, nodos(hasTestTag("panel-encima")).size, "$codigo abrió algo detrás")
                assertEquals(0, nodos(hasText("Producto no encontrado", substring = true)).size, "$codigo avisó detrás")
            }
            PaymentOverlayState.setPaying(false); waitForIdle()
            pistola("AGU-1")
            assertEquals(antes + ("Agua fresca" to 1), renglones(), "al cerrarlo, la pistola vuelve a servir")
        } finally { PaymentOverlayState.setPaying(false) }
    }

    @Test fun `clientes, tambien si el cobro se abre debajo`() = runDesktopComposeUiTest(1280, 800) {
        cobrar(); tocar("Agregar cliente"); tecladoSoloEn(hasTestTag("panel-encima"), "clientes")
        // El «No, gracias» lo toca el cliente en SU pantalla: la propina también es suya y la caja sólo espera, adentro del cobro. Sin esa
        // pantalla la propina sale en una hoja, que es otra ventana encima de «Clientes», y el teclado es de ella.
        runOnIdle {
            Escritorio.inyector.getInstance(CustomerDisplayState::class.java)
                .apply { setPresenting(true); setCustomerCaptureEnabled(true); setTouchCapable(true) }
        }
        abrirCobro()
        assertEquals(1, nodos(cobro).size, "el cobro sí se abrió, debajo")
        tecladoSoloEn(hasTestTag("panel-encima"), "clientes sobre el cobro")
    }

    /** hz:f240839f:D13: Esc hace lo de la X de «Clientes». Con «Crear cliente» encima no hace nada: se perdería lo tecleado. */
    @Test fun `Esc cierra Clientes y no el Buscar que tapa, y con Crear cliente encima no hace nada`() = comoEnLaVentana {
        fun esc() { runOnIdle { AtajosDeTeclado.atender(Key.Escape) }; waitForIdle() }
        val clientes = hasTestTag("panel-encima")
        val alta = hasText("Crear cliente")
        cobrar()
        assertTrue(f3(), "F3 abre «Buscar»")
        val buscar = nodos(hasSetTextAction()).size
        assertEquals(1, buscar, "F3 abrió «Buscar»")
        tocar("Agregar cliente")
        esc()
        assertEquals(0, nodos(clientes).size, "Clientes sigue abierto")
        assertEquals(buscar, nodos(hasSetTextAction()).size, "Esc cerró el «Buscar» que tapaba")
        tocar("Agregar cliente")
        tocar("Crear")
        assertTrue(nodos(alta).isNotEmpty(), "el alta no abrió")
        esc()
        assertEquals(1, nodos(clientes).size, "Esc cerró Clientes con el alta encima")
        assertTrue(nodos(alta).isNotEmpty(), "Esc cerró el alta")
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

    /** hz:2eb4740a:D14, en un celular: decía «Ver carrito $50.00» y, al abrirlo, «Cobrar $40.00». */
    @Test fun `en la ventana angosta Ver carrito dice el mismo importe que Cobrar`() = runDesktopComposeUiTest(500, 800) {
        cobrar(ancho = 500)
        val cafe = CartItem(id = "cafe", type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 5_000)
        val regla = AutomaticoDelRenglon("regla", "Promo de la tarde", porcentaje = 15.0, firma = "firma", agregadoEn = "2026-12-29T00:30:00Z")
        val casos = listOf(cafe.copy(automatico = regla.copy(porcentaje = 0.0, montoCents = 1_000)) to "$40.00", cafe.copy(automatico = regla) to "$42.50", cafe to "$50.00")
        @Suppress("UNCHECKED_CAST")
        val venta = CartViewModel::class.java.getDeclaredField("_cartState").apply { isAccessible = true }.get(carrito) as MutableStateFlow<CartState>
        fun enCadaCaso(revisar: (importe: String) -> Unit) = casos.forEach { (renglon, importe) ->
            runOnIdle { venta.value = CartState(items = listOf(renglon)) }
            waitForIdle()
            revisar(importe)
        }
        val barra = hasClickAction() and hasText("Ver carrito")
        enCadaCaso { assertEquals(listOf("1", "Ver carrito", it), nodos(barra).single().config[SemanticsProperties.Text].map { t -> t.text }) }
        tocar("Ver carrito")
        enCadaCaso { assertEquals(1, nodos(hasClickAction() and hasText("Cobrar $it")).size, "«Cobrar $it»") }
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

    // MARK: - F3 con «Buscar» ya abierto (hz:f240839f:D5)

    private val campoDeBuscar = hasSetTextAction() and hasText("caf")

    /**
     * Como `runDesktopComposeUiTest`, pero los efectos de un cuadro corren cuando ya se acomodó, como en la ventana: con el reloj de siempre,
     * «Buscar» pedía el cursor antes de que existiera su campo y la prueba tronaba.
     */
    @OptIn(InternalTestApi::class, InternalComposeUiApi::class)
    private fun comoEnLaVentana(ancho: Int = 1280, prueba: SkikoComposeUiTest.() -> Unit) =
        SkikoComposeUiTest(ancho, 800, density = Density(1f), semanticsOwnerListener = null, coroutineDispatcher = StandardTestDispatcher()).runTest(prueba)

    private fun ComposeUiTest.f3(): Boolean = runOnIdle { AtajosDeTeclado.atender(Key.F3) }.also { quieto() }

    /** Un clic de verdad, no la acción del botón: es lo que se lleva el teclado. */
    private fun ComposeUiTest.clic(texto: String) {
        onAllNodes(hasClickAction() and hasText(texto, substring = true)).onFirst().performClick()
        quieto()
    }

    /** La hoja vuelve a mirar la hora cada 15 s (hz:2eb4740a:D2): el reloj va a mano mientras está abierta. [prueba] la cierra. */
    private fun ComposeUiTest.enLaHojaDeDescuento(prueba: () -> Unit) {
        fun unSegundo() = repeat(60) { mainClock.advanceTimeByFrame() } // cuadro por cuadro: lo que cambia al acabar la animación se repinta en el siguiente
        mainClock.autoAdvance = false
        clic("Agregar descuento"); unSegundo()
        assertEquals(1, nodos(isDialog()).size, "la hoja de descuento no se abrió")
        prueba(); unSegundo()
        assertEquals(0, nodos(isDialog()).size, "la hoja de descuento sigue abierta")
        mainClock.autoAdvance = true
        waitForIdle()
    }

    private fun ComposeUiTest.buscarCaf() {
        cobrar()
        assertTrue(f3(), "F3 abre «Buscar»")
        onNode(hasSetTextAction() and isFocused()).performTextInput("caf"); waitForIdle()
        onNode(campoDeBuscar).performTextInputSelection(TextRange(3)); waitForIdle() // con este reloj lo escrito deja el cursor al principio
    }

    private fun ComposeUiTest.f3NoHaceNada(capa: String) {
        val antes = nodos(isFocused()).map { it.id }
        assertFalse(f3(), "$capa: F3 llegó a la venta de atrás")
        assertEquals(antes, nodos(isFocused()).map { it.id }, "$capa: F3 movió el teclado")
        assertEquals("caf", carrito.searchQuery.value, capa)
    }

    /** Lo escrito sigue y la siguiente letra entra donde iba, sin dar clic. */
    private fun ComposeUiTest.f3YSeSigueEscribiendo(despuesDe: String) {
        assertEquals(0, nodos(campoDeBuscar and isFocused()).size, "$despuesDe: el clic ya no se lleva el cursor, esta prueba no prueba nada")
        f3()
        assertEquals(1, nodos(campoDeBuscar and isFocused()).size, "$despuesDe: F3 no regresó el cursor a «Buscar»")
        onNode(campoDeBuscar).performTextInput("e"); waitForIdle()
        assertEquals("cafe", carrito.searchQuery.value, despuesDe)
    }

    @Test fun `F3 regresa a Buscar con lo escrito al cerrar la hoja de descuento`() = comoEnLaVentana {
        buscarCaf()
        enLaHojaDeDescuento {
            f3NoHaceNada("hoja de descuento")
            onAllNodes(hasContentDescription("Cerrar") and hasClickAction()).onFirst().performClick()
        }
        f3YSeSigueEscribiendo("tras la hoja")
    }

    @Test fun `F3 regresa a Buscar al cerrar un panel, y con el panel encima no hace nada`() = comoEnLaVentana {
        buscarCaf()
        abrirDetalle()
        f3NoHaceNada("detalle")
        tecladoSoloEn(detalle, "detalle sobre «Buscar»")
        cerrar(detalle)
        f3YSeSigueEscribiendo("tras el detalle")
    }

    @Test fun `con el cobro encima de Buscar, F3 no le quita el teclado`() = comoEnLaVentana {
        buscarCaf()
        clic("Cobrar")
        f3NoHaceNada("cobro")
        tecladoSoloEn(cobro, "cobro sobre «Buscar»")
    }

    // MARK: - F3 en la ventana angosta, con el carrito a toda la pantalla (hz:f240839f:D8)

    @Test fun `en la ventana angosta F3 cierra el carrito y abre Buscar listo para escribir`() = comoEnLaVentana(ancho = 500) {
        cobrar(ancho = 500)
        clic("Ver carrito")
        assertEquals(1, nodos(panel("Carrito")).size)
        assertTrue(f3())
        assertEquals(0, nodos(hasTestTag("panel-encima")).size, "el carrito sigue tapando «Buscar»")
        onNode(hasSetTextAction() and isFocused()).performTextInput("fla"); waitForIdle()
        assertEquals("fla", carrito.searchQuery.value)
    }

    @Test fun `en la ventana angosta, con algo encima del carrito F3 no hace nada`() = comoEnLaVentana(ancho = 500) {
        cobrar(ancho = 500)
        fun nada(encima: String) {
            assertFalse(f3(), "$encima: F3 llegó a la venta de atrás")
            assertEquals(0, nodos(hasText("Buscar productos...")).size, "$encima: se abrió «Buscar»")
        }
        clic("Ver carrito")
        abrirDetalle()
        nada("detalle")
        cerrar(detalle)
        enLaHojaDeDescuento {
            nada("hoja de descuento")
            cerrar(isDialog())
        }
        clic("Ver carrito") // «Agregar descuento» lo cierra antes de abrir su hoja
        clic("Cobrar")
        assertEquals(1, nodos(cobro).size)
        nada("cobro")
    }

    /** Esta pregunta vive dentro del carrito: F3 cerraba el carrito y se la llevaba (auditoría r1 #2). */
    @Test fun `con la pregunta de usar el premio sin una parte, F3 no llega a la venta`() = runDesktopComposeUiTest(500, 800) {
        var llego = 0
        val sinLimonada = ConfirmacionSinPartes(CotizacionDelCombo(huella = "h", venta = "v", rewardId = "r", generacion = 1),
            pregunta = "¿El cliente quiere usar su premio sin Limonada?", detalle = "Se regala Gel y el premio se gasta.", boton = "Usar sin Limonada")
        setContent {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                AvoqadoTheme(darkTheme = false) {
                    AtajoDeTeclado(Key.F3) { llego++ }
                    PremioDeCartillaRow(etiqueta = "Premio", monto = "", onQuitar = null, faltante = "Falta Limonada",
                        acciones = AccionesDelCombo(emptyList(), {}, prepararUsarSin = { sinLimonada }, usarSin = {}), usarSinEtiqueta = sinLimonada.boton)
                }
            }
        }
        f3()
        assertEquals(1, llego)
        clic(sinLimonada.boton)
        assertEquals(1, nodos(hasText(sinLimonada.pregunta)).size)
        f3()
        assertEquals(1, llego, "F3 llegó a la venta con la pregunta abierta")
        clic("Cancelar")
        f3()
        assertEquals(2, llego, "cerrada la pregunta, F3 vuelve a servir")
    }
}
