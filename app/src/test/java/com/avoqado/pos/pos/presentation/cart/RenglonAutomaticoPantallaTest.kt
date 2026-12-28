package com.avoqado.pos.pos.presentation.cart

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.presentation.SplitPaymentSheet
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.domain.PonAutomaticos
import com.avoqado.pos.pos.presentation.checkout.CartItemDetailPanel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** hz:3d4be3d8:D3: lo que lee la cajera del descuento que puso la caja, en un teléfono de 360 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class RenglonAutomaticoPantallaTest {
    @get:Rule val compose = createComposeRule()

    private val horaFeliz = AutomaticoDelRenglon("regla", "Hora feliz", 20.0, "firma", "2026-12-29T00:30:00Z")
    private val corte = CartItem(id = "corte", type = CartItemType.ProductItem("p"), name = "Corte", unitPrice = 5_000, automatico = horaFeliz)

    /** Lo que se cobra a precio completo o con algo puesto a mano: ahí el automático no se nombra. */
    private val sinRebajaAutomatica = listOf(
        corte.copy(automatico = null),
        corte.copy(unitPrice = 1),
        corte.copy(isCortesia = true),
        corte.copy(priceAdjustment = 4_500),
        corte.copy(itemDiscountId = "d", itemDiscountType = "PERCENTAGE", itemDiscountValue = 50.0, itemDiscountName = "Cliente frecuente"),
    )

    private fun leer(texto: String) = compose.onNodeWithText(texto, useUnmergedTree = true)
    private fun noSeLee(texto: String) = compose.onAllNodesWithText(texto, substring = true, useUnmergedTree = true).assertCountEquals(0)

    private fun SemanticsNodeInteraction.medida(): TextLayoutResult =
        mutableListOf<TextLayoutResult>().also { performSemanticsAction(SemanticsActions.GetTextLayoutResult) { f -> f(it) } }.single()

    /** Entero en la pantalla: ni cortado ni empujado fuera. `hasVisualOverflow` no sirve (ver `BotonesDeLaCitaPantallaTest`). */
    private fun completo(texto: String): TextLayoutResult {
        val pantalla = compose.onRoot().getUnclippedBoundsInRoot()
        val c = leer(texto).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("«$texto» se sale: $c", c.left >= pantalla.left && c.right <= pantalla.right && c.top >= pantalla.top && c.bottom <= pantalla.bottom)
        return leer(texto).medida().also {
            assertTrue("«$texto» sale cortado: ${it.size}", !it.multiParagraph.didExceedMaxLines && it.size.height >= it.multiParagraph.height - 1)
        }
    }

    /** Además, sin partir una palabra o un importe entre dos renglones. */
    private fun cabe(texto: String) =
        completo(texto).run { assertTrue("«$texto» sale partido: $size", size.width >= multiParagraph.minIntrinsicWidth.toInt()) }

    /** El contraste del texto contra el fondo, como lo mide WCAG. */
    private fun contraste(texto: String, fondo: Color): Float {
        val (claro, oscuro) = listOf(leer(texto).medida().layoutInput.style.color, fondo).map { it.luminance() + 0.05f }.sortedDescending()
        return claro / oscuro
    }

    // MARK: - El renglón del carrito

    private var venta by mutableStateOf(CartState())

    private fun carrito(oscuro: Boolean = false, fondo: (Color) -> Unit = {}) = compose.setContent {
        AvoqadoTheme(darkTheme = oscuro) {
            fondo(MaterialTheme.colorScheme.surface)
            CartPanelView(
                cartState = venta, onCharge = {}, onClearCart = {}, deshacerVales = null, onDeshacerVales = {}, onDiscountTap = {}, onCustomerRemove = {},
                sucursal = null, onSplitPayment = {}, onRemoveStampReward = {}, avisoDescuentoDelCliente = null, onQuitarDescuentoDelCliente = {},
                onAccionDescuentoDelCliente = {}, anticiposDelCliente = {}, premioPorVer = null, conTipoSinProductos = false,
            )
        }
    }

    @Test fun `el renglon dice que descuento entro y cuanto baja`() {
        venta = CartState(items = listOf(corte))
        carrito()
        cabe("Hora feliz (20 %)")
        cabe("−$10.00")
        leer("$50.00").assertExists() // el precio del renglón sigue bruto, como hoy
    }

    @Test fun `sin rebaja automatica el renglon se ve como hoy`() {
        carrito()
        (sinRebajaAutomatica + corte.copy(automaticoQuitado = true)).forEach {
            venta = CartState(items = listOf(it))
            noSeLee("Hora feliz")
            noSeLee("−")
        }
    }

    @Test fun `con un nombre largo y la letra al maximo el importe sigue a la vista`() {
        RuntimeEnvironment.setFontScale(2f)
        val largo = horaFeliz.copy(nombre = "Descuento de la tarde para clientes de siempre en servicios de temporada y productos seleccionados")
        venta = CartState(items = listOf(corte.copy(unitPrice = 1_285_000, automatico = largo)))
        carrito()
        completo("−$2,570.00")
        leer(largo.etiqueta).assertIsDisplayed()

        venta = CartState(items = listOf(corte.copy(automatico = largo)))
        cabe("−$10.00")
    }

    // MARK: - El detalle, con el carrito de verdad

    /** Lo que la caja pondría en este momento. */
    private var ahora: AutomaticoDelRenglon? = horaFeliz
    private val producto = Product(id = "p", name = "Corte", priceValue = 50.0)

    private fun caja(piezas: Int = 1): CartViewModel {
        val productos = mockk<ProductsRepository>(relaxed = true)
        every { productos.products } returns MutableStateFlow(emptyList())
        every { productos.categories } returns MutableStateFlow(emptyList())
        every { productos.isLoading } returns MutableStateFlow(false)
        every { productos.automaticos } returns MutableStateFlow(null)
        val memoria = mockk<SecureStorage>(relaxed = true)
        every { memoria.venueId } returns "venue-1"
        every { memoria.venueTimezone } returns "America/Mexico_City"
        val vales = mockk<com.avoqado.pos.areatickets.data.AreaTicketRepository>(relaxed = true)
        every { vales.session.checkout } returns MutableStateFlow(null)
        every { vales.session.ventaDuena } returns null
        every { vales.session.current() } returns null
        val reglas = mockk<PonAutomaticos>()
        every { reglas.para(any<Product>()) } answers { ahora }
        every { reglas.para(any<CartItem>()) } answers { ahora }
        return CartViewModel(
            productsRepository = productos,
            discountsRepository = mockk<DiscountsRepository>(relaxed = true).also { every { it.discounts } returns MutableStateFlow(emptyList()) },
            savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true).also { every { it.savedCarts } returns MutableStateFlow(emptyList()) },
            authRepository = mockk<AuthRepository>(relaxed = true).also { every { it.venueSwitched } returns MutableSharedFlow(extraBufferCapacity = 1) },
            secureStorage = memoria,
            activeCartState = mockk(relaxed = true),
            orderRepository = mockk(relaxed = true),
            staffRepository = mockk<StaffRepository>(relaxed = true).also { coEvery { it.getActiveStaff() } returns Result.success(emptyList()) },
            classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
            validateReferralUseCase = mockk(relaxed = true),
            captureReferralUseCase = mockk(relaxed = true),
            planManager = PlanManager(memoria),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = vales,
            walletScanRepository = mockk(relaxed = true),
            ponAutomaticos = reglas,
        ).apply { addProductWithModifiers(producto, quantity = piezas, modifiers = emptyList()) }
    }

    private val CartViewModel.piezas get() = cartState.value.items.map { it.quantity }

    private var abierto by mutableStateOf(true)

    /** Conectado como en `CheckoutScreen`, que no se puede montar aquí. */
    private fun detalle(vm: CartViewModel, seOfrece: Boolean = true) = compose.setContent {
        AvoqadoTheme {
            if (!abierto) return@AvoqadoTheme
            var item by remember { mutableStateOf(vm.cartState.value.items.first()) }
            var aparte by remember(item.id) { mutableStateOf<PiezasAparte?>(null) }
            fun releer() { item = vm.cartState.value.items.first { it.id == item.id } }
            CartItemDetailPanel(
                item = item, isTablet = false, tipoDeLaVenta = null,
                onUpdateQuantity = { aparte = aparte.sumando(vm.updateQuantity(item.id, it)); releer() },
                onUpdateNote = {}, onToggleCortesia = { si, motivo -> vm.updateItemCortesia(item.id, si, motivo); aparte = null; releer() },
                onUpdatePriceAdjustment = {}, onDelete = {}, onDismiss = { abierto = false },
                onAbrir = vm::abrirDetalle,
                onTeclearCantidad = { aparte = vm.teclearCantidad(item.id, it); releer() },
                piezasAparte = aparte,
                onCambiarAutomatico = { quitar: Boolean ->
                    if (quitar) vm.quitarAutomatico(item.id) else vm.volverAPonerAutomatico(item.id)
                    aparte = null
                    releer()
                }.takeIf { seOfrece },
            )
        }
    }

    @Test fun `Quitar regresa el precio completo y Volver a poner lo rebaja otra vez`() {
        val vm = caja()
        detalle(vm)
        cabe("Hora feliz (20 %)")
        cabe("−$10.00")
        leer("$40.00").assertIsDisplayed()

        compose.onNodeWithText("Quitar").performClick()
        assertEquals(5_000, vm.cartState.value.totalCents)
        leer("$50.00").assertIsDisplayed()
        cabe("Hora feliz (20 %)")
        noSeLee("−")
        compose.onAllNodesWithText("Quitar").assertCountEquals(0)

        compose.onNodeWithText("Volver a poner").performClick()
        assertEquals(4_000, vm.cartState.value.totalCents)
        leer("−$10.00").assertIsDisplayed()
    }

    @Test fun `con una cortesia el detalle solo ensena la cortesia, y al quitarla regresa`() {
        detalle(caja())
        compose.onNodeWithText("Cortesía").performClick()
        noSeLee("Hora feliz")
        compose.onAllNodesWithText("Quitar").assertCountEquals(0)
        compose.onNodeWithText("Cortesía").performClick()
        leer("Hora feliz (20 %)").assertIsDisplayed()
    }

    /** Con una parte ya cobrada el precio no se mueve: el botón no se queda muerto. */
    @Test fun `si ya no se puede cambiar se lee el descuento sin boton`() {
        val vm = caja()
        detalle(vm, seOfrece = false)
        leer("Hora feliz (20 %)").assertIsDisplayed()
        compose.onAllNodesWithText("Quitar").assertCountEquals(0)
    }

    private var suelto by mutableStateOf(corte)

    private fun detalleSuelto(oscuro: Boolean = false, aparte: PiezasAparte? = null, onCambiar: ((Boolean) -> Unit)? = {}, fondo: (Color) -> Unit = {}) =
        compose.setContent {
            AvoqadoTheme(darkTheme = oscuro) {
                fondo(MaterialTheme.colorScheme.surface)
                CartItemDetailPanel(
                    item = suelto, isTablet = false, tipoDeLaVenta = null, onUpdateQuantity = {}, onUpdateNote = {}, onToggleCortesia = { _, _ -> },
                    onUpdatePriceAdjustment = {}, onDelete = {}, onDismiss = {}, piezasAparte = aparte, onCambiarAutomatico = onCambiar,
                )
            }
        }

    @Test fun `sin nada que rebajar el detalle no ofrece quitar ni volver a poner`() {
        detalleSuelto()
        (sinRebajaAutomatica + sinRebajaAutomatica.map { it.copy(automaticoQuitado = true) }).forEach {
            suelto = it
            noSeLee("Hora feliz")
            compose.onAllNodesWithText("Quitar").assertCountEquals(0)
            noSeLee("Volver a poner")
        }
    }

    @Test fun `quitado y sin poder regresarlo no se nombra`() {
        suelto = corte.copy(automaticoQuitado = true)
        detalleSuelto(onCambiar = null)
        noSeLee("Hora feliz")
    }

    @Test fun `los dos botones miden al menos 48 dp`() {
        detalleSuelto()
        listOf("Quitar" to corte, "Volver a poner" to corte.copy(automaticoQuitado = true)).forEach { (boton, item) ->
            suelto = item
            compose.waitForIdle()
            val area = compose.onNodeWithText(boton).fetchSemanticsNode().touchBoundsInRoot
            assertTrue("«$boton» mide ${area.size}", with(compose.density) { minOf(area.width, area.height).toDp().value } >= 48f)
        }
    }

    private fun seLeeBien(oscuro: Boolean) {
        var fondo = Color.Unspecified
        val aparte = PiezasAparte(1, con = null, yaNoAplica = horaFeliz)
        detalleSuelto(oscuro, aparte) { fondo = it }
        fun revisa(vararg textos: String) = textos.forEach {
            val c = contraste(it, fondo)
            assertTrue("«$it» tiene contraste $c (oscuro=$oscuro)", c >= 4.5f)
        }
        revisa("Hora feliz (20 %)", "−$10.00", "Quitar", aparte.texto)
        suelto = corte.copy(automaticoQuitado = true)
        compose.waitForIdle()
        revisa("Hora feliz (20 %)", "Volver a poner")
    }

    @Test fun `en claro todo se lee`() = seLeeBien(oscuro = false)
    @Test fun `en oscuro todo se lee`() = seLeeBien(oscuro = true)

    private fun elCarritoSeLeeBien(oscuro: Boolean) {
        var fondo = Color.Unspecified
        venta = CartState(items = listOf(corte))
        carrito(oscuro) { fondo = it }
        listOf("Hora feliz (20 %)", "−$10.00").forEach { assertTrue("«$it» (oscuro=$oscuro)", contraste(it, fondo) >= 4.5f) }
    }

    @Test fun `en claro el renglon se lee`() = elCarritoSeLeeBien(oscuro = false)
    @Test fun `en oscuro el renglon se lee`() = elCarritoSeLeeBien(oscuro = true)

    @Test fun `con la letra al maximo Quitar y Quitar producto siguen a la vista`() {
        RuntimeEnvironment.setFontScale(2f)
        val aparte = PiezasAparte(11, con = null, yaNoAplica = horaFeliz)
        detalleSuelto(aparte = aparte)
        listOf("Hora feliz (20 %)", "−$10.00", "Quitar", aparte.texto, "Quitar producto").forEach(::cabe)
        suelto = corte.copy(automaticoQuitado = true)
        listOf("Hora feliz (20 %)", "Volver a poner", "Quitar producto").forEach(::cabe)
    }

    // MARK: - Las piezas que van aparte

    private val casilla get() = compose.onNode(hasSetTextAction())

    private fun teclear(digitos: String) {
        casilla.performClick()
        digitos.forEach { casilla.performTextInput(it.toString()) }
    }

    @Test fun `P1 teclear 13, soltar la casilla y teclear 13 otra vez deja 13 piezas y lo explica`() {
        val vm = caja(piezas = 2)
        ahora = null
        detalle(vm)
        val aviso = "11 más van aparte, a precio completo: «Hora feliz» ya no aplica."
        repeat(2) {
            teclear("13")
            assertEquals(listOf(2, 11), vm.piezas)
            casilla.performImeAction() // «Listo» suelta la casilla: enseña otra vez el 2 de este renglón
            casilla.assertTextEquals("2")
            cabe(aviso)
        }
        assertEquals(listOf(2, 11), vm.piezas)
        leer(aviso).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    @Test fun `cada toque del mas se cuenta en el aviso, que se va con el siguiente cambio que se queda`() {
        val vm = caja(piezas = 2)
        ahora = null
        detalle(vm)
        val mas = compose.onNodeWithContentDescription("Mas")
        mas.performClick()
        leer("1 más va aparte, a precio completo: «Hora feliz» ya no aplica.").assertIsDisplayed()
        mas.performClick()
        leer("2 más van aparte, a precio completo: «Hora feliz» ya no aplica.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Menos").performClick()
        noSeLee("aparte")
        assertEquals(listOf(1, 2), vm.piezas)
    }

    @Test fun `al cerrar el detalle el aviso se va y lo que se teclee cuenta desde lo que ya hay`() {
        val vm = caja(piezas = 2)
        ahora = null
        detalle(vm)
        teclear("5")
        leer("3 más van aparte, a precio completo: «Hora feliz» ya no aplica.").assertIsDisplayed()
        abierto = false
        compose.waitForIdle()
        abierto = true
        noSeLee("aparte")
        teclear("4")
        assertEquals(listOf(2, 5), vm.piezas)
    }

    // MARK: - Dividir por producto

    @Test fun `al dividir por producto se lee por que ese producto cuesta menos`() {
        val cera = CartItem(id = "cera", type = CartItemType.ProductItem("cera"), name = "Cera", unitPrice = 3_000)
        compose.setContent { AvoqadoTheme { SplitPaymentSheet(totalCents = 7_000, items = listOf(corte, cera), onDismiss = {}, onConfirm = {}) } }
        compose.onNodeWithText("Por producto").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        listOf("Corte x1", "Hora feliz (20 %)", "−$10.00", "$40.00", "Cera x1", "$30.00").forEach { leer(it).assertExists() }
    }

    // MARK: - La pantalla de Cobrar

    /** `CheckoutScreen` no se monta aquí: sin estas líneas el panel saldría sin «Quitar» y sin avisar, y ninguna otra prueba lo vería. */
    @Test fun `Cobrar conecta el detalle con el carrito`() {
        val panel = File("src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText()
            .substringAfter("        CartItemDetailPanel(\n").substringBefore("onDismiss = { selectedCartItem = null }")
        listOf(
            "piezasAparte.sumando(cartViewModel.updateQuantity(item.id,", "piezasAparte = cartViewModel.teclearCantidad(item.id,",
            "onAbrir = cartViewModel::abrirDetalle", "piezasAparte = piezasAparte,",
            "cartViewModel.quitarAutomatico(item.id)", "cartViewModel.volverAPonerAutomatico(item.id)", "precioYaDecidido()",
        ).forEach { assertTrue("falta «$it»", it in panel) }
    }
}
