package com.avoqado.pos.pos.presentation.upsell

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customerdisplay.CustomerContent
import com.avoqado.pos.customerdisplay.CustomerDisplayState
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.UpsellRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.UpsellRule
import com.avoqado.pos.pos.data.model.UpsellRulesPayload
import com.avoqado.pos.pos.data.model.UpsellSurfaces
import com.avoqado.pos.pos.presentation.cart.CartState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Upsell — el momento previo al cobro.
 *
 * Spec: Avoqado-HQ/specs/upsell-pantalla-cliente-2026-08-03.md
 *
 * 🔴 La propiedad que más importa de este archivo NO es que se muestren tarjetas:
 * es que NADA de esto pueda impedir un cobro. Un local que no puede cobrar porque
 * falló el motor de sugerencias es infinitamente peor que uno que no sugiere nada.
 * Por eso casi todos los casos de abajo verifican "devuelve null y se sigue".
 */
class UpsellViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    private lateinit var repo: UpsellRepository
    private lateinit var products: ProductsRepository
    private lateinit var display: CustomerDisplayState
    private lateinit var storage: SecureStorage

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun product(id: String, price: Double = 35.0, upsellEnabled: Boolean? = true) =
        Product(id = id, name = id, priceValue = price, active = true, upsellEnabled = upsellEnabled)

    private fun rule(id: String = "r1", suggested: String = "galleta") =
        UpsellRule(id = id, suggestedProductId = suggested, triggerType = "ALWAYS")

    /** Una venta sin descuentos automáticos: casi todos los casos de aquí. */
    private fun UpsellViewModel.offer(cart: CartState, context: UpsellContext) = offer(cart, context, automaticoDe = { null })

    private fun cart(vararg productIds: String) = CartState(
        items = productIds.map {
            CartItem(type = CartItemType.ProductItem(it), name = it, unitPrice = 5000)
        },
    )

    /** `impressionId` real (UUID) — no se puede forzar, así que el holdout se
     *  controla con el porcentaje: 0 = nadie, 100 = todos. */
    private fun viewModel(
        rules: List<UpsellRule> = listOf(rule()),
        catalog: List<Product> = listOf(product("galleta")),
        surfaces: UpsellSurfaces = UpsellSurfaces(),
        holdoutPercent: Int = 0,
        venueId: String? = "venue-1",
        realDisplay: CustomerDisplayState? = null,
        descuentos: List<com.avoqado.pos.pos.data.model.Discount> = emptyList(),
    ): UpsellViewModel {
        repo = mockk(relaxed = true)
        every { repo.rules } returns rules
        every { repo.surfaces } returns surfaces
        every { repo.holdoutPercent } returns holdoutPercent

        products = mockk(relaxed = true)
        every { products.products } returns MutableStateFlow(catalog)

        display = realDisplay ?: mockk<CustomerDisplayState>(relaxed = true).also {
            every { it.isPresenting } returns MutableStateFlow(false)
        }

        storage = mockk(relaxed = true)
        every { storage.venueId } returns venueId

        return UpsellViewModel(repo, products, display, storage, mockk(relaxed = true) { every { discounts } returns MutableStateFlow(descuentos) })
    }

    // ── el camino feliz ───────────────────────────────────────────────────────

    @Test
    fun `con una regla activa y producto habilitado se abre el momento`() {
        val vm = viewModel()
        val moment = vm.offer(cart("cafe"), UpsellContext.COUNTER)

        assertNotNull(moment)
        assertEquals(1, moment!!.cards.size)
        assertEquals("galleta", moment.cards[0].productId)
        assertEquals(moment, vm.moment.value)
    }

    @Test
    fun `las tarjetas se espejan en la pantalla del cliente`() {
        val vm = viewModel()
        vm.offer(cart("cafe"), UpsellContext.COUNTER)

        io.mockk.verify { display.show(match { it is CustomerContent.Upsell && it.cards.size == 1 }) }
    }

    /** hz:2eb4740a:D2: como el SERVIDOR con uno vencido: se sugiere al precio de lista, sin prometer lo que no va a entrar. */
    @Test
    fun `fuera del horario del descuento se sugiere sin el`() {
        val regla = rule().copy(linkedDiscount = com.avoqado.pos.pos.data.model.LinkedDiscount("d1", "PERCENTAGE", 20.0, "-20%"))
        val feliz = com.avoqado.pos.pos.data.model.Discount(id = "d1", name = "Hora feliz", value = 20.0, scope = "ITEM", timeFrom = "17:00", timeUntil = "19:00")
        fun ofrecida(hora: String) = viewModel(rules = listOf(regla), descuentos = listOf(feliz))
            .offer(cart("cafe"), UpsellContext.COUNTER, automaticoDe = { null }) { java.time.ZonedDateTime.parse("2026-12-28T$hora:00-06:00[America/Mexico_City]") }!!.cards.single()

        assertEquals("-20%" to 2800, ofrecida("18:00").let { it.badge to it.displayPriceCents })
        assertEquals(null to 3500, ofrecida("20:00").let { it.badge to it.displayPriceCents })
    }

    /** hz:3d4be3d8:D3: el precio que leen la cajera y el cliente ya trae el descuento que la caja pondría sola. */
    @Test
    fun `la tarjeta lleva el automatico en la tira y en la pantalla del cliente`() {
        val feliz = com.avoqado.pos.pos.data.model.AutomaticoDelRenglon("regla-1", "Hora feliz", 20.0, "firma", "2026-12-29T00:30:00Z")
        val tarjeta = viewModel().offer(cart("cafe"), UpsellContext.COUNTER, automaticoDe = { feliz.takeIf { _ -> it.id == "galleta" } })!!.cards.single()

        assertEquals("-20%" to 2800, tarjeta.badge to tarjeta.displayPriceCents)
        io.mockk.verify { display.show(match { it is CustomerContent.Upsell && it.cards == listOf(tarjeta) }) }
    }

    /** hz:2eb4740a:D14: si al aceptar la venta es de otro grupo, el descuento se elige otra vez (`GrupoEnCobrarTest`). */
    @Test
    fun `la tarjeta recuerda de que grupo era la clienta al ofrecerla`() {
        val tarjeta = viewModel().offer(cart("cafe"), UpsellContext.COUNTER, automaticoDe = { null }, grupoId = "grupo-a")!!.cards.single()
        assertEquals("grupo-a", tarjeta.grupoConQueSeArmo)
    }

    // ── todo lo que hace que el cobro siga de largo ───────────────────────────

    @Test
    fun `un carrito vacío no abre momento`() {
        assertNull(viewModel().offer(CartState(), UpsellContext.COUNTER))
    }

    @Test
    fun `sin reglas no abre momento`() {
        assertNull(viewModel(rules = emptyList()).offer(cart("cafe"), UpsellContext.COUNTER))
    }

    @Test
    fun `P1 el veto del dueño sobre el producto gana`() {
        val vm = viewModel(catalog = listOf(product("galleta", upsellEnabled = false)))
        assertNull(vm.offer(cart("cafe"), UpsellContext.COUNTER))
    }

    @Test
    fun `la perilla apagada de esa superficie no abre momento`() {
        val vm = viewModel(surfaces = UpsellSurfaces(counter = false))
        assertNull(vm.offer(cart("cafe"), UpsellContext.COUNTER))
    }

    @Test
    fun `apagar mostrador NO apaga mesa-cobrando (son perillas independientes)`() {
        val vm = viewModel(surfaces = UpsellSurfaces(counter = false, tablePaying = true))
        assertNull(vm.offer(cart("cafe"), UpsellContext.COUNTER))
        assertNotNull(vm.offer(cart("cafe"), UpsellContext.TABLE_PAYING))
    }

    @Test
    fun `P1 un fallo interno NO abre momento — el cobro sigue`() {
        val vm = viewModel()
        // El catálogo revienta al leerse: el peor caso realista.
        every { products.products } throws IllegalStateException("catálogo roto")

        assertNull(vm.offer(cart("cafe"), UpsellContext.COUNTER))
        assertNull(vm.moment.value)
    }

    // ── grupo de control ──────────────────────────────────────────────────────

    @Test
    fun `P1 el grupo de control NO ve tarjetas pero SÍ se registra`() {
        val vm = viewModel(holdoutPercent = 100) // todos al control

        assertNull(vm.offer(cart("cafe"), UpsellContext.COUNTER))
        assertNull(vm.moment.value)
        // Sin este registro no hay contra qué comparar y el "aumento" del reporte
        // sería sólo el total de lo aceptado — un número que siempre se ve bien.
        io.mockk.verify(exactly = 1) { repo.rules }
        dispatcher.scheduler.advanceUntilIdle()
        io.mockk.coVerify { repo.recordImpression(match { it.contains("\"surface\":\"HOLDOUT\"") }, any()) }
    }

    // ── marcar / desmarcar ────────────────────────────────────────────────────

    @Test
    fun `marcar una tarjeta NO agrega nada, sólo cambia la selección`() {
        val vm = viewModel()
        val moment = vm.offer(cart("cafe"), UpsellContext.COUNTER)!!

        vm.toggle(moment.cards[0].ruleId)

        assertEquals(setOf(moment.cards[0].ruleId), vm.moment.value!!.selected)
        assertEquals(3500, vm.moment.value!!.selectedDeltaCents)
        io.mockk.verify { display.updateUpsellSelection(setOf(moment.cards[0].ruleId)) }
    }

    @Test
    fun `volver a tocar desmarca`() {
        val vm = viewModel()
        val ruleId = vm.offer(cart("cafe"), UpsellContext.COUNTER)!!.cards[0].ruleId

        vm.toggle(ruleId)
        vm.toggle(ruleId)

        assertTrue(vm.moment.value!!.selected.isEmpty())
        assertEquals(0, vm.moment.value!!.selectedDeltaCents)
    }

    // ── cierre del momento ────────────────────────────────────────────────────

    @Test
    fun `P1 al cerrar se sueltan los callbacks de la pantalla del cliente`() {
        // El CustomerDisplayState REAL: lo que interesa aquí es su estado, no que
        // se haya llamado un método.
        val realDisplay = CustomerDisplayState()
        val vm = viewModel(realDisplay = realDisplay)

        vm.offer(cart("cafe"), UpsellContext.COUNTER)
        assertNotNull(realDisplay.onUpsellToggled)
        assertNotNull(realDisplay.onUpsellConfirmed)
        assertNotNull(realDisplay.onUpsellDismissed)

        vm.finish(emptyList(), 0)

        // Un callback vivo de un momento ya cerrado es cómo un toque tardío del
        // cliente reabre algo cerrado — el mismo defecto que ya costó un bug en
        // la pantalla de propina.
        assertNull(realDisplay.onUpsellToggled)
        assertNull(realDisplay.onUpsellConfirmed)
        assertNull(realDisplay.onUpsellDismissed)
        assertNull(vm.moment.value)
    }

    @Test
    fun `un rechazo también se registra (es el dato que dice si estorba)`() {
        val vm = viewModel()
        vm.offer(cart("cafe"), UpsellContext.COUNTER)

        vm.finish(emptyList(), 0)
        dispatcher.scheduler.advanceUntilIdle()

        io.mockk.coVerify { repo.recordImpression(match { it.contains("\"accepted\":[]") }, any()) }
    }

    @Test
    fun `P1 los montos viajan en PESOS, no en centavos`() {
        val vm = viewModel()
        val moment = vm.offer(cart("cafe"), UpsellContext.COUNTER)!!
        vm.toggle(moment.cards[0].ruleId)

        vm.finish(moment.cards, addedAmountCents = 3500)
        dispatcher.scheduler.advanceUntilIdle()

        // 3500 centavos = 35.0 pesos. Mandar 3500 inflaría el reporte 100x.
        io.mockk.coVerify {
            repo.recordImpression(
                match { it.contains("\"reportedAmount\":35.0") && it.contains("\"cartSubtotalBefore\":50.0") },
                any(),
            )
        }
    }

    @Test
    fun `el externalId de lo aceptado es determinista y por índice`() {
        val vm = viewModel()
        val moment = vm.offer(cart("cafe"), UpsellContext.COUNTER)!!

        vm.finish(moment.cards, 3500)
        dispatcher.scheduler.advanceUntilIdle()

        io.mockk.coVerify {
            repo.recordImpression(match { it.contains("upsell:${moment.impressionId}:0") }, any())
        }
    }

    @Test
    fun `sin venue no se intenta registrar nada`() {
        val vm = viewModel(venueId = null)
        vm.offer(cart("cafe"), UpsellContext.COUNTER)
        vm.finish(emptyList(), 0)
        dispatcher.scheduler.advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { repo.recordImpression(any(), any()) }
    }

    @Test
    fun `D9 resuelto el momento no se vuelve a ofrecer en la misma venta, en la siguiente si`() {
        val vm = viewModel()
        val venta = cart("cafe")
        assertNotNull(vm.offer(venta, UpsellContext.COUNTER))

        vm.finish(emptyList(), 0)   // el cliente contestó en su pantalla; la cajera toca «Cobrar» otra vez

        assertNull(vm.offer(venta, UpsellContext.COUNTER))
        assertNotNull(vm.offer(cart("cafe"), UpsellContext.COUNTER))
    }

    @Test
    fun `D9 al cancelar el cobro la venta se puede volver a ofrecer y la impresion vieja ya no convierte`() {
        val vm = viewModel()
        val a = cart("cafe")
        vm.offer(a, UpsellContext.COUNTER)
        vm.finish(emptyList(), 0)

        vm.cancelPendingConversion()   // la cajera canceló el cobro (o salió a «Dividir importe»)

        assertNotNull(vm.offer(a, UpsellContext.COUNTER))
        vm.onOrderPaid("orden-A")   // el momento nuevo sigue abierto: nada que convertir
        dispatcher.scheduler.advanceUntilIdle()
        io.mockk.coVerify(exactly = 0) { repo.convertImpression(any(), any()) }
    }

    @Test
    fun `D9 restaurar otra venta encima suelta la sugerencia pendiente, repintar la misma no`() {
        val vm = viewModel()
        val a = cart("cafe")
        vm.offer(a, UpsellContext.COUNTER)
        vm.finish(emptyList(), 0)   // el cliente de A contestó en su pantalla

        vm.soltarSiEsOtraVenta(a.identidadDeVenta)           // la pantalla se repintó: sigue siendo A
        vm.onOrderPaid("orden-A")
        dispatcher.scheduler.advanceUntilIdle()
        io.mockk.coVerify(exactly = 1) { repo.convertImpression(any(), "orden-A") }

        vm.offer(cart("pan"), UpsellContext.COUNTER)
        vm.finish(emptyList(), 0)
        vm.soltarSiEsOtraVenta(cart("pan").identidadDeVenta)  // restauraron B encima
        vm.onOrderPaid("orden-B")
        dispatcher.scheduler.advanceUntilIdle()
        io.mockk.coVerify(exactly = 0) { repo.convertImpression(any(), "orden-B") }
    }

    // ── D13: la sugerencia sabe de qué venta es ───────────────────────────────

    @Test
    fun `D13 al cambiar de venta la tira de la anterior se cierra sin registrarse`() {
        val vm = viewModel()
        val a = cart("cafe")
        assertNotNull(vm.offer(a, UpsellContext.COUNTER))

        vm.soltarMomentoSiEsOtraVenta(a.identidadDeVenta)      // la pantalla se repinta con la misma venta: sigue
        assertNotNull(vm.moment.value)

        val b = cart("pan")                                    // restauraron B encima
        vm.soltarMomentoSiEsOtraVenta(b.identidadDeVenta)
        assertNull(vm.moment.value)
        vm.finish(emptyList(), 0)                              // el «Cobrar» de B ya no registra la tira de A
        vm.onOrderPaid("orden-B")
        dispatcher.scheduler.advanceUntilIdle()
        io.mockk.coVerify(exactly = 0) { repo.recordImpression(any(), any()) }
        io.mockk.coVerify(exactly = 0) { repo.convertImpression(any(), any()) }

        assertNotNull("B puede recibir su propia sugerencia", vm.offer(b, UpsellContext.COUNTER))
    }

    @Test
    fun `D13 con el carrito vacio la tira se cierra sin registrarse`() {
        val vm = viewModel()
        assertNotNull(vm.offer(cart("cafe"), UpsellContext.COUNTER))

        vm.soltarMomento()                                     // quitaron todo: el carrito vacío no tiene a quién sugerirle

        assertNull(vm.moment.value)
        vm.finish(emptyList(), 0)
        dispatcher.scheduler.advanceUntilIdle()
        io.mockk.coVerify(exactly = 0) { repo.recordImpression(any(), any()) }
    }

    @Test
    fun `D13 el registro pendiente de A no se cuenta en la venta C aunque se haya cerrado la tira de B`() {
        // Codex r2 #7: el cliente de A tocó «No, gracias»; la cajera restaura B (nueva sugerencia, minimizada) y luego C.
        val vm = viewModel()
        val a = cart("cafe")
        assertNotNull(vm.offer(a, UpsellContext.COUNTER))
        vm.finish(emptyList(), 0)
        val b = cart("cafe")
        assertNotNull(vm.offer(b, UpsellContext.COUNTER))
        val c = cart("cafe")
        vm.soltarMomentoSiEsOtraVenta(c.identidadDeVenta)          // al restaurar C se cierra la tira de B

        vm.soltarSiEsOtraVenta(c.identidadDeVenta)                 // «Cobrar» de C
        vm.onOrderPaid("orden-C")
        dispatcher.scheduler.advanceUntilIdle()

        io.mockk.coVerify(exactly = 0) { repo.convertImpression(any(), "orden-C") }
    }
}
