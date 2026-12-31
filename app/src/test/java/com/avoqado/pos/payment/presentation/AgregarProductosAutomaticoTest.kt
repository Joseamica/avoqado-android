package com.avoqado.pos.payment.presentation

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.model.GrupoDelCliente
import com.avoqado.pos.payment.data.model.AutoDiscountRequest
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.VariantOption
import com.avoqado.pos.tables.data.AddOrderItemRequest
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.UpdatedOrder
import com.avoqado.pos.tables.presentation.HoraFelizDePrueba
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response

/** hz:3d4be3d8:D3 · «Agregar productos» en la cuenta de una cita: el producto entra con su descuento automático y el servicio no cambia. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class AgregarProductosAutomaticoTest {
    @get:Rule val rule = createComposeRule()

    private val hora = HoraFelizDePrueba("v1")
    private val corte = OrderDetailItem(id = "i-corte", productId = "p-corte", productName = "Corte", unitPrice = 350.0, total = 350.0)
    private val cuenta = OrderDetail(id = "o1", orderNumber = "RES-00000001", version = 3, aceptaProductos = true, items = listOf(corte),
        preBillBalance = PreBillBalance(35_000, 0, 35_000))
    private val shampoo = Product(id = "p-shampoo", name = "Shampoo", priceValue = 100.0)
    private val catalogo = MutableStateFlow(emptyList<Product>())
    private val enviados = mutableListOf<List<AddOrderItemRequest>>()
    private val respuesta = CompletableDeferred<Result<UpdatedOrder>>()
    private val repo = mockk<TableServiceRepository> {
        coEvery { addRound("v1", "o1", any(), any()) } coAnswers { enviados += thirdArg<List<AddOrderItemRequest>>(); respuesta.await() }
    }
    private fun caja(hora: HoraFelizDePrueba) = AgregarProductosViewModel(
        repo,
        mockk<ProductsRepository>(relaxed = true) {
            every { products } returns catalogo
            every { categories } returns MutableStateFlow(emptyList())
            every { isLoading } returns MutableStateFlow(false)
            every { error } returns MutableStateFlow(null)
        },
        mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "v1"
            every { generacionDeSesion } returns MutableStateFlow(1L)
            every { generacion } returns 1L
        },
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), LectorHidBus(), hora.pon,
    ).apply { abrir(cuenta) }
    private val vm = caja(hora)

    private fun lineas() = vm.estado.value.lineas.map { it.quantity to it.totalPrice }

    @Test fun `el producto entra rebajado y el servicio de la cita se queda igual`() {
        vm.tocar(shampoo)
        assertEquals(8_000, vm.estado.value.totalCents)
        assertEquals("lo que ya traía la cuenta no se toca", listOf(corte), vm.estado.value.cuenta?.items)
        vm.agregar()
        rule.waitForIdle()
        assertEquals(listOf(AutoDiscountRequest("firma-hora", HoraFelizDePrueba.AGREGADO)), enviados.single().map { it.autoDiscount })
    }

    @Test fun `con opciones tambien, sobre el precio con sus extras`() {
        vm.agregarConOpciones(shampoo, 2, listOf(SelectedModifier("g", "Tamaño", "m", "Grande", 5_000)), null)
        assertEquals(listOf(2 to 24_000), lineas())
    }

    @Test fun `P1 la cantidad se mueve en su renglon aunque termine la hora, y otro toque entra a precio completo`() {
        vm.tocar(shampoo); vm.tocar(shampoo)
        assertEquals(listOf(2 to 16_000), lineas())
        hora.termina()
        val id = vm.estado.value.lineas.single().id
        vm.cambiarCantidad(id, 3)
        assertEquals(listOf(3 to 24_000), lineas())
        assertNull(vm.estado.value.aviso)
        vm.tocar(shampoo); vm.tocar(shampoo)
        assertEquals(listOf(3 to 24_000, 2 to 20_000), lineas())
        vm.cambiarCantidad(id, 1)
        assertEquals(listOf(1 to 8_000, 2 to 20_000), lineas())
        vm.cambiarCantidad(id, 0)
        assertEquals(listOf(2 to 20_000), lineas())
    }

    @Test fun `P1 a precio completo, si empieza la hora el mas sigue igual y otro toque entra rebajado`() {
        hora.termina()
        vm.tocar(shampoo)
        hora.empieza()
        vm.cambiarCantidad(vm.estado.value.lineas.single().id, 2)
        vm.tocar(shampoo)
        assertEquals(listOf(2 to 20_000, 1 to 8_000), lineas())
    }

    @Test fun `P1 quitado, sube a precio completo, y Volver a poner es de todo el renglon`() {
        vm.tocar(shampoo)
        val id = vm.estado.value.lineas.single().id
        vm.quitarAutomatico(id)
        hora.termina()
        vm.cambiarCantidad(id, 3)
        assertEquals(listOf(3 to 30_000), lineas())
        vm.volverAPonerAutomatico(id)
        assertEquals(listOf(3 to 24_000), lineas())
    }

    /** CA-1: el precio de la ficha es el que entra, aunque la hora termine con ella abierta. */
    @Test fun `la ficha dice en el boton con cuanto entra y asi entra`() {
        catalogo.value = listOf(shampoo.copy(modifierGroups = listOf(ProductModifierGroupEntry(group = ModifierGroupData("g", "Tamaño",
            modifiers = listOf(Modifier("m", "Grande", 50.0)))))))
        rule.setContent { AgregarProductosEncima("o1", true, vm, alCerrar = {}) }
        rule.onNodeWithText("Shampoo").performClick()
        rule.onNodeWithText("Grande").performClick()
        listOf("$150.00", "Hora feliz (20 %)", "−$30.00").forEach { rule.onNodeWithText(it).assertExists("«$it»") }
        hora.termina()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1)) // la ficha toma el primer toque como doble
        rule.onNodeWithText("Agregar • $120.00").performClick()
        rule.waitForIdle()
        assertEquals(listOf(1 to 12_000), lineas())
    }

    /** CA3-1: prometía $80.00 y, junto a uno al que se le quitó, la cuenta subía $100.00. Con descuento ya no dice importe; sin él, el de siempre. */
    @Test fun `el boton de la talla no promete importe si trae descuento automatico`() {
        catalogo.value = listOf("Chica", "Grande").map { Product(id = it, name = "Shampoo · $it", priceValue = 100.0,
            productGroupId = "g1", productGroupName = "Shampoo", variantOptions = listOf(VariantOption("Tamaño", it, 0, 0))) }
        rule.setContent { AgregarProductosEncima("o1", true, vm, alCerrar = {}) }
        // El toque por coordenadas no atina dentro de una hoja.
        fun tocar(texto: String) { rule.onNodeWithText(texto).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
        fun agregarChica(boton: String) = listOf("Shampoo", "Chica", boton).forEach(::tocar)
        agregarChica("Agregar al carrito")
        assertEquals(listOf(1 to 8_000), lineas())
        hora.termina()
        agregarChica("Agregar al carrito · $100.00")
        assertEquals(listOf(1 to 8_000, 1 to 10_000), lineas())
    }

    /** RT-1: el renglón enseña su precio de lista y la rebaja abajo, antes y después de agregarlo; el total va rebajado. */
    @Test fun `el precio de lista y su rebaja se leen igual por agregar y ya en la cuenta`() {
        rule.setContent { AgregarProductosEncima("o1", true, vm, alCerrar = {}) }
        rule.runOnIdle { vm.tocar(shampoo) }
        listOf("$100.00", "Hora feliz (20 %)", "−$20.00", "Agregar $80.00 a la cuenta").forEach { rule.onNodeWithText(it).assertExists("por agregar: «$it»") }

        rule.runOnIdle {
            vm.abrir(cuenta.copy(version = 4, items = listOf(corte, OrderDetailItem("i-shampoo", "p-shampoo", "Shampoo", 1, 100.0, 100.0)),
                discounts = listOf(AppliedOrderDiscount("d1", "Hora feliz", 20.0, itemId = "i-shampoo"))))
        }
        listOf("1 × Shampoo", "$100.00", "Hora feliz", "−$20.00").forEach { rule.onNodeWithText(it).assertExists("ya en la cuenta: «$it»") }
    }

    /** hz:2eb4740a:D14 · «$10 menos» en 3 cremas de $50 que se lleva quien vino a su cita. */
    @Test fun `P1 un monto en 3 piezas se lee en 30 pesos, el boton dice 120 y viaja con sus 3 piezas`() {
        val vm = caja(HoraFelizDePrueba("v1", listOf(HoraFelizDePrueba.DIEZ_MENOS)))
        rule.setContent { AgregarProductosEncima("o1", true, vm, alCerrar = {}) }
        rule.runOnIdle { repeat(3) { vm.tocar(Product(id = "p-crema", name = "Crema", priceValue = 50.0)) } }
        listOf("$150.00", "Promo de la tarde ($10 c/u)", "−$30.00").forEach { rule.onNodeWithText(it).assertExists("«$it»") }
        rule.onNodeWithText("Agregar $120.00 a la cuenta").performClick()
        rule.waitForIdle()
        assertEquals(listOf(3 to AutoDiscountRequest("firma-diez", HoraFelizDePrueba.AGREGADO)), enviados.single().map { it.quantity to it.autoDiscount })
    }

    @Test fun `se lee con su nombre, se quita y se vuelve a poner con un toque, y mientras viaja no se mueve`() {
        rule.setContent { AgregarProductosEncima("o1", true, vm, alCerrar = {}) }
        rule.runOnIdle { vm.tocar(shampoo) }
        rule.onNodeWithText("Hora feliz (20 %)").assertExists()
        rule.onNodeWithText("−$20.00").assertExists()

        rule.onNodeWithContentDescription("Quitar Hora feliz").performClick()
        rule.onNodeWithText("Agregar $100.00 a la cuenta").assertExists()
        rule.onNodeWithContentDescription("Volver a poner Hora feliz").performClick()
        rule.onNodeWithText("Agregar $80.00 a la cuenta").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Agregando…").assertIsNotEnabled()
        rule.onNodeWithText("Hora feliz (20 %)").assertExists()
        rule.onNodeWithContentDescription("Quitar Hora feliz").assertDoesNotExist()
        vm.quitarAutomatico(vm.estado.value.lineas.single().id)
        assertEquals("ya va en camino", 8_000, vm.estado.value.totalCents)
    }

    // MARK: - El grupo de la clienta (hz:2eb4740a:D14)

    private val lupita = cuenta.copy(customerId = "lupita", customerGroup = GrupoDelCliente("grupo-a", "Socias"))
    private val conGrupo = HoraFelizDePrueba("v1", listOf(
        ReglaAutomatica(id = "hora", name = "Hora feliz", value = 20.0, scope = "ITEM", timeFrom = "18:00", timeUntil = "19:59", firma = "firma-hora"),
        ReglaAutomatica(id = "socias", name = "Socias", porcentaje = 30.0, customerGroupId = "grupo-a", requiere = listOf("GRUPO"), scope = "ITEM", firma = "firma-socias"),
    ))

    @Test fun `el producto entra con el descuento del grupo de la clienta, y dice cuando se agrego`() {
        val vm = caja(conGrupo).apply { abrir(lupita) }
        assertEquals("Socias", vm.automaticoDe(shampoo)?.nombre)
        vm.tocar(shampoo)
        vm.agregarConOpciones(shampoo, 1, emptyList(), "para regalo")
        vm.quitarAutomatico(vm.estado.value.lineas.last().id)
        assertEquals(listOf(7_000, 10_000), vm.estado.value.lineas.map { it.totalPrice })
        conGrupo.termina()
        vm.agregar()
        rule.waitForIdle()
        assertEquals(listOf(HoraFelizDePrueba.AGREGADO to null, HoraFelizDePrueba.AGREGADO to listOf("socias")), enviados.single().map { it.addedAt to it.removedAutoDiscounts })
    }

    @Test fun `sin grupo, o con un SERVIDOR que no lo dice, entra como a cualquiera`() {
        listOf(cuenta.copy(customerId = "zoe", customerGroup = null), cuenta.copy(customerId = "lupita")).forEach { de ->
            val vm = caja(conGrupo).apply { abrir(de); tocar(shampoo) }
            assertEquals(8_000, vm.estado.value.totalCents)
        }
    }

    /** Otra caja le quitó la clienta mientras se elegía: el SERVIDOR no agrega nada, y lo que se ve ya es de la cuenta de ahora. */
    @Test fun `si la cuenta cambio de clienta, lo elegido se decide otra vez antes de volver a enviarlo`() {
        val vm = caja(conGrupo).apply { abrir(lupita); tocar(shampoo) }
        conGrupo.termina() // se decide con la hora en que se agregó, no con la de ahora
        coEvery { repo.cuentaEnSegundoPlano("v1", "o1") } returns cuenta.copy(version = 4, customerGroup = null)
        respuesta.complete(Result.failure(HttpException(Response.error<Any>(409, """{"code":"VERSION_CONFLICT"}""".toResponseBody()))))
        vm.agregar()
        rule.waitForIdle()
        assertEquals("montaje", 4, vm.estado.value.cuenta?.version)
        assertEquals(8_000, vm.estado.value.totalCents)
        vm.agregar()
        rule.waitForIdle()
        assertEquals(listOf("firma-socias", "firma-hora"), enviados.map { it.single().autoDiscount?.firma })
        assertEquals("la hora de cuando se agregó", listOf(HoraFelizDePrueba.AGREGADO, HoraFelizDePrueba.AGREGADO), enviados.map { it.single().addedAt })
    }

    @Test fun `sin reglas entra a precio completo, como hoy`() {
        hora.termina()
        vm.tocar(shampoo)
        assertNull(vm.estado.value.lineas.single().automatico)
        assertEquals(10_000, vm.estado.value.totalCents)
    }
}
