package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.customerdisplay.CustomerContent
import com.avoqado.pos.giftcards.domain.aFoto
import com.avoqado.pos.loyalty.data.ParteDelPremio
import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.DescuentoVigente
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.TotalCambiado
import com.avoqado.pos.pos.data.model.TotalCambiadoDelCobro
import com.avoqado.pos.pos.data.model.totalQueVioElCliente
import com.avoqado.pos.referrals.domain.usecase.CaptureReferralUseCase
import com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * 🔴 DINERO — D7 (hz:ca384958:D7) v14: el CARRITO toma la corrección del 409 `ORDER_TOTAL_CHANGED` al cerrarse el cobro. Corrige lo
 * que el SERVIDOR dijo que cambió (precios, también de extras, y descuentos de renglón), recalcula la cuenta en % sola, NO toca el
 * premio y queda revisado: sus cobros siguientes salen como hoy, sin el total.
 *
 * Venta base: café $45 + pan $60 con «Pan del día» −$10 y un premio fijo de $45 ⇒ $50.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TotalCambiadoEnElCarritoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val cat = "2026-12-06T10:00:00.000Z"
    private val cafe = CartItem(id = "l-cafe", type = CartItemType.ProductItem("p-cafe"), name = "Café", unitPrice = 4500, catalogAt = cat)
    private val pan = CartItem(
        id = "l-pan", type = CartItemType.ProductItem("p-pan"), name = "Pan", unitPrice = 6000, catalogAt = cat,
        itemDiscountId = "d-pan", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 10.0, itemDiscountName = "Pan del día",
    )
    private val premio = PremioPorAplicar(id = "rw1", etiqueta = "Café gratis", tipo = "FIXED_AMOUNT", valor = 45.0)
    private val diezPorCiento = Discount(id = "d10", name = "Diez", value = 10.0, type = "PERCENTAGE", scope = "ORDER")
    private val base = CartState(items = listOf(cafe, pan), pendingStampReward = premio)

    private fun total(
        descuentos: List<DescuentoVigente> = listOf(DescuentoVigente("d-pan", "Pan del día", "FIXED_AMOUNT", 20.0, null)),
        premioAplicado: Boolean = true,
        cambios: List<CambioDePrecio> = emptyList(),
    ) = TotalCambiado(
        premioAplicado = premioAplicado, premioCents = if (premioAplicado) 4500 else null,
        motivoDelPremio = if (premioAplicado) null else "Este premio ya venció.", descuentos = descuentos, cambiosDePrecio = cambios,
    )

    /** El carrito con [venta] y el cobro abierto (como lo deja «Cobrar»). */
    private fun conElCobroAbierto(venta: CartState = base): CartViewModel = carrito().apply {
        assertTrue(restaurarFoto(venta.aFoto(null)))
        abrirCobro()
    }

    /** La identidad de la venta en el carrito (la foto restaurada estrena la suya): la que lleva la corrección del cobro. */
    private val CartViewModel.venta get() = cartState.value.identidadDeVenta

    // MARK: - A-T5.1 a 5.4 · lo que corrige y lo que dice

    @Test
    fun `A-T5_1 el descuento del pan subió - el carrito lo toma y lo dice`() {
        val vm = conElCobroAbierto()

        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total()), null)

        val venta = vm.cartState.value
        assertEquals(20.0, venta.items.first { it.id == "l-pan" }.itemDiscountValue)
        assertEquals(4000, venta.totalCents)
        assertEquals("El descuento de Pan cambió.\nTotal nuevo: \$40.00.", vm.avisoDelTotal.value)
        assertEquals("el premio no se toca", premio, venta.pendingStampReward)
    }

    @Test
    fun `A-T5_2 con 10 por ciento de cuenta - la cuenta se recalcula sola sobre la base nueva`() {
        val conCuenta = base.copy(orderDiscount = diezPorCiento)
        val vm = conElCobroAbierto(conCuenta)

        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total()), null)

        val venta = vm.cartState.value
        assertEquals(850, venta.orderDiscountCents)
        assertEquals(3150, venta.totalCents)
        assertTrue(vm.avisoDelTotal.value.orEmpty().endsWith("Total nuevo: \$31.50."))
    }

    @Test
    fun `A-T5_3 v27 premio que ya no aplica - sale de la venta con su motivo y el siguiente «Cobrar» no manda el total`() {
        val vm = conElCobroAbierto()

        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total(descuentos = emptyList(), premioAplicado = false)), null)

        val venta = vm.cartState.value
        assertNull(venta.pendingStampReward)
        assertEquals("El premio no se aplicó: Este premio ya venció.\nTotal nuevo: \$95.00.", vm.avisoDelTotal.value)
        assertNull("sin premio, venta de hoy", totalQueVioElCliente(venta))
    }

    @Test
    fun `fase 2 - el 409 con el code de un rechazo del combo dice su texto fijo y deja el carrito`() {
        // hz:ca384958:D3: con el total de D7 el SERVIDOR no crea la venta y manda el rechazo del canje dentro del 409.
        for ((code, texto) in listOf(
            "STAMP_REWARD_CHANGED" to "El premio cambió: vuelve a leer la tarjeta.",
            "STAMP_REWARD_SKIP_INVALID" to "Este premio no se puede usar sin una parte.",
            "STAMP_REWARD_MISSING_PARTS" to "El premio no se aplicó: Este premio ya venció.", // manda el «Agrega …» del SERVIDOR
        )) {
            val vm = conElCobroAbierto()
            vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta,
                total(descuentos = emptyList(), premioAplicado = false).copy(codigoDelPremio = code)), null)
            assertNull(vm.cartState.value.pendingStampReward)
            assertEquals(listOf("Café", "Pan"), vm.cartState.value.items.map { it.name })
            assertEquals("$texto\nTotal nuevo: \$95.00.", vm.avisoDelTotal.value)
        }
    }

    @Test
    fun `A-T5_3b v29 el SERVIDOR calcula otro monto del premio - la venta lo conserva con ése y el siguiente «Cobrar» manda ese total`() {
        val vm = conElCobroAbierto()
        val panIgual = listOf(DescuentoVigente("d-pan", "Pan del día", "FIXED_AMOUNT", 10.0, null))

        // Nada de los renglones se mueve; el SERVIDOR eligió otra pieza (r30 #3) y el premio descuenta $50.
        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total(descuentos = panIgual).copy(premioCents = 5000)), null)

        val venta = vm.cartState.value
        assertEquals("rw1", venta.pendingStampReward?.id)
        assertEquals(5000, venta.stampRewardCents)
        assertEquals("El premio ahora descuenta \$50.00.\nTotal nuevo: \$45.00.", vm.avisoDelTotal.value)
        assertEquals("$105 − $10 − premio $50", 4500, totalQueVioElCliente(venta))

        // El monto del SERVIDOR es de ESTA cuenta: al editarla vuelve el estimado de la caja (pan $60 − $10 = $50 de base: con el monto
        // pegado serían $50; el estimado fijo es $45).
        vm.removeItem("l-cafe")
        assertEquals(4500, vm.cartState.value.stampRewardCents)
    }

    @Test
    fun `A-T5_3e v31 el 409 movió el descuento y trae otro monto del premio - el carrito re-estima con su regla, no pega el del 409`() {
        val vm = conElCobroAbierto()

        // El 409 calculó $50 con la cuenta que viajó; el «Pan del día» cambió a $20, así que ese monto ya no es de esta cuenta.
        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total().copy(premioCents = 5000)), null)

        val venta = vm.cartState.value
        assertEquals(premio, venta.pendingStampReward)
        assertEquals("el estimado fijo de la caja", 4500, venta.stampRewardCents)
        assertEquals("café $45 + pan $60 − $20 − premio $45", 4000, totalQueVioElCliente(venta))
    }

    @Test
    fun `A-T5_3d v30 el 409 no trae nada que tomar - el premio sigue igual y el aviso dice la salida`() {
        val vm = conElCobroAbierto()

        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total(descuentos = listOf(DescuentoVigente("d-pan", "Pan del día", "FIXED_AMOUNT", 10.0, null)))), null)

        assertEquals(premio, vm.cartState.value.pendingStampReward)
        assertEquals("El sistema calcula otro total para esta venta. Quita el premio y vuelve a cobrar.\nTotal: \$50.00.", vm.avisoDelTotal.value)
    }

    @Test
    fun `A-T5_3c v27 el 409 de precio de una venta sin el total que no mueve nada no quita el premio (como la v21)`() {
        val vm = conElCobroAbierto()

        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, TotalCambiado(premioAplicado = true, premioCents = null, motivoDelPremio = null, descuentos = emptyList(), cambiosDePrecio = emptyList())), null)

        assertEquals(premio, vm.cartState.value.pendingStampReward)
    }

    @Test
    fun `A-T5_4 el extra bajó y el premio no aplica - el extra cambia, el producto no`() {
        val cafeConShot = cafe.copy(selectedModifiers = listOf(SelectedModifier("g1", "Extra", "m-shot", "Shot", 100)))
        val venta = base.copy(items = listOf(cafeConShot, pan))
        val vm = conElCobroAbierto(venta)
        val extraBajo = CambioDePrecio(externalId = "l-cafe", productId = "p-cafe", productName = "Café", catalogAt = cat, displayedUnitPriceCents = 100, unitPriceCents = 50, modifierId = "m-shot")

        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total(descuentos = emptyList(), premioAplicado = false, cambios = listOf(extraBajo))), null)

        val linea = vm.cartState.value.items.first { it.id == "l-cafe" }
        assertEquals(50, linea.selectedModifiers.single().priceInCents)
        assertEquals(4500, linea.unitPrice)
        assertNull("v27: el premio que ya no aplica sale de la venta", vm.cartState.value.pendingStampReward)
        val aviso = vm.avisoDelTotal.value.orEmpty()
        assertTrue(aviso, aviso.contains("Un extra de Café") && aviso.contains("El premio no se aplicó: Este premio ya venció.") && aviso.contains("Total nuevo"))
    }

    // MARK: - A-T5.6/7/10 · de quién es y cuándo se toma

    @Test
    fun `A-T5_6 la corrección de otra venta no toca nada`() {
        val vm = conElCobroAbierto()
        val antes = vm.cartState.value

        vm.cerrarCobro(TotalCambiadoDelCobro("otra-venta", total()), null)

        assertEquals(antes, vm.cartState.value)
        assertNull(vm.avisoDelTotal.value)
    }

    @Test
    fun `A-T5_7 con el cobro abierto, lo primero que se pinta en la pantalla del cliente ya es el total corregido`() {
        val vm = conElCobroAbierto()

        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total()), null)

        assertEquals(4000, (pantallaDelCliente.content.value as CustomerContent.Cart).totalCents)
        assertEquals(4000, vm.getCartForPayment().totalCents)
    }

    @Test
    fun `A-T5_7 cerrarCobro(null) es lo de hoy`() {
        val vm = conElCobroAbierto()
        val antes = vm.cartState.value

        vm.cerrarCobro(null, null)

        assertEquals(antes, vm.cartState.value)
        assertFalse(vm.cobroAbierto)
    }

    @Test
    fun `A-T5_10 con el cobro ya cerrado la corrección se descarta`() {
        val vm = conElCobroAbierto()
        vm.cerrarCobro(null, null)
        vm.setPendingStampReward(null) // la cajera ya cambió la venta
        val antes = vm.cartState.value

        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total()), null)

        assertEquals(antes, vm.cartState.value)
        assertNull(vm.avisoDelTotal.value)
    }

    // MARK: - A-T5.12/13/14 · v27 («1 · candado»): cada «Cobrar» manda el total

    @Test
    fun `A-T5_12 v27 tras el 409 el siguiente «Cobrar» vuelve a mandar el total corregido - también tras la foto`() {
        val vm = conElCobroAbierto()
        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total()), null)
        assertEquals("café $45 + pan $60 − $20 − premio $45", 4000, totalQueVioElCliente(vm.cartState.value))

        val foto = vm.fotoDeLaVenta()
        vm.clearCart()
        assertTrue(vm.restaurarFoto(foto))
        assertEquals(4000, totalQueVioElCliente(vm.cartState.value))
    }

    @Test
    fun `A-T5_14 r12 #4 - quitados todos los renglones del 409, la compra nueva con premio sí manda el total`() {
        val vm = conElCobroAbierto()
        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total()), null)

        vm.removeItem("l-cafe")
        vm.removeItem("l-pan")
        vm.addProduct(Product(id = "p-te", name = "Té", priceValue = 60.0, catalogAt = cat))
        vm.setPendingStampReward(premio)

        assertEquals(1500, totalQueVioElCliente(vm.cartState.value))
    }

    @Test
    fun `A-T5_13 caja = SERVIDOR (D1), con los números de B11 - churros 70 + pay 70, «Pay gratis», 10 por ciento de cuenta`() {
        val churros = CartItem(id = "l-churros", type = CartItemType.ProductItem("p-churros"), name = "Churros", unitPrice = 7000, catalogAt = cat)
        val pay = CartItem(id = "l-pay", type = CartItemType.ProductItem("p-pay"), name = "Pay", unitPrice = 7000, catalogAt = cat)
        val payGratis = PremioPorAplicar(
            id = "rw-pay", etiqueta = "Pay gratis", tipo = "FREE_PRODUCT", valor = null,
            partes = listOf(ParteDelPremio(tipo = "PRODUCTO", productId = "p-pay", nombre = "Pay")),
        )
        val venta = CartState(items = listOf(churros, pay), pendingStampReward = payGratis, orderDiscount = diezPorCiento)

        assertEquals(1400, venta.orderDiscountCents)
        assertEquals(5600, totalQueVioElCliente(venta))
    }

    // MARK: - Andamiaje (el de CarritoConCobroAbiertoTest)

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val areaTicketRepository = mockk<AreaTicketRepository>(relaxed = true)
    private val classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true)
    private val pantallaDelCliente = com.avoqado.pos.customerdisplay.CustomerDisplayState()

    @Before
    fun setup() {
        every { areaTicketRepository.session.checkout } returns MutableStateFlow<AreaTicketCheckout?>(null)
        every { areaTicketRepository.session.ventaDuena } returns null
        every { areaTicketRepository.session.current() } returns null
        every { productsRepository.products } returns MutableStateFlow(emptyList<Product>())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { savedCartsRepository.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow(extraBufferCapacity = 1)
        every { classCheckoutSeed.consume() } returns null
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.venuePermissions } returns listOf("discounts:apply")
        every { secureStorage.userId } returns "user-1"
    }

    private fun carrito(): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = savedCartsRepository,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk<ActiveCartState>(relaxed = true),
        orderRepository = mockk<OrderRepository>(relaxed = true),
        // Sin esto, la lista de vendedores del arranque truena en otra corrutina y la culpa cae en la prueba siguiente.
        staffRepository = mockk<StaffRepository>(relaxed = true).also { io.mockk.coEvery { it.getActiveStaff() } returns Result.success(emptyList()) },
        classCheckoutSeed = classCheckoutSeed,
        validateReferralUseCase = mockk<ValidateReferralUseCase>(relaxed = true),
        captureReferralUseCase = mockk<CaptureReferralUseCase>(relaxed = true),
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = pantallaDelCliente,
        areaTicketRepository = areaTicketRepository,
        walletScanRepository = mockk(relaxed = true),
    )

    @Test
    fun `A-T5_15 r18 #1 - el 409 de precio corrige sin marcar la venta, sin la promoción el siguiente «Cobrar» manda el total`() {
        val combo = CartItem(
            id = "l-combo", type = CartItemType.ProductItem("p-combo"), name = "Combo", unitPrice = 3000, catalogAt = cat,
            promotionInstanceId = "pi-1", promotionId = "promo-1", promotionGroupId = "g-1", promotionOptionId = "o-1",
        )
        val panA70 = CambioDePrecio(externalId = "l-pan", productId = "p-pan", productName = "Pan", catalogAt = cat, displayedUnitPriceCents = 6000, unitPriceCents = 7000)
        val vm = conElCobroAbierto(base.copy(items = listOf(cafe, pan, combo)))

        // v21: el 409 de precio sólo trae precios.
        vm.cerrarCobro(TotalCambiadoDelCobro(vm.venta, total(descuentos = emptyList(), cambios = listOf(panA70))), null)
        assertEquals(7000, vm.cartState.value.items.first { it.id == "l-pan" }.unitPrice)
        assertEquals("el precio se movió: el premio sigue", premio, vm.cartState.value.pendingStampReward)
        assertNull("con la promoción no viaja", totalQueVioElCliente(vm.cartState.value))

        vm.quitarPromocion("pi-1")

        assertEquals("café $45 + pan $70 − $10 − premio $45", 6000, totalQueVioElCliente(vm.cartState.value))
    }
}
