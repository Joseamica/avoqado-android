package com.avoqado.pos.payment

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.payment.presentation.AgregarProductosEncima
import com.avoqado.pos.payment.presentation.AgregarProductosViewModel
import com.avoqado.pos.payment.presentation.AgregarProductosViewModel.Agregado
import com.avoqado.pos.payment.presentation.AgregarProductosViewModel.Estado
import com.avoqado.pos.payment.presentation.BotonAgregarProductos
import com.avoqado.pos.payment.presentation.TextosDeAgregar
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.pos.data.CodigoLeido
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.PreBillBalance
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:nube0000:na59c6c6 · «Agregar productos» a la cuenta de una cita: qué se ve, qué se deja tocar y qué se dice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class AgregarProductosPantallaTest {
    @get:Rule val rule = createComposeRule()

    private val shampoo = Product(id = "p-shampoo", name = "Shampoo", priceValue = 250.0, categoryId = "c-1", barcode = "750100")
    private val cafe = Product(id = "p-cafe", name = "Café", priceValue = 50.0, categoryId = "c-1", barcode = "750200", modifierGroups = listOf(
        ProductModifierGroupEntry(group = ModifierGroupData(id = "g", name = "Leche", modifiers = listOf(Modifier(id = "m", name = "Avena")))),
    ))
    private val jamon = Product(id = "p-jamon", name = "Jamón", priceValue = 300.0, categoryId = "c-2", barcode = "750300", soldByWeight = true)
    private val cuenta = OrderDetail(id = "o1", orderNumber = "RES-00000001", customerName = "Ana Prueba", version = 3, aceptaProductos = true,
        items = listOf(OrderDetailItem(id = "i1", productName = "Corte", unitPrice = 350.0, total = 350.0)),
        preBillBalance = PreBillBalance(35_000, 0, 35_000))
    private val linea = CartItem(id = "l1", type = CartItemType.ProductItem("p-shampoo"), name = "Shampoo", unitPrice = 25_000)

    private val estado = MutableStateFlow(Estado(cuenta = cuenta))
    private val agregado = MutableStateFlow<Agregado?>(null)
    private val lecturas = MutableSharedFlow<CodigoLeido>(extraBufferCapacity = 4)
    private val vm = mockk<AgregarProductosViewModel>(relaxed = true).also {
        every { it.estado } returns estado
        every { it.agregado } returns agregado
        every { it.productos } returns MutableStateFlow(listOf(shampoo, cafe, jamon))
        every { it.categorias } returns MutableStateFlow(listOf(ProductCategory("c-1", "Venta"), ProductCategory("c-2", "Carnes")))
        every { it.cargando } returns MutableStateFlow(false)
        every { it.codigosEscaneados } returns lecturas
        every { it.cerrar() } answers { estado.value = Estado() }
    }
    private var vueltas = 0
    private val enLinea = androidx.compose.runtime.mutableStateOf(true)
    private fun pintar() { rule.setContent { AgregarProductosEncima("o1", enLinea.value, vm, alCerrar = { vueltas++ }) } }
    private fun buscar(texto: String) = rule.onNode(hasSetTextAction()).performTextInput(texto)

    @Test fun `el boton en gris dice por que, y con todo en orden abre el selector con la cuenta que se ve`() {
        val porQueNo = MutableStateFlow<String?>(TextosDeAgregar.SIN_PERMISO)
        every { vm.porQueNo(any()) } answers { porQueNo.value }
        enLinea.value = false
        rule.setContent { Column { BotonAgregarProductos(cuenta, enLinea.value, vm) } }
        rule.onNodeWithText("Agregar productos").assertIsNotEnabled()
        rule.onNodeWithText("No tienes permiso para agregar productos. Pídeselo a tu gerente.").assertExists()
        porQueNo.value = null; enLinea.value = true
        rule.onNodeWithText("Agregar productos").assertIsEnabled().performClick()
        verify(exactly = 1) { vm.abrir(cuenta) }
    }

    @Test fun `se busca y se toca - lo que va por peso no se ofrece y dice donde se cobra`() {
        pintar()
        rule.onNodeWithText("Carnes").assertDoesNotExist()
        buscar("sham")
        rule.onNodeWithText("Shampoo").performClick()
        verify(exactly = 1) { vm.tocar(shampoo) }
        buscar("zz")
        rule.onNodeWithText("Lo que se vende por peso y los combos se cobran aparte, en Cobrar.", substring = true).assertExists()
    }

    @Test fun `con opciones abre su ficha, sin descuento, ajuste de precio ni cortesia`() {
        pintar()
        buscar("caf")
        rule.onNodeWithText("Café").performClick()
        verify(exactly = 0) { vm.tocar(any()) }
        rule.onNodeWithText("Nota del producto").assertExists()
        for (no in listOf("Descuentos", "Ajuste de precio", "Cortesía", "Agregar al carrito")) rule.onNodeWithText(no).assertDoesNotExist()
        // La ficha ignora un segundo toque en 800 ms, y aquí el reloj arranca casi en cero.
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1))
        rule.onNodeWithText("Agregar").performClick()
        verify(exactly = 1) { vm.agregarConOpciones(cafe, 1, emptyList(), null) }
        rule.onNodeWithText("Nota del producto").assertDoesNotExist()
    }

    @Test fun `una lectura de la pistola entra directo, y la que no se vende aqui se queda escrita`() {
        pintar(); rule.waitForIdle()
        lecturas.tryEmit(CodigoLeido("750100")); rule.waitForIdle()
        verify(exactly = 1) { vm.tocar(shampoo) }
        lecturas.tryEmit(CodigoLeido("750300")); rule.waitForIdle()
        verify(exactly = 1) { vm.tocar(any()) }
        rule.onNodeWithText("No encontramos «750300»", substring = true).assertExists()
    }

    @Test fun `el total va en el boton, y mientras viaja dice Agregando y no deja salir`() {
        pintar()
        rule.onNodeWithText("Agregar a la cuenta").assertIsNotEnabled()
        estado.value = Estado(cuenta, listOf(linea), "k1")
        rule.onNodeWithText("Agregar $250.00 a la cuenta").assertIsEnabled().performClick()
        verify(exactly = 1) { vm.agregar() }
        estado.value = estado.value.copy(enviando = true)
        rule.onNodeWithText("Agregando…").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        rule.onNodeWithText("¿Salir sin agregar?").assertDoesNotExist()
        verify(exactly = 0) { vm.cerrar() }
    }

    @Test fun `en duda no se elige nada mas - solo Agregar otra vez o salir`() {
        estado.value = Estado(cuenta, listOf(linea), "k1", enDuda = PrintConfig(), aviso = TextosDeAgregar.EN_DUDA)
        pintar()
        for (que in listOf("Más Shampoo", "Quitar Shampoo")) rule.onNodeWithContentDescription(que).assertIsNotEnabled()
        rule.onNodeWithText("Agregar nota").assertIsNotEnabled()
        buscar("caf")
        rule.onNodeWithText("Café").performClick()
        rule.onNodeWithText("Nota del producto").assertDoesNotExist()
        lecturas.tryEmit(CodigoLeido("750100")); rule.waitForIdle()
        verify(exactly = 0) { vm.tocar(any()) }
        rule.onNodeWithText("Agregar $250.00 a la cuenta").assertIsEnabled()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        rule.onNodeWithText("¿Salir sin agregar?").assertExists()
    }

    @Test fun `se va la red con el selector abierto - lo dice, no se pierde lo elegido y al volver se puede agregar`() {
        estado.value = Estado(cuenta, listOf(linea), "k1", aviso = TextosDeAgregar.EN_DUDA)
        pintar()
        enLinea.value = false
        rule.onNodeWithText("Agregar ${'$'}250.00 a la cuenta").assertIsNotEnabled()
        rule.onNodeWithText("Sin conexión: para agregar productos necesitas internet").assertExists()
        rule.onNodeWithText(TextosDeAgregar.EN_DUDA).assertExists()
        enLinea.value = true
        rule.onNodeWithText("Agregar ${'$'}250.00 a la cuenta").assertIsEnabled()
        rule.onNodeWithText("Sin conexión: para agregar productos necesitas internet").assertDoesNotExist()
    }

    @Test fun `la cuenta que cambio se ensena con lo que trae ahora`() {
        val aviso = "Esta cuenta cambió: ahora dice $600.00. Revísala antes de agregar."
        estado.value = Estado(cuenta.copy(version = 4, items = cuenta.items + OrderDetailItem(id = "i2", productName = "Tinte", total = 250.0),
            preBillBalance = PreBillBalance(60_000, 0, 60_000)), listOf(linea), "k1", aviso = aviso)
        pintar()
        rule.onNodeWithText(aviso).assertExists()
        rule.onNodeWithText("1 × Tinte").assertExists()
        rule.onNodeWithText("$600.00").assertExists()
    }

    @Config(qualifiers = "w411dp-h891dp")
    @Test fun `en el telefono caben la busqueda, lo elegido y el boton`() {
        estado.value = Estado(cuenta, List(8) { linea.copy(id = "l$it") }, "k1")
        pintar()
        rule.onNode(hasSetTextAction()).assertIsDisplayed()
        rule.onNodeWithText("Por agregar").assertIsDisplayed()
        rule.onNodeWithText("Agregar ${'$'}2,000.00 a la cuenta").assertIsDisplayed()
    }

    @Test fun `salir con algo elegido pregunta, y sin nada cierra`() {
        estado.value = Estado(cuenta, listOf(linea), "k1")
        pintar()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        verify(exactly = 0) { vm.cerrar() }
        rule.onNodeWithText("¿Salir sin agregar?").assertExists()
        rule.onNodeWithText("Salir").performClick()
        rule.waitForIdle()
        verify(exactly = 1) { vm.cerrar() }
        assertEquals("la cuenta se vuelve a leer una vez", 1, vueltas)
    }

    @Test fun `la cuenta no se desmonta mientras se elige, y al entrar lo dice`() {
        pintar(); rule.waitForIdle()
        assertTrue(PaymentOverlayState.isPaying.value)
        estado.value = Estado(); agregado.value = Agregado("o1", null); rule.waitForIdle()
        assertFalse(PaymentOverlayState.isPaying.value)
        assertEquals(1, vueltas)
        rule.onAllNodesWithText(TextosDeAgregar.LISTO).assertCountEquals(1)
        agregado.value = Agregado("o1", "Shampoo: $270.00"); rule.waitForIdle()
        rule.onNodeWithText("Revisa el precio").assertExists()
        rule.onNodeWithText("Shampoo: $270.00").assertExists()
    }

    @Test fun `lo de otra cuenta no se ve en esta`() {
        estado.value = Estado(cuenta.copy(id = "o2")); agregado.value = Agregado("o2", null)
        pintar(); rule.waitForIdle()
        rule.onNodeWithText("Agregar a la cuenta").assertDoesNotExist()
        rule.onNodeWithText(TextosDeAgregar.LISTO).assertDoesNotExist()
        assertEquals(0, vueltas)
    }
}
