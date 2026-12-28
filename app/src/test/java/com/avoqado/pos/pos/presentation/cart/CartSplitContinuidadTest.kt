package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.giftcards.domain.aCartState
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SavedCartItem
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * 🔴 DINERO — La VIDA del id de orden entre las partes de un split de mostrador.
 *
 * El carrito es el dueño de la venta, así que el vínculo con la orden a medio
 * cobrar vive aquí y muere con el carrito: `clearCart()` lo borra, y como TODO
 * inicio de venta nueva pasa por `clearCart()` (cobro completo, guardar
 * carrito, pagar después, cambio de local, vaciar), el id no puede sobrevivir
 * a la venta que lo creó ni siquiera si mañana alguien agrega otro camino.
 *
 * La otra mitad: el vínculo sólo vale si el carrito SIGUE siendo la
 * continuación de esa venta. Mercancía nueva no está en la orden vieja, así que
 * cobrarla contra ella la dejaría descuadrada — se rompe el vínculo y se avisa.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CartSplitContinuidadTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)

    private val refresco = Product(id = "prod-refresco", name = "Refresco", priceValue = 30.0)

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { savedCartsRepository.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        every { savedCartsRepository.saveCart(any()) } returns true
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { secureStorage.venueId } returns "venue-1"
        // D6: quien cobra en estas pruebas tiene «Aplicar descuentos» (de fábrica en el piso).
        every { secureStorage.venuePermissions } returns listOf("discounts:apply")
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
    }

    private fun createViewModel(): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = savedCartsRepository,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk<ActiveCartState>(relaxed = true),
        orderRepository = mockk<OrderRepository>(relaxed = true),
        staffRepository = staffRepository,
        classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
        validateReferralUseCase = mockk(relaxed = true),
        captureReferralUseCase = mockk(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = mockk(relaxed = true),
        walletScanRepository = mockk(relaxed = true),
    )

    /** Deja el carrito como queda la parte 2 de un split por importe. */
    private fun CartViewModel.sembrarSaldoPendiente(orderId: String, cents: Int = 5000) {
        clearCart()
        addCustomAmount(name = "Saldo pendiente", amountCents = cents)
        markPendingSplitOrder(orderId)
    }

    // ── Sin split: nada que reusar ──────────────────────────────────────────────

    @Test
    fun `sin split pendiente no hay orden que reusar ni aviso`() = runTest {
        val vm = createViewModel()

        assertNull(vm.resolvePendingSplitOrderForCharge())
    }

    // ── La parte 2 reusa la orden ───────────────────────────────────────────────

    @Test
    fun `con saldo pendiente se reusa la orden de la parte 1`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")

        assertEquals("order-parte-1", vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `cancelar el cobro y volver a intentarlo sigue reusando la misma orden`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")

        assertEquals("order-parte-1", vm.resolvePendingSplitOrderForCharge())
        assertEquals("order-parte-1", vm.resolvePendingSplitOrderForCharge())
    }

    // ── hz:0dc01bdd:D1: el tipo de pedido es de ESTA venta ───────────────────────

    @Test
    fun `lo que falta por cobrar sigue siendo Recoger`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco); vm.setOrderType("PICKUP")

        vm.aplicarCobroConfirmado(splitType = "CUSTOMAMOUNT", paidItemIds = emptySet(), remainingBalanceCents = 1000)

        assertEquals("PICKUP", vm.cartState.value.orderType)
    }

    @Test
    fun `por producto con un saldo que no cuadra con los renglones tambien sigue siendo Recoger`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco); vm.addCustomAmount(name = "Pan", amountCents = 2000); vm.setOrderType("PICKUP")
        val pagado = vm.cartState.value.items.first { it.name == "Refresco" }.id

        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = setOf(pagado), remainingBalanceCents = 1500, saldoDelServidor = true)

        assertEquals("PICKUP", vm.cartState.value.orderType)
    }

    @Test
    fun `cobrada por producto hasta vaciarse, la venta siguiente no hereda Recoger`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco); vm.setOrderType("PICKUP")

        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = vm.cartState.value.items.map { it.id }.toSet(), remainingBalanceCents = 0)

        assertTrue(vm.cartState.value.isEmpty)
        assertEquals("DINE_IN", vm.cartState.value.orderType)
    }

    /** hz:0dc01bdd:D3: en una cafetería se elige antes del primer producto. */
    @Test
    fun `lo elegido con el carrito vacio se queda al agregar productos, y la venta siguiente empieza En el local`() = runTest {
        val vm = createViewModel()
        vm.setOrderType("TAKEOUT")
        vm.addProduct(refresco)
        assertEquals("TAKEOUT", vm.cartState.value.orderType)

        vm.aplicarCobroConfirmado(splitType = "FULLPAYMENT", paidItemIds = emptySet(), remainingBalanceCents = 0)

        assertTrue(vm.cartState.value.isEmpty)
        assertEquals("DINE_IN", vm.cartState.value.orderType)
    }

    // ── hz:08ce1314:D1: «Partes iguales» recuerda cuántas personas faltan ─────────

    private fun CartViewModel.cobrarParte(saldo: Int, faltan: Int?, tipo: String = "EQUALPARTS") =
        aplicarCobroConfirmado(splitType = tipo, paidItemIds = emptySet(), remainingBalanceCents = saldo, personasQueFaltan = faltan)

    @Test
    fun `400 entre 4 cobra cien a cada persona`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount(name = "Cena", amountCents = 40000)
        var partes = 4
        val cobrado = mutableListOf<Int>()
        while (!vm.cartState.value.isEmpty) {
            val total = vm.cartState.value.totalCents
            val parte = (total + partes - 1) / partes
            cobrado += parte
            vm.cobrarParte(total - parte, (partes - 1).takeIf { it > 0 })
            partes = vm.cartState.value.personasQueFaltan ?: 2   // donde abre la ventana
        }
        assertEquals(listOf(10000, 10000, 10000, 10000), cobrado)
    }

    @Test
    fun `cobrar de otra forma, vaciar o terminar la venta olvida las personas que faltan`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount(name = "Cena", amountCents = 40000)
        vm.cobrarParte(30000, 3)
        assertEquals(3, vm.cartState.value.personasQueFaltan)
        vm.cobrarParte(25000, null, tipo = "CUSTOMAMOUNT")
        assertNull(vm.cartState.value.personasQueFaltan)
        vm.cobrarParte(20000, 2)
        vm.clearCart()
        assertNull(vm.cartState.value.personasQueFaltan)
        vm.addCustomAmount(name = "Cena", amountCents = 40000)
        vm.cobrarParte(30000, 3)
        vm.cobrarParte(0, null)
        assertNull(vm.cartState.value.personasQueFaltan)
    }

    @Test
    fun `si la venta cambia se vuelve a preguntar cuantos son`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount(name = "Cena", amountCents = 40000)
        vm.cobrarParte(30000, 3)
        assertEquals(3, vm.cartState.value.personasQueFaltan)
        vm.addCustomAmount(name = "Postre", amountCents = 5000)
        assertNull(vm.cartState.value.personasQueFaltan)
        val postre = vm.cartState.value.items.last().id
        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = setOf(postre), remainingBalanceCents = 30000)
        assertNull(vm.cartState.value.personasQueFaltan)

        vm.cobrarParte(20000, 2)
        vm.removeItem(vm.cartState.value.items.single().id)
        vm.addCustomAmount(name = "Saldo pendiente", amountCents = 9000)   // un importe nuevo, aunque se llame igual
        assertNull(vm.cartState.value.personasQueFaltan)
    }

    // ── Cuándo se borra ────────────────────────────────────────────────────────

    @Test
    fun `clearCart borra el vinculo — la venta siguiente crea su propia orden`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")

        vm.clearCart()

        assertNull(vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `marcar con null borra el vinculo`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")

        vm.markPendingSplitOrder(null)

        assertNull(vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `un orderId en blanco no crea vinculo`() = runTest {
        val vm = createViewModel()
        vm.clearCart()
        vm.addCustomAmount(name = "Saldo pendiente", amountCents = 5000)

        vm.markPendingSplitOrder("   ")

        assertNull(vm.resolvePendingSplitOrderForCharge())
    }

    // ── BYPRODUCT: quitar los artículos ya cobrados NO rompe la continuidad ─────

    @Test
    fun `quitar del carrito los articulos ya cobrados conserva el vinculo`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco)
        vm.addProduct(refresco.copy(id = "prod-agua", name = "Agua"))
        val pagado = vm.cartState.value.items.first().id
        vm.markPendingSplitOrder("order-parte-1")

        vm.removeItem(pagado)

        assertEquals("order-parte-1", vm.resolvePendingSplitOrderForCharge())
    }

    // ── Sobrevivir a que se recree la Activity (girar la tablet) ───────────────

    /**
     * El cobro abierto queda guardado EN EL VIEWMODEL y leerlo no lo consume.
     *
     * ⚠️ Alcance honesto: esto prueba **la mitad del ViewModel** del arreglo de
     * rotación, no la rotación. Un unit test no tiene Activity que recrear, así
     * que lo que aquí se fija es que el dato vive fuera de la pantalla y aguanta
     * lecturas repetidas — la otra mitad (que `CheckoutScreen` lo lea de aquí y
     * no de un `remember`) se verificó leyendo el código, y girar la tablet de
     * verdad queda para el QA en device.
     */
    @Test
    fun `el cobro abierto vive en el ViewModel y leerlo no lo consume`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")

        vm.resolvePendingSplitOrderForCharge()

        assertEquals("order-parte-1", vm.chargingAgainstOrderId)
        assertEquals("order-parte-1", vm.chargingAgainstOrderId)
    }

    @Test
    fun `marcar el siguiente saldo NO mueve el cobro abierto — el recibo sigue en pantalla`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")
        vm.resolvePendingSplitOrderForCharge()

        // Cobró la parte 2 y quedó saldo: el checkout re-marca mientras la
        // pantalla de recibo sigue abierta. Si esto moviera el valor congelado,
        // `PaymentFlowScreen` reiniciaría su LaunchedEffect y borraría el recibo.
        vm.clearCart()
        vm.addCustomAmount(name = "Saldo pendiente", amountCents = 1000)
        vm.markPendingSplitOrder("order-parte-1")

        assertEquals("order-parte-1", vm.chargingAgainstOrderId)
    }

    @Test
    fun `cerrar el flujo de cobro suelta la orden congelada`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")
        vm.resolvePendingSplitOrderForCharge()

        vm.releaseChargingOrder()

        assertNull(vm.chargingAgainstOrderId)
    }

    /**
     * 🔴 `clearCart()` NO suelta el cobro abierto, y es a propósito: el checkout
     * lo llama DENTRO de `onPaymentCommitted`, con el recibo en pantalla. Si el
     * valor congelado cambiara ahí, `PaymentFlowScreen` reiniciaría su
     * `LaunchedEffect` encima del recibo. Lo que sí muere es el vínculo durable.
     */
    @Test
    fun `clearCart borra el vinculo pero NO suelta el cobro abierto`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")
        vm.resolvePendingSplitOrderForCharge()

        vm.clearCart()

        assertEquals("order-parte-1", vm.chargingAgainstOrderId)
        assertNull(vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `un cobro sin continuidad no deja nada congelado`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")
        vm.resolvePendingSplitOrderForCharge()
        vm.clearCart()

        // Venta nueva: resolver otra vez SIEMPRE reescribe el congelado, así que
        // no puede quedar puesta la orden vieja aunque `clearCart` no lo toque.
        vm.addProduct(refresco)
        vm.resolvePendingSplitOrderForCharge()

        assertNull(vm.chargingAgainstOrderId)
    }

    // ── Los dos caminos que reemplazan el carrito SIN pasar por clearCart ──────

    private val guardado = SavedCart(
        id = "saved-1",
        name = "Mesa 4",
        items = listOf(SavedCartItem(productId = "prod-refresco", name = "Refresco", unitPrice = 3000, quantity = 1)),
    )

    /**
     * P1 DINERO (hz:427d8cf9:D4). Antes esta prueba exigía lo contrario: restaurar reemplazaba el carrito y borraba el vínculo, así que la
     * venta a medio cobrar se quedaba debiendo sin avisar. Sin nada en el carrito sí se restaura, y ahí el vínculo se borra.
     */
    @Test
    fun `P1 restaurar un carrito guardado no reemplaza una venta a medio cobrar`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")

        for (confirmado in listOf(false, true)) {
            assertEquals(Restauracion.BloqueadaPorAbono(VENTA_A_MEDIAS_NO_SE_REEMPLAZA), vm.restoreSavedCart(guardado, confirmado))
        }
        assertEquals(listOf("Saldo pendiente"), vm.cartState.value.items.map { it.name })
        assertEquals("order-parte-1", vm.resolvePendingSplitOrderForCharge())

        vm.vaciar()
        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(guardado))
        assertEquals(listOf("Refresco"), vm.cartState.value.items.map { it.name })
        assertFalse(vm.hayVentaAMedias())
    }

    @Test
    fun `restaurar con el carrito vacio borra un vinculo que se hubiera quedado`() = runTest {
        val vm = createViewModel()
        vm.markPendingSplitOrder("order-parte-1")

        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(guardado))

        assertFalse(vm.hayVentaAMedias())
    }

    /**
     * P1 DINERO (D7, `hz:248b195b:D7`; Codex final r7 #6 de F1). Antes esta prueba exigía lo contrario: si el vendedor
     * guardado ya no existía, la recarga de vendedores vaciaba el carrito y borraba el vínculo. Con una venta a medias eso
     * pierde dinero: la venta A de $100 ya tiene $40, el carrito queda en «Saldo pendiente $60» ligado a A, el gerente quita
     * al vendedor de la lista, la cajera abre el selector, el carrito se vacía y ella vuelve a capturar la compra y la cobra
     * en un folio B: $40 en A + $100 en B por una compra de $100. Ahora la venta a medias sigue con su folio, su saldo y su
     * cliente, y sólo deja de llevar al vendedor que ya no existe (lo mismo que ya hacía al cerrar un cobro).
     */
    @Test
    fun `P1 si quitan al vendedor de una venta a medias, el carrito conserva su folio y su saldo`() = runTest {
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
        every { secureStorage.userId } returns "user-1"
        val vm = createViewModel()
        vm.setSelectedCustomer("cli-1", "Ana Cliente")
        vm.sembrarSaldoPendiente("order-a", cents = 6_000)
        // El vendedor de esta venta; la lista que llega ya no lo trae (lo quitó el gerente).
        vm.selectStaff("staff-fantasma", "Beto")
        val saldo = vm.cartState.value.items
        assertTrue("montaje: venta a medias ligada a A", vm.hayVentaAMedias())
        every { secureStorage.selectedStaffIdForCurrentVenue } returns null
        every { secureStorage.selectedStaffNameForCurrentVenue } returns null

        vm.fetchStaff()
        advanceUntilIdle()

        assertEquals("el «Saldo pendiente» sigue en pantalla", saldo, vm.cartState.value.items)
        assertEquals(6_000, vm.cartState.value.totalCents)
        assertEquals("lo que falta se cobra contra A, no en un folio nuevo", "order-a", vm.resolvePendingSplitOrderForCharge())
        assertEquals("cli-1", vm.selectedCustomer.value?.id)
        assertEquals("sólo cambia el vendedor: quien inició sesión", "user-1", vm.cartState.value.selectedStaffId)
        io.mockk.verify { secureStorage.clearSelectedStaffForCurrentVenue() }
    }

    // ── Membresías capturadas al abrir el cobro ────────────────────────────────

    private val membresia = com.avoqado.pos.articles.data.model.CreditPack(
        id = "pack-10-clases",
        name = "Membresía 10 clases",
        price = 500.0,
    )

    /**
     * 🔴 DINERO. Mismo defecto que el vínculo de orden y a veinte líneas de él:
     * era un `remember` pelón, así que **girar la tablet** con el cobro abierto lo
     * volvía null, se cobraban los $500 y `grantPacks` no se llamaba nunca.
     * Guardado en el ViewModel, la captura sobrevive.
     */
    @Test
    fun `las membresias capturadas sobreviven a recrear la pantalla`() = runTest {
        val vm = createViewModel()
        vm.addCreditPack(membresia)

        vm.capturePendingPackGrant("cliente-1", vm.cartState.value)

        // Leerlo no lo consume: la pantalla recreada lo encuentra igual.
        assertEquals("cliente-1", vm.pendingPackGrant?.customerId)
        assertEquals(listOf("pack-10-clases"), vm.pendingPackGrant?.packIds)
    }

    @Test
    fun `consumir las membresias las entrega UNA vez`() = runTest {
        val vm = createViewModel()
        vm.addCreditPack(membresia)
        vm.capturePendingPackGrant("cliente-1", vm.cartState.value)

        val entregadas = vm.consumePendingPackGrant()

        assertEquals("cliente-1", entregadas?.customerId)
        assertEquals(listOf("pack-10-clases"), entregadas?.packIds)
        // Un segundo commit del mismo cobro no puede otorgarlas de nuevo.
        assertNull(vm.consumePendingPackGrant())
    }

    @Test
    fun `sin cliente no hay membresias que otorgar`() = runTest {
        val vm = createViewModel()
        vm.addCreditPack(membresia)

        vm.capturePendingPackGrant(null, vm.cartState.value)

        assertNull(vm.pendingPackGrant)
    }

    @Test
    fun `un carrito sin membresias no captura nada`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco)

        vm.capturePendingPackGrant("cliente-1", vm.cartState.value)

        assertNull(vm.pendingPackGrant)
    }

    @Test
    fun `capturar de nuevo pisa lo de la venta anterior`() = runTest {
        val vm = createViewModel()
        vm.addCreditPack(membresia)
        vm.capturePendingPackGrant("cliente-1", vm.cartState.value)

        // Venta siguiente: sin membresías. No puede heredar las de la pasada.
        vm.clearCart()
        vm.addProduct(refresco)
        vm.capturePendingPackGrant("cliente-2", vm.cartState.value)

        assertNull(vm.pendingPackGrant)
    }

    /** D4: la línea se cobra por su cantidad, así que se entrega una por pieza. */
    @Test
    fun `dos piezas de la misma membresia se entregan dos veces`() = runTest {
        val vm = createViewModel()
        vm.addCreditPack(membresia)
        val linea = vm.cartState.value.items.single()
        vm.updateQuantity(linea.id, 2)

        vm.capturePendingPackGrant("cliente-1", vm.cartState.value)

        assertEquals(listOf("pack-10-clases", "pack-10-clases"), vm.pendingPackGrant?.packIds)
    }

    @Test
    fun `la linea se queda con la foto que vio el cliente al agregarla`() = runTest {
        val vm = createViewModel()
        vm.addCreditPack(membresia.copy(saleProof = "foto-al-agregar"))

        assertEquals("foto-al-agregar", (vm.cartState.value.items.single().type as com.avoqado.pos.pos.data.model.CartItemType.CreditPack).saleProof)
    }

    @Test
    fun `guardar el carrito guarda la foto del paquete`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addCreditPack(membresia.copy(saleProof = "foto-al-agregar"))
        val guardado = io.mockk.slot<SavedCart>()
        every { savedCartsRepository.saveCart(capture(guardado)) } returns true

        assertTrue(vm.saveCurrentCart("Para luego"))

        assertEquals("foto-al-agregar", guardado.captured.items.single().packSaleProof)
    }

    @Test
    fun `recuperar un carrito guardado conserva la foto del paquete`() = runTest {
        val vm = createViewModel()
        vm.restoreSavedCart(
            SavedCart(id = "copia", name = "Ana", items = listOf(
                SavedCartItem(productId = null, name = "10 clases", unitPrice = 50000, quantity = 1, packId = "pack-10-clases", packSaleProof = "foto-al-agregar"),
            )),
        )

        val tipo = vm.cartState.value.items.single().type as com.avoqado.pos.pos.data.model.CartItemType.CreditPack
        assertEquals("foto-al-agregar", tipo.saleProof)
    }

    /** D679 (Codex android r1 #4): restaurar perdía el subtítulo de la línea del paquete («Ilimitado» o «N créditos»). */
    private fun subtituloTrasGuardarYRecuperar(pack: com.avoqado.pos.articles.data.model.CreditPack): String? {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addCreditPack(pack)
        val guardado = io.mockk.slot<SavedCart>()
        every { savedCartsRepository.saveCart(capture(guardado)) } returns true
        assertTrue(vm.saveCurrentCart("Para luego"))

        val otra = createViewModel()
        otra.restoreSavedCart(guardado.captured)
        return otra.cartState.value.items.single().subtitle
    }

    @Test
    fun `P1 recuperar un carrito guardado conserva Ilimitado en la linea del paquete (D679)`() = runTest {
        val ilimitado = membresia.copy(
            name = "Mensual",
            items = listOf(com.avoqado.pos.articles.data.model.CreditPackItem(id = "i1", productId = "lagree", quantity = 99_999, unlimited = true)),
        )
        assertEquals("Ilimitado", subtituloTrasGuardarYRecuperar(ilimitado))
    }

    @Test
    fun `recuperar un carrito guardado conserva los creditos en la linea de un paquete normal (D679)`() = runTest {
        val normal = membresia.copy(
            items = listOf(com.avoqado.pos.articles.data.model.CreditPackItem(id = "i1", productId = "lagree", quantity = 10)),
        )
        assertEquals("10 créditos", subtituloTrasGuardarYRecuperar(normal))
    }

    @Test
    fun `sin cola, capturar no impide cobrar`() = runTest {
        val vm = createViewModel()
        vm.addCreditPack(membresia)

        assertEquals(true, vm.capturePendingPackGrant("cliente-1", vm.cartState.value))
        assertEquals(vm.cartState.value.identidadDeVenta, vm.pendingPackGrant?.venta)
    }

    // ── El caso feo: mercancía NUEVA a media split ─────────────────────────────

    // Tablero D3 (21-oct, founder «arréglalo de una vez»): antes lo agregado se cobraba como venta NUEVA llevándose el
    // «Saldo pendiente» de la vieja, que seguía debiéndolo. Ahora el cobro no se abre y el vínculo no se rompe.
    @Test
    fun `P1 agregar mercancia a una venta a medias no abre el cobro ni rompe el vinculo`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")

        vm.addProduct(refresco)

        assertTrue(vm.detenerCobroDeVentaCambiada())
        assertEquals(VENTA_A_MEDIAS_CAMBIADA, vm.avisoDeVales.value)
        assertNull("no se cobra contra la orden vieja", vm.resolvePendingSplitOrderForCharge())

        // Quitar lo agregado regresa a la venta: se cobra su saldo contra su orden.
        vm.quitarPorElCajero(vm.cartState.value.items.last().id)
        assertFalse(vm.detenerCobroDeVentaCambiada())
        assertEquals("order-parte-1", vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `P1 subir la cantidad de un articulo que YA estaba tambien detiene el cobro`() = runTest {
        val vm = createViewModel()
        // Parte 2 de un BYPRODUCT: en el carrito quedó el refresco sin cobrar.
        vm.addProduct(refresco)
        vm.markPendingSplitOrder("order-parte-1")

        // 🔴 `addProduct` FUSIONA en la línea que ya existe: mismo id, cantidad 2. Mirar sólo los ids no lo vería.
        vm.addProduct(refresco)

        assertEquals(2, vm.cartState.value.items.first().quantity)
        assertTrue(vm.detenerCobroDeVentaCambiada())
        vm.decrementQuantity(vm.cartState.value.items.first().id)
        assertFalse("bajarla de nuevo deshace el cambio", vm.detenerCobroDeVentaCambiada())
    }

    // Codex iOS código r1 #2 (28-oct): quitar un renglón y llevar otra unidad de uno que ya estaba deja el MISMO total y ningún
    // id nuevo, pero la orden tiene B+C, no B×2: cobrarlo dejaba el recibo y el inventario distintos de lo vendido.
    @Test
    fun `cambiar un renglon por otra unidad de uno que ya estaba con el mismo total tambien detiene el cobro`() = runTest {
        val vm = createViewModel()
        val b = Product(id = "prod-b", name = "B", priceValue = 100.0)
        vm.addProduct(b)
        vm.addProduct(Product(id = "prod-c", name = "C", priceValue = 100.0))
        vm.markPendingSplitOrder("order-parte-1")

        // La cajera ya no puede quitar C (hz:427d8cf9:D4); [removeItem] llega sin ese freno y el cobro sigue siendo la última puerta.
        vm.removeItem(vm.cartState.value.items.last().id)
        vm.addProduct(b)

        assertEquals(1, vm.cartState.value.items.size)
        assertEquals(2, vm.cartState.value.items.first().quantity)
        assertEquals("montaje: vale lo mismo que al marcar el vínculo", 20000, vm.cartState.value.totalCents)
        assertTrue(vm.detenerCobroDeVentaCambiada())
        assertNull("no se cobra contra la orden vieja", vm.resolvePendingSplitOrderForCharge())
    }

    // Codex r9: guardar soltaba el vínculo y restaurar dejaba cobrar el saldo dentro de otra venta; pagar después hacía otra
    // cuenta con el saldo adentro. Una venta a medias no se guarda ni se difiere: primero su saldo.
    @Test
    fun `P1 una venta a medias no se guarda ni se deja para pagar despues`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")
        vm.addProduct(refresco)

        assertFalse(vm.saveCurrentCart("Para luego"))
        assertEquals(ResultadoPagarDespues.Error(VENTA_A_MEDIAS_NO_SE_GUARDA), vm.createPayLaterOrder("cliente-1"))
        assertTrue("la venta sigue en el carrito", vm.hayVentaAMedias())
        assertEquals(2, vm.cartState.value.items.size)
    }

    @Test
    fun `sin venta a medias nada detiene el cobro`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco)

        assertFalse(vm.detenerCobroDeVentaCambiada())
    }

    @Test
    fun `agregar y quitar ANTES de cobrar no rompe nada — el toque accidental se deshace`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-parte-1")

        vm.addProduct(refresco)
        val nuevo = vm.cartState.value.items.last().id
        vm.removeItem(nuevo)

        // El vínculo se valida contra el carrito REAL en el momento de cobrar,
        // no en cada toque: si el producto ya no está, la venta sigue siendo la
        // continuación de la anterior.
        assertEquals("order-parte-1", vm.resolvePendingSplitOrderForCharge())
    }

    // ── El CLIENTE de la venta ──────────────────────────────────────────────────
    //
    // Mismo filo que el id de orden, y por el mismo motivo: `clearCart()` corre A
    // MEDIA VENTA en un split, así que el cliente NO puede soltarse ahí. Se suelta
    // cuando la venta de verdad termina — `aplicarCobroConfirmado` (si cerró) o
    // `finalizarVenta()` (vaciar, guardar, cambio de local, vale, pagar después).
    //
    // Perder al cliente deja un dato FALTANTE; arrastrarlo a la venta siguiente deja
    // uno INCORRECTO: lealtad, CFDI e historial de quien no compró.

    @Test
    fun `clearCart NO suelta al cliente — es lo que lo mantiene vivo entre partes`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco)

        vm.clearCart()

        // 🔴 El día que alguien "arregle" esto soltando al cliente dentro de
        // `clearCart()`, la parte 2 de TODO split de mostrador nace sin cliente.
        // Este test es el que lo caza.
        assertEquals("cust-ana", vm.selectedCustomer.value?.id)
    }

    @Test
    fun `parte 1 de un split deja saldo y CONSERVA al cliente`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco)

        val cobro = vm.aplicarCobroConfirmado(
            splitType = null,
            paidItemIds = emptySet(),
            remainingBalanceCents = 5000,
        )

        assertEquals(CartViewModel.RamaCobro.QUEDA_SALDO, cobro.rama)
        assertFalse(cobro.ventaTerminada)
        assertEquals("cust-ana", vm.selectedCustomer.value?.id)
        assertEquals("Saldo pendiente", vm.cartState.value.items.single().name)
    }

    @Test
    fun `parte 2 cierra la venta y suelta al cliente`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco)
        vm.aplicarCobroConfirmado(splitType = null, paidItemIds = emptySet(), remainingBalanceCents = 5000)

        val cierre = vm.aplicarCobroConfirmado(
            splitType = null,
            paidItemIds = emptySet(),
            remainingBalanceCents = 0,
        )

        assertEquals(CartViewModel.RamaCobro.PAGO_COMPLETO, cierre.rama)
        assertTrue(cierre.ventaTerminada)
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `un carrito que queda vacio CON saldo pendiente NO cierra la venta`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco)
        vm.addProduct(refresco.copy(id = "prod-agua", name = "Agua"))
        val todos = vm.cartState.value.items.map { it.id }.toSet()

        // El otro brazo de la condición: quitar renglones vació el carrito, pero el
        // server dice que todavía se debe dinero. Es el caso del combo, que borra
        // varias líneas de golpe. Cerrar aquí soltaría al cliente a media venta.
        val cobro = vm.aplicarCobroConfirmado(
            splitType = "BYPRODUCT",
            paidItemIds = todos,
            remainingBalanceCents = 2500,
        )

        // D10 (Codex r1 #1): la deuda queda representada para poder cobrarla, en la misma venta.
        assertEquals(listOf("Saldo pendiente"), vm.cartState.value.items.map { it.name })
        assertEquals(2500, vm.cartState.value.totalCents)
        assertFalse(cobro.ventaTerminada)
        assertEquals("cust-ana", vm.selectedCustomer.value?.id)
    }

    @Test
    fun `D10 por producto con descuento fijo, sin saldo del servidor, el carrito ensena lo que de verdad falta`() = runTest {
        // Codex D10 r1 #1: $100 + $100 con $20 fijos; se paga A por $90 (su parte). Quitarlo deja B con los $20 enteros ($80),
        // pero lo que falta son $90. Aunque la parte se haya guardado sin red, el carrito enseña $90.
        val vm = createViewModel()
        vm.addProduct(refresco.copy(id = "prod-a", name = "A", priceValue = 100.0))
        vm.addProduct(refresco.copy(id = "prod-b", name = "B", priceValue = 100.0))
        val a = vm.cartState.value.items.first { it.name == "A" }.id

        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = setOf(a), remainingBalanceCents = 9000)

        assertEquals(9000, vm.cartState.value.totalCents)
    }

    // D7 (27-oct, Codex fase 1 r1 #1): tras una parte por producto, si el SERVIDOR confirma un saldo distinto de lo que valen
    // los renglones que quedan (otra caja abonó, la terminal quitó un descuento), el carrito enseña ESE saldo, en la misma venta.
    @Test
    fun `D7 por producto con saldo confirmado distinto de lo que queda, el carrito ensena el saldo real`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco.copy(id = "prod-a", name = "A", priceValue = 100.0))
        vm.addProduct(refresco.copy(id = "prod-b", name = "B", priceValue = 100.0))
        val a = vm.cartState.value.items.first { it.name == "A" }.id

        val cobro = vm.aplicarCobroConfirmado(
            splitType = "BYPRODUCT", paidItemIds = setOf(a), remainingBalanceCents = 12000, saldoDelServidor = true,
        )

        assertEquals(12000, vm.cartState.value.totalCents)
        assertEquals(listOf("Saldo pendiente"), vm.cartState.value.items.map { it.name })
        assertFalse(cobro.ventaTerminada)
    }

    @Test
    fun `D7 por producto con carrito vacio y saldo confirmado, queda el saldo para cobrarlo`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco.copy(id = "prod-a", name = "A", priceValue = 100.0))
        val a = vm.cartState.value.items.single().id

        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = setOf(a), remainingBalanceCents = 2000, saldoDelServidor = true)

        assertEquals(2000, vm.cartState.value.totalCents)
    }

    @Test
    fun `D7 por producto con saldo confirmado igual a lo que queda, los renglones siguen`() = runTest {
        val vm = createViewModel()
        vm.addProduct(refresco.copy(id = "prod-a", name = "A", priceValue = 100.0))
        vm.addProduct(refresco.copy(id = "prod-b", name = "B", priceValue = 100.0))
        val a = vm.cartState.value.items.first { it.name == "A" }.id

        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = setOf(a), remainingBalanceCents = 10000, saldoDelServidor = true)

        assertEquals(listOf("B"), vm.cartState.value.items.map { it.name })
    }

    @Test
    fun `P1 por producto con premio - la parte 2 descuenta lo que el servidor CONFIRMO, no un estimado nuevo`() = runTest {
        // Hallazgo P1 de Codex (27-sep): tras pagar una parte, el carrito volvía a estimar el
        // premio sobre lo que quedaba. El premio ya se canjeó (o no) sobre la ORDEN entera.
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco.copy(id = "prod-a", name = "A", priceValue = 100.0))
        vm.addProduct(refresco.copy(id = "prod-b", name = "B", priceValue = 100.0))
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Premio", "PERCENTAGE", 10.0))
        val lineaA = vm.cartState.value.items.first { it.name == "A" }.id

        // El servidor aplicó el 10% sobre $200 = $20. Queda B ($100) con $20 de premio: $80.
        vm.aplicarCobroConfirmado(
            splitType = "BYPRODUCT",
            paidItemIds = setOf(lineaA),
            remainingBalanceCents = 8000,
            premioConfirmadoCents = 2000,
        )

        assertEquals(8000, vm.cartState.value.totalCents)
    }

    @Test
    fun `P1 por producto con premio RECHAZADO - la parte 2 cobra el precio completo`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco.copy(id = "prod-a", name = "A", priceValue = 100.0))
        vm.addProduct(refresco.copy(id = "prod-b", name = "B", priceValue = 100.0))
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Premio", "FIXED_AMOUNT", 30.0))
        val lineaA = vm.cartState.value.items.first { it.name == "A" }.id

        vm.aplicarCobroConfirmado(
            splitType = "BYPRODUCT",
            paidItemIds = setOf(lineaA),
            remainingBalanceCents = 10000,
            premioConfirmadoCents = 0,
        )

        assertNull(vm.cartState.value.pendingStampReward)
        assertEquals(10000, vm.cartState.value.totalCents)
    }

    @Test
    fun `P1 con una venta a medio cobrar el premio ya no se cambia ni se quita`() = runTest {
        // Hallazgo P1 de Codex (ronda 2): re-escanear y elegir otro premio bajaba la parte 2 sin
        // canjearlo — la parte 2 cobra contra la orden existente, que ya decidió su premio.
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco.copy(id = "prod-b", name = "B", priceValue = 100.0))
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Premio", "FIXED_AMOUNT", 20.0))
        vm.markPendingSplitOrder("orden-1")

        assertFalse(vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw2", "Otro", "FIXED_AMOUNT", 50.0)))
        assertFalse(vm.setPendingStampReward(null))
        assertEquals("rw1", vm.cartState.value.pendingStampRewardId)
        assertFalse(vm.puedeCambiarPremio())
    }

    @Test
    fun `P1 por producto, si el servidor dice que ya no se debe nada, la venta se cierra aunque queden renglones`() = runTest {
        // A $100 + B $100 con premio de $150: pagar A liquida la orden ($50). B ya es parte de esa
        // orden pagada; dejarlo en el carrito permitía cobrarlo otra vez (hallazgo P1 de Codex).
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco.copy(id = "prod-a", name = "A", priceValue = 100.0))
        vm.addProduct(refresco.copy(id = "prod-b", name = "B", priceValue = 100.0))
        val lineaA = vm.cartState.value.items.first { it.name == "A" }.id

        val cobro = vm.aplicarCobroConfirmado(
            splitType = "BYPRODUCT",
            paidItemIds = setOf(lineaA),
            remainingBalanceCents = 0,
        )

        assertTrue(vm.cartState.value.isEmpty)
        assertTrue(cobro.ventaTerminada)
    }

    @Test
    fun `guardar el carrito suelta al cliente — se fue con el carrito guardado`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco)

        assertTrue(vm.saveCurrentCart("Para llevar"))

        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `cobro POR PRODUCTO que vacia el carrito cierra la venta y suelta al cliente`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco)
        vm.addProduct(refresco.copy(id = "prod-agua", name = "Agua"))
        val todos = vm.cartState.value.items.map { it.id }.toSet()

        val cobro = vm.aplicarCobroConfirmado(
            splitType = "BYPRODUCT",
            paidItemIds = todos,
            remainingBalanceCents = 0,
        )

        // 🔴 Cae en la rama de PRODUCTO, no en la de pago completo: el `when` evalúa
        // BYPRODUCT primero, aunque el saldo sea 0. Soltar al cliente sólo en "pago
        // completo" dejaba a Ana pegada en CUALQUIER venta cobrada por producto que
        // vaciara el carrito —incluida la primera y única— y la orden siguiente,
        // de otro cliente, nacía con el id de Ana.
        assertEquals(CartViewModel.RamaCobro.RENGLONES_PAGADOS, cobro.rama)
        assertTrue(cobro.ventaTerminada)
        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `cobro por producto que deja renglones NO suelta al cliente`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco)
        vm.addProduct(refresco.copy(id = "prod-agua", name = "Agua"))
        val primero = vm.cartState.value.items.first().id

        val cobro = vm.aplicarCobroConfirmado(
            splitType = "BYPRODUCT",
            paidItemIds = setOf(primero),
            remainingBalanceCents = 3000,
        )

        assertEquals(CartViewModel.RamaCobro.RENGLONES_PAGADOS, cobro.rama)
        assertFalse(cobro.ventaTerminada)
        assertEquals("cust-ana", vm.selectedCustomer.value?.id)
    }

    @Test
    fun `finalizarVenta vacia el carrito Y suelta al cliente`() = runTest {
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")
        vm.addProduct(refresco)

        vm.finalizarVenta()

        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `cambiar de local suelta al cliente — su id es de OTRO negocio`() = runTest {
        val cambiosDeLocal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { authRepository.venueSwitched } returns cambiosDeLocal
        val vm = createViewModel()
        vm.setSelectedCustomer("cust-ana", "Ana")

        cambiosDeLocal.emit(Unit)
        advanceUntilIdle()

        // 🔴 Lo más grave de la familia: sin esto la primera orden del local B nace
        // con un `customerId` del local A — un id de otro tenant dentro de la orden.
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `restaurar un carrito guardado recupera al cliente aunque no sepa su nombre`() = runTest {
        val vm = createViewModel()

        vm.restoreSavedCart(
            SavedCart(id = "saved-9", name = "Para llevar", items = emptyList(), attachedCustomerId = "cust-ana"),
        )

        assertEquals("cust-ana", vm.selectedCustomer.value?.id)
        // NO "Agregar cliente": el carrito guardado sólo persiste el id, así que el
        // encabezado cae a "Cliente" en vez de decir que no hay nadie mientras la
        // venta sí lo lleva.
        assertEquals("Cliente", vm.selectedCustomer.value?.name)
    }
    @Test fun marcaAntesDelPostYSoloLaLimpiaRespuestaDeSuLlave() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount("Venta", 10000)
        val id = vm.cartState.value.identidadDeVenta
        vm.marcarCreacionIncierta("otra-venta", "ajena")
        assertNull(vm.cartState.value.creacionIncierta)
        vm.marcarCreacionIncierta(id, "propia")
        assertEquals("propia", vm.cartState.value.creacionIncierta)
        vm.limpiarCreacionIncierta("ajena")
        assertEquals("propia", vm.cartState.value.creacionIncierta)
        vm.limpiarCreacionIncierta("propia")
        assertNull(vm.cartState.value.creacionIncierta)
    }

    @Test fun parcialConservaIdentidadT4YOrigenGuardado() = runTest {
        val vm = createViewModel()
        vm.restoreSavedCart(SavedCart(id = "copia", name = "Venta", items = listOf(SavedCartItem(productId = null, name = "Venta", unitPrice = 10000, quantity = 1))))
        val id = vm.cartState.value.identidadDeVenta
        vm.marcarCreacionIncierta(id, "creacion")
        vm.aplicarCobroConfirmado(null, emptySet(), 4000)
        assertEquals(id, vm.cartState.value.identidadDeVenta)
        assertEquals("creacion", vm.cartState.value.creacionIncierta)
        assertTrue(vm.cartState.value.vinoDeCarritoGuardado)
        assertNull(vm.cartState.value.carritoGuardadoId)
        vm.finalizarVenta()
        assertFalse(vm.cartState.value.vinoDeCarritoGuardado)
        assertNull(vm.cartState.value.creacionIncierta)
    }

    @Test fun unionPorProductoConservaOrigenGuardadoYT6() = runTest {
        val vm = createViewModel()
        vm.restoreSavedCart(SavedCart(id = "guardado", name = "Venta", items = listOf(
            SavedCartItem(productId = "p1", name = "Articulo A", unitPrice = 10000, quantity = 1),
            SavedCartItem(productId = "p2", name = "Articulo B", unitPrice = 10000, quantity = 1),
        )))
        vm.applyOrderDiscount(Discount(id = "d", name = "Cuenta", value = 20.0, type = "FIXED"))
        val identidad = vm.cartState.value.identidadDeVenta
        assertEquals(18000, vm.cartState.value.totalCents)
        vm.aplicarCobroConfirmado("BYPRODUCT", setOf(vm.cartState.value.items.first().id), 9000)
        val cart = vm.cartState.value
        assertEquals(9000, cart.totalCents)
        assertEquals("Saldo pendiente", cart.items.single().name)
        assertEquals(identidad, cart.identidadDeVenta)
        assertTrue(cart.vinoDeCarritoGuardado)
        val fila = com.avoqado.pos.giftcards.domain.estadoDeLaVenta(
            com.avoqado.pos.giftcards.data.EstadoDeAjustes.Disponible(
                com.avoqado.pos.giftcards.data.AjustesDeTarjetas(true, emptyList(), 1.0, 1000.0,
                    sale = com.avoqado.pos.giftcards.data.VentaPermitida(true))),
            true, true, false, false, false, true, false, cart.creacionIncierta != null,
            cart.vinoDeCarritoGuardado, false, false, false, true, false,
        )
        assertEquals(com.avoqado.pos.giftcards.domain.FilaDeLaCaja.T6, fila.fila)
        assertFalse(fila.habilitada)
    }

    @Test fun unionPorProductoConservaCreacionIncierta() = runTest {
        val vm = createViewModel()
        vm.restoreSavedCart(SavedCart(id = "guardado", name = "Venta", items = listOf(
            SavedCartItem(productId = "p1", name = "Articulo A", unitPrice = 10000, quantity = 1),
            SavedCartItem(productId = "p2", name = "Articulo B", unitPrice = 10000, quantity = 1),
        )))
        vm.applyOrderDiscount(Discount(id = "d", name = "Cuenta", value = 20.0, type = "FIXED"))
        vm.marcarCreacionIncierta(vm.cartState.value.identidadDeVenta, "creacion")
        vm.aplicarCobroConfirmado("BYPRODUCT", setOf(vm.cartState.value.items.first().id), 9000)
        assertEquals(9000, vm.cartState.value.totalCents)
        assertEquals("creacion", vm.cartState.value.creacionIncierta)
        assertTrue(vm.cartState.value.vinoDeCarritoGuardado)
    }

    @Test fun restaurarFotoSoloVacioConIdentidadNuevaSinVinculo() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount("Venta", 10000)
        vm.setSelectedCustomer("cliente", "Nombre")
        val id = vm.cartState.value.identidadDeVenta
        val foto = vm.fotoDeLaVenta()
        assertEquals(10000, foto.aCartState().totalCents)
        assertFalse(vm.restaurarFoto(foto))
        vm.clearCart()
        vm.markPendingSplitOrder("vieja")
        assertTrue(vm.restaurarFoto(foto))
        assertEquals(10000, vm.cartState.value.totalCents)
        assertTrue(vm.cartState.value.identidadDeVenta != id)
        assertNull(vm.resolvePendingSplitOrderForCharge())
        assertEquals("cliente", vm.selectedCustomer.value?.id)
    }

    // «Pagar después» de develop (27-oct) ya no borra la copia ni crea la cuenta desde el carrito: la venta sale del carrito antes
    // de mandarse. La marca de creación incierta (con premio) y el freno de la entrega viven en PagarDespuesCarritoTest («tarjetas - …»).

    @Test fun entregaSinConfirmarNoSeVaciaNiSeGuardaNiPagaDespues() = runTest {
        val vm = createViewModel(); vm.addCustomAmount("Venta", 10000)
        val antes = vm.cartState.value
        val fila = com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta(tipo="GIFT_CARD_REDEEM",llave="entrega",
            venueId="venue-1",creadaEn=1,cuerpo="",nuevaCuenta=true,porRecuperar=true,foto="{}")
        val raw = com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.reservarEntrega(
            com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.agregar(null,fila),"entrega")
        assertNotNull(raw)
        every { secureStorage.giftCardRequestsJson } returns raw
        vm.clearCart()
        assertEquals("No debe vaciar una entrega pendiente", antes, vm.cartState.value)
        assertFalse(vm.saveCurrentCart())
        assertTrue(vm.createPayLaterOrder("cliente") is ResultadoPagarDespues.Error)
        assertEquals(antes,vm.cartState.value)
    }

    @Test fun entregaSinConfirmarNoSueltaElCliente() = runTest {
        val vm = createViewModel(); vm.addCustomAmount("Venta",10000); vm.setSelectedCustomer("cliente","Ana")
        val antes = vm.selectedCustomer.value
        val fila = com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta(tipo="GIFT_CARD_REDEEM",llave="entrega",
            venueId="venue-1",creadaEn=1,cuerpo="",nuevaCuenta=true,porRecuperar=true,foto="{}")
        val raw=com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.reservarEntrega(
            com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.agregar(null,fila),"entrega")
        every { secureStorage.giftCardRequestsJson } returns raw
        vm.finalizarVenta()
        assertEquals("Una salida bloqueada conserva también al cliente",antes,vm.selectedCustomer.value)
    }

    // ── hz:427d8cf9:D1: con una parte cobrada, el descuento ya no se mueve ───────────────────────

    private fun diezPorCiento(id: String = "manual_1") =
        Discount(id = id, name = "10 %", value = 10.0, type = "PERCENTAGE", scope = "ORDER")

    /** Una parte «Por producto» ya cobrada: quedan una Torta de $100 y un Refresco de $30 contra la orden. */
    private fun CartViewModel.sembrarParteConProductos(descuento: Discount? = null) {
        addProduct(Product(id = "prod-torta", name = "Torta", priceValue = 100.0))
        addProduct(refresco)
        descuento?.let { applyOrderDiscount(it) }
        markPendingSplitOrder("order-1")
    }

    private fun CartViewModel.renglon(nombre: String) = cartState.value.items.single { it.name == nombre }

    @Test
    fun `P1 con una parte cobrada un descuento nuevo no baja lo que se cobra y se dice por que`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-1", cents = 20_000)

        vm.applyOrderDiscount(diezPorCiento())

        assertEquals("la orden sigue debiendo 200: cobrar 180 dejaba 20 pendientes", 20_000, vm.cartState.value.totalCents)
        assertNull(vm.cartState.value.orderDiscount)
        assertEquals(PRECIO_CON_PARTE_COBRADA, vm.avisoDeDescuento.value)
        assertEquals("el saldo se sigue cobrando", "order-1", vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `P1 con una parte cobrada el descuento de la venta tampoco se quita ni se cambia por otro`() = runTest {
        val vm = createViewModel()
        vm.sembrarParteConProductos(descuento = diezPorCiento("m-10"))
        val antes = vm.cartState.value.totalCents

        vm.applyOrderDiscount(null)
        vm.applyOrderDiscount(diezPorCiento("otro").copy(value = 50.0))

        assertEquals("m-10", vm.cartState.value.orderDiscount?.id)
        assertEquals(antes, vm.cartState.value.totalCents)
        assertEquals("order-1", vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `P1 con una parte cobrada un producto que falta no se regala ni baja de precio`() = runTest {
        val vm = createViewModel()
        vm.sembrarParteConProductos()
        val torta = vm.renglon("Torta").id

        vm.updateItemCortesia(torta, isCortesia = true, reason = "Demora")
        assertEquals("cortesía desde la ficha", 13_000, vm.cartState.value.totalCents)
        vm.markItemAsCortesia(torta, "Demora")
        assertEquals("cortesía desde el atajo", 13_000, vm.cartState.value.totalCents)
        vm.updateItemPriceAdjustment(torta, 5_000)
        assertEquals("precio a mano", 13_000, vm.cartState.value.totalCents)
        assertEquals(PRECIO_CON_PARTE_COBRADA, vm.avisoDeDescuento.value)
    }

    @Test
    fun `con una parte cobrada guardar la ficha de un producto sin cambiar su precio no avisa`() = runTest {
        val vm = createViewModel()
        vm.sembrarParteConProductos()
        val torta = vm.renglon("Torta").id

        vm.updateItemCortesia(torta, isCortesia = false, reason = null)
        vm.updateItemPriceAdjustment(torta, null)
        vm.updateItemNote(torta, "sin cebolla")

        assertNull(vm.avisoDeDescuento.value)
        assertEquals("sin cebolla", vm.renglon("Torta").itemNote)
        assertEquals("order-1", vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `al terminar esa venta la siguiente si acepta descuento`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-1", cents = 20_000)
        vm.applyOrderDiscount(diezPorCiento())
        vm.aplicarCobroConfirmado(splitType = "CUSTOMAMOUNT", paidItemIds = emptySet(), remainingBalanceCents = 0)

        vm.addCustomAmount("Otro importe", 10_000)
        vm.applyOrderDiscount(diezPorCiento())

        assertEquals(9_000, vm.cartState.value.totalCents)
    }

    /** La última puerta: un camino que se olvide de preguntar no llega a cobrar de menos. */
    @Test
    fun `P1 un descuento que se colo por otro camino detiene el cobro`() = runTest {
        val vm = createViewModel()
        vm.sembrarParteConProductos()
        val estado = CartViewModel::class.java.getDeclaredField("_cartState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val carrito = estado.get(vm) as MutableStateFlow<CartState>
        val original = carrito.value

        carrito.value = original.copy(orderDiscount = diezPorCiento())
        assertTrue("descuento de la cuenta", vm.detenerCobroDeVentaCambiada())
        carrito.value = original.copy(items = original.items.map { if (it.name == "Torta") it.copy(isCortesia = true) else it })
        assertTrue("cortesía de un producto", vm.detenerCobroDeVentaCambiada())
        assertNull(vm.resolvePendingSplitOrderForCharge())
        carrito.value = original
        assertFalse(vm.detenerCobroDeVentaCambiada())
    }

    // ── hz:427d8cf9:D3: pagar TODO «Por producto» deja una venta nueva, como cualquier otro cierre ─

    /** Torta de $100 y Refresco de $30, sin nada cobrado todavía. */
    private fun CartViewModel.sembrarTortaYRefresco() {
        addProduct(Product(id = "prod-torta", name = "Torta", priceValue = 100.0))
        addProduct(refresco)
    }

    private fun CartViewModel.pagarTodoPorProducto(saldo: Int = 0) = aplicarCobroConfirmado(
        splitType = "BYPRODUCT",
        paidItemIds = cartState.value.items.map { it.id }.toSet(),
        remainingBalanceCents = saldo,
    )

    @Test
    fun `P1 pagar todo por producto no le deja el descuento a la venta siguiente`() = runTest {
        val descuentos = listOf(
            diezPorCiento("manual_1"),
            diezPorCiento("del-catalogo"),
            diezPorCiento("de-cupon").copy(couponCode = "DIEZ"),
        )
        for (descuento in descuentos) {
            val vm = createViewModel()
            vm.sembrarTortaYRefresco()
            vm.applyOrderDiscount(descuento, com.avoqado.pos.pos.domain.MotivoElegido.de("Cliente frecuente", "vecina"))
            assertEquals("montaje ${descuento.id}", 11_700, vm.cartState.value.totalCents)

            val cobro = vm.pagarTodoPorProducto()

            assertEquals(CartViewModel.RamaCobro.RENGLONES_PAGADOS, cobro.rama)
            assertTrue(cobro.ventaTerminada)
            assertNull("${descuento.id} se quedó pegado", vm.cartState.value.orderDiscount)
            assertNull(vm.cartState.value.orderDiscountReason)
            assertNull(vm.cartState.value.orderDiscountReasonComment)
            vm.addProduct(Product(id = "prod-torta", name = "Torta", priceValue = 100.0))
            assertEquals("la venta siguiente cobra el precio lleno", 10_000, vm.cartState.value.totalCents)
        }
    }

    /** Con la marca pegada, la máquina de efectivo rechaza la venta siguiente (`motivoSinMaquina`). */
    @Test
    fun `P1 pagar todo por producto con tarjeta no marca la venta siguiente`() = runTest {
        val vm = createViewModel()
        vm.sembrarTortaYRefresco()
        val pagada = vm.cartState.value.identidadDeVenta
        vm.marcarIntentoConTarjeta(pagada)

        vm.pagarTodoPorProducto()

        assertFalse(vm.cartState.value.intentoConTarjeta)
        assertTrue("es otra venta", vm.cartState.value.identidadDeVenta != pagada)
        assertNull(vm.cartState.value.llaveDeLaMaquina)
    }

    @Test
    fun `P1 pagar todo por producto un carrito guardado no le deja nada a la venta siguiente`() = runTest {
        val vm = createViewModel()
        vm.restoreSavedCart(SavedCart(
            id = "guardado", name = "Venta", orderNote = "sin cebolla", llavePagarDespues = "llave-1",
            items = listOf(
                SavedCartItem(productId = "p1", name = "Articulo A", unitPrice = 10000, quantity = 1),
                SavedCartItem(productId = "p2", name = "Articulo B", unitPrice = 10000, quantity = 1),
            ),
        ))

        vm.pagarTodoPorProducto()

        val siguiente = vm.cartState.value
        assertNull(siguiente.orderNote)
        assertNull("«Pagar después» usaría la llave de la venta pagada", siguiente.llavePagarDespues)
        assertFalse(siguiente.vinoDeCarritoGuardado)
        assertTrue("nació en esta caja: la máquina de efectivo la acepta", siguiente.nacioEnEstaCaja)
        assertNull(siguiente.llaveDeLaMaquina)
    }

    // Los vecinos: lo que ese cierre NO debe tocar.

    @Test
    fun `pagar por producto solo una parte conserva el descuento de lo que falta`() = runTest {
        val vm = createViewModel()
        vm.sembrarTortaYRefresco()
        vm.applyOrderDiscount(diezPorCiento())
        val venta = vm.cartState.value.identidadDeVenta

        val cobro = vm.aplicarCobroConfirmado(
            splitType = "BYPRODUCT", paidItemIds = setOf(vm.renglon("Torta").id), remainingBalanceCents = 2_700,
        )

        assertFalse(cobro.ventaTerminada)
        assertEquals("manual_1", vm.cartState.value.orderDiscount?.id)
        assertEquals("Refresco", vm.cartState.value.items.single().name)
        assertEquals(2_700, vm.cartState.value.totalCents)
        assertEquals(venta, vm.cartState.value.identidadDeVenta)
    }

    @Test
    fun `pagar todos los renglones y quedar a deber ensena el saldo exacto en la misma venta`() = runTest {
        val vm = createViewModel()
        vm.sembrarTortaYRefresco()
        vm.applyOrderDiscount(diezPorCiento())
        val venta = vm.cartState.value.identidadDeVenta
        vm.marcarIntentoConTarjeta(venta)

        val cobro = vm.pagarTodoPorProducto(saldo = 1_500)

        assertFalse(cobro.ventaTerminada)
        assertEquals("Saldo pendiente", vm.cartState.value.items.single().name)
        assertEquals(1_500, vm.cartState.value.totalCents)
        assertEquals(venta, vm.cartState.value.identidadDeVenta)
        assertTrue("la misma venta ya probó tarjeta", vm.cartState.value.intentoConTarjeta)
    }

    @Test
    fun `una venta con vales de area pagada por producto tambien deja una venta nueva`() = runTest {
        val vm = createViewModel()
        val estado = CartViewModel::class.java.getDeclaredField("_cartState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val carrito = estado.get(vm) as MutableStateFlow<CartState>
        vm.sembrarTortaYRefresco()
        carrito.value = carrito.value.copy(items = carrito.value.items.map { it.copy(areaTicketId = "vale-1", locked = true) })
        val pagada = vm.cartState.value.identidadDeVenta

        val cobro = vm.pagarTodoPorProducto()

        assertTrue(cobro.ventaTerminada)
        assertTrue(vm.cartState.value.isEmpty)
        assertTrue(vm.cartState.value.identidadDeVenta != pagada)
    }

    // ── hz:427d8cf9:D4: lo que falta por cobrar no se quita, no se baja ni se reemplaza ──────────

    /** Lo que ve la cajera: el aviso, y la venta tal cual, que se sigue cobrando contra su orden. */
    private fun CartViewModel.assertNoSeQuito(antes: CartState, como: String) {
        assertEquals("«$como» cambió la venta", antes, cartState.value)
        assertEquals("«$como» no avisó", LO_QUE_FALTA_NO_SE_QUITA, avisoDeVales.value)
        assertEquals("order-1", resolvePendingSplitOrderForCharge())
        consumeAvisoDeVales()
    }

    @Test
    fun `P1 lo que falta por cobrar no se quita por ningun camino de la cajera y se dice por que`() = runTest {
        val caminos: List<Pair<String, (CartViewModel, String) -> Unit>> = listOf(
            "Quitar producto" to { vm, id -> vm.quitarPorElCajero(id) },
            "Cancelar productos" to { vm, id -> vm.quitarMarcados(setOf(id)) },
            "cantidad a cero" to { vm, id -> vm.updateQuantity(id, 0) },
            "menos uno" to { vm, id -> vm.decrementQuantity(id) },
        )
        for ((como, quitar) in caminos) {
            val saldo = createViewModel().apply { sembrarSaldoPendiente("order-1", cents = 17_010) }
            val productos = createViewModel().apply { sembrarParteConProductos() }
            for (vm in listOf(saldo, productos)) {
                val antes = vm.cartState.value
                quitar(vm, antes.items.first().id)
                vm.assertNoSeQuito(antes, como)
            }
        }
        assertEquals("Venta a medio cobrar", tituloDelAviso(LO_QUE_FALTA_NO_SE_QUITA))
    }

    @Test
    fun `P1 la cantidad de lo que falta no baja, y lo agregado encima si, hasta donde estaba`() = runTest {
        val vm = createViewModel()
        repeat(2) { vm.addProduct(refresco) }
        vm.markPendingSplitOrder("order-1")
        val antes = vm.cartState.value
        val id = antes.items.single().id

        vm.decrementQuantity(id)
        vm.assertNoSeQuito(antes, "menos uno")
        vm.updateQuantity(id, 1)
        vm.assertNoSeQuito(antes, "cantidad tecleada")

        vm.updateQuantity(id, 5)
        vm.decrementQuantity(id)
        assertEquals(4, vm.cartState.value.items.single().quantity)
        assertFalse("de 4 no se va a 1", vm.quitarPorElCajero(id))
        vm.consumeAvisoDeVales()
        vm.updateQuantity(id, 2)
        assertEquals(2, vm.cartState.value.items.single().quantity)
        assertNull(vm.avisoDeVales.value)
        assertEquals("order-1", vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `Cancelar productos quita lo agregado y deja lo que falta por cobrar`() = runTest {
        val vm = createViewModel()
        vm.sembrarSaldoPendiente("order-1")
        vm.addProduct(refresco)

        vm.quitarMarcados(vm.cartState.value.items.map { it.id }.toSet())

        assertEquals(listOf("Saldo pendiente"), vm.cartState.value.items.map { it.name })
        assertEquals("order-1", vm.resolvePendingSplitOrderForCharge())
    }

    @Test
    fun `cobrar por producto hasta terminar no se frena y la venta siguiente se edita libre`() = runTest {
        val vm = createViewModel()
        vm.addProduct(Product(id = "prod-torta", name = "Torta", priceValue = 100.0))
        vm.addProduct(refresco)

        val primera = vm.aplicarCobroConfirmado("BYPRODUCT", setOf(vm.renglon("Torta").id), remainingBalanceCents = 3_000, saldoDelServidor = true)
        vm.markPendingSplitOrder("order-1")
        assertFalse(primera.ventaTerminada)
        assertEquals(listOf("Refresco"), vm.cartState.value.items.map { it.name })

        val segunda = vm.aplicarCobroConfirmado("BYPRODUCT", setOf(vm.renglon("Refresco").id), remainingBalanceCents = 0, saldoDelServidor = true)
        vm.markPendingSplitOrder(null)
        assertTrue(segunda.ventaTerminada)
        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.avisoDeVales.value)

        vm.addProduct(refresco)
        assertTrue(vm.quitarPorElCajero(vm.renglon("Refresco").id))
        assertTrue(vm.cartState.value.isEmpty)
    }

    @Test
    fun `Vaciar sigue siendo la salida, dice cuanto falta y la venta siguiente no hereda nada`() = runTest {
        val vm = createViewModel()
        assertNull("una venta nueva no debe nada", vm.faltaPorCobrarCents())
        vm.sembrarSaldoPendiente("order-1", cents = 17_010)
        vm.addProduct(refresco)
        assertEquals("lo agregado no es parte de lo que falta", 17_010, vm.faltaPorCobrarCents())

        vm.vaciar()

        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.faltaPorCobrarCents())
        vm.addProduct(refresco)
        assertFalse(vm.detenerCobroDeVentaCambiada())
        assertTrue(vm.quitarPorElCajero(vm.renglon("Refresco").id))
    }
}
