package com.avoqado.pos.referrals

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
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.referrals.domain.model.ReferidoDeLaVenta
import com.avoqado.pos.referrals.domain.model.ValidationResult
import com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase
import com.avoqado.pos.referrals.presentation.ReferralCaptureUiState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Unit tests for the Plan 5B referrals wiring on [CartViewModel].
 *
 * Covers the V1 surface:
 * - happy path (Valid response → state + discount applied)
 * - each rejection [ValidationResult.Reason]
 * - no-customer guard (validate is a no-op)
 * - network failure surfaces UNKNOWN
 * - clearReferral wipes the discount when source matches, leaves manual
 *   discounts alone
 * - editing the code after a result resets state to Idle
 * - the code travels with the sale only while the referral is valid for it (hz:f0195707:D2)
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CartViewModelReferralTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val activeCartState = mockk<ActiveCartState>(relaxed = true)
    private val orderRepository = mockk<OrderRepository>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)
    private val classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true)
    private val validateReferralUseCase = mockk<ValidateReferralUseCase>(relaxed = true)

    private val venueSwitchedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    @Before
    fun setup() {
        // Mock CartViewModel dependencies so the constructor doesn't crash.
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { savedCartsRepository.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns venueSwitchedFlow
        every { classCheckoutSeed.consume() } returns null

        // SecureStorage defaults
        every { secureStorage.venueId } returns "venue-1"
        // D6: quien cobra en estas pruebas tiene «Aplicar descuentos» (de fábrica en el piso).
        every { secureStorage.venuePermissions } returns listOf("discounts:apply")
        every { secureStorage.userId } returns "user-1"
        every { secureStorage.userFirstName } returns "Jose"
        every { secureStorage.userLastName } returns "Tester"
        every { secureStorage.userEmail } returns "jose@example.com"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-99"
        every { secureStorage.selectedStaffNameForCurrentVenue } returns "Jose Tester"

        // StaffRepository.getActiveStaff is called from init
        coEvery { staffRepository.getActiveStaff(any()) } returns Result.success(
            listOf(
                StaffMember(
                    id = "staff-99",
                    firstName = "Jose",
                    lastName = "Tester",
                ),
            ),
        )
    }

    private fun createViewModel(): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = savedCartsRepository,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = activeCartState,
        orderRepository = orderRepository,
        staffRepository = staffRepository,
        classCheckoutSeed = classCheckoutSeed,
        validateReferralUseCase = validateReferralUseCase,
        // Relaxed SecureStorage mock → planTier null → fail-open (allowed).
        planManager = PlanManager(secureStorage),
        tableSession = com.avoqado.pos.tables.data.TableSession(),
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = mockk(relaxed = true),
        walletScanRepository = mockk(relaxed = true),
    )

    private suspend fun selectCustomer(viewModel: CartViewModel, id: String = "cust-7") {
        viewModel.setSelectedCustomer(id)
    }

    // MARK: - Happy path

    @Test
    fun `validate Valid response sets state to Valid and applies referral discount`() = runTest {
        coEvery {
            validateReferralUseCase(any(), any(), any())
        } returns Result.success(
            ValidationResult.Valid(
                referrerName = "Ana López",
                discountPercent = 10,
                referrerCustomerId = "cust-ana",
            ),
        )

        val viewModel = createViewModel()
        selectCustomer(viewModel)
        viewModel.onReferralCodeChange("ANA-2026")

        viewModel.validateReferralCode()
        advanceUntilIdle()

        val state = viewModel.referralValidation.value
        assertTrue("expected Valid, got $state", state is ReferralCaptureUiState.Valid)
        state as ReferralCaptureUiState.Valid
        assertEquals("Ana López", state.referrerName)
        assertEquals(10, state.discountPercent)

        // Discount applied to the cart with the right source tag.
        val discount = viewModel.cartState.value.orderDiscount
        assertEquals("REFERRAL_NEW_CUSTOMER", discount?.source)
        assertEquals(10.0, discount?.value ?: -1.0, 0.0)
        assertEquals("PERCENTAGE", discount?.type)
    }

    // MARK: - Each rejection reason

    @Test
    fun `PROGRAM_INACTIVE rejection flips to Invalid and does not apply discount`() = runTest {
        verifyRejectionReason(ValidationResult.Reason.PROGRAM_INACTIVE)
    }

    @Test
    fun `CODE_NOT_FOUND rejection flips to Invalid and does not apply discount`() = runTest {
        verifyRejectionReason(ValidationResult.Reason.CODE_NOT_FOUND)
    }

    @Test
    fun `SELF_REFERRAL rejection flips to Invalid and does not apply discount`() = runTest {
        verifyRejectionReason(ValidationResult.Reason.SELF_REFERRAL)
    }

    @Test
    fun `EXISTING_CUSTOMER rejection flips to Invalid and does not apply discount`() = runTest {
        verifyRejectionReason(ValidationResult.Reason.EXISTING_CUSTOMER)
    }

    private fun verifyRejectionReason(reason: ValidationResult.Reason) = runTest {
        coEvery {
            validateReferralUseCase(any(), any(), any())
        } returns Result.success(ValidationResult.Invalid(reason))

        val viewModel = createViewModel()
        selectCustomer(viewModel)
        viewModel.onReferralCodeChange("REJECT-ME")

        viewModel.validateReferralCode()
        advanceUntilIdle()

        val state = viewModel.referralValidation.value
        assertTrue("expected Invalid, got $state", state is ReferralCaptureUiState.Invalid)
        assertEquals(reason, (state as ReferralCaptureUiState.Invalid).reason)
        assertNull(viewModel.cartState.value.orderDiscount)
    }

    // MARK: - No-customer guard

    @Test
    fun `validate is a no-op when no customer is selected`() = runTest {
        val viewModel = createViewModel()
        viewModel.onReferralCodeChange("ANA-2026")
        // intentionally no setSelectedCustomer

        viewModel.validateReferralCode()
        advanceUntilIdle()

        assertEquals(ReferralCaptureUiState.Idle, viewModel.referralValidation.value)
        coVerify(exactly = 0) { validateReferralUseCase(any(), any(), any()) }
    }

    // MARK: - Network failure → UNKNOWN

    @Test
    fun `validate transport failure surfaces UNKNOWN reason and clears discount`() = runTest {
        coEvery {
            validateReferralUseCase(any(), any(), any())
        } returns Result.failure(RuntimeException("boom"))

        val viewModel = createViewModel()
        selectCustomer(viewModel)
        viewModel.onReferralCodeChange("ANY")

        viewModel.validateReferralCode()
        advanceUntilIdle()

        val state = viewModel.referralValidation.value
        assertTrue(state is ReferralCaptureUiState.Invalid)
        assertEquals(
            ValidationResult.Reason.UNKNOWN,
            (state as ReferralCaptureUiState.Invalid).reason,
        )
        assertNull(viewModel.cartState.value.orderDiscount)
    }

    // MARK: - clearReferral semantics

    @Test
    fun `clearReferral wipes the cart discount when source is the referral tag`() = runTest {
        coEvery {
            validateReferralUseCase(any(), any(), any())
        } returns Result.success(
            ValidationResult.Valid(
                referrerName = "Ana",
                discountPercent = 15,
                referrerCustomerId = "cust-ana",
            ),
        )

        val viewModel = createViewModel()
        selectCustomer(viewModel)
        viewModel.onReferralCodeChange("ANA-2026")
        viewModel.validateReferralCode()
        advanceUntilIdle()
        assertEquals("REFERRAL_NEW_CUSTOMER", viewModel.cartState.value.orderDiscount?.source)

        viewModel.clearReferral()

        assertEquals(ReferralCaptureUiState.Idle, viewModel.referralValidation.value)
        assertEquals("", viewModel.referralCode.value)
        assertNull(viewModel.cartState.value.orderDiscount)
    }

    @Test
    fun `clearReferral does NOT wipe a manual order discount`() = runTest {
        val viewModel = createViewModel()
        // Cashier applies a manual ORDER discount (no source tag).
        val manual = Discount(
            id = "manual-1",
            name = "Promo casa",
            value = 5.0,
            type = "PERCENTAGE",
            scope = "ORDER",
        )
        viewModel.applyOrderDiscount(manual)
        assertEquals(manual, viewModel.cartState.value.orderDiscount)

        viewModel.clearReferral()

        // Untouched — the discount didn't come from a referral.
        assertEquals(manual, viewModel.cartState.value.orderDiscount)
    }

    // MARK: - Editing code after a result

    @Test
    fun `editing code after a Valid result resets state to Idle`() = runTest {
        coEvery {
            validateReferralUseCase(any(), any(), any())
        } returns Result.success(
            ValidationResult.Valid(
                referrerName = "Ana",
                discountPercent = 10,
                referrerCustomerId = "cust-ana",
            ),
        )

        val viewModel = createViewModel()
        selectCustomer(viewModel)
        viewModel.onReferralCodeChange("ANA-2026")
        viewModel.validateReferralCode()
        advanceUntilIdle()
        assertTrue(viewModel.referralValidation.value is ReferralCaptureUiState.Valid)

        viewModel.onReferralCodeChange("ANA-2027")

        assertEquals(ReferralCaptureUiState.Idle, viewModel.referralValidation.value)
    }

    // MARK: - Customer switch invalidates

    @Test
    fun `switching customer clears cached referral`() = runTest {
        coEvery {
            validateReferralUseCase(any(), any(), any())
        } returns Result.success(
            ValidationResult.Valid(
                referrerName = "Ana",
                discountPercent = 10,
                referrerCustomerId = "cust-ana",
            ),
        )

        val viewModel = createViewModel()
        viewModel.setSelectedCustomer("cust-7")
        viewModel.onReferralCodeChange("ANA-2026")
        viewModel.validateReferralCode()
        advanceUntilIdle()
        assertTrue(viewModel.referralValidation.value is ReferralCaptureUiState.Valid)

        viewModel.setSelectedCustomer("cust-other")

        assertEquals(ReferralCaptureUiState.Idle, viewModel.referralValidation.value)
        assertEquals("", viewModel.referralCode.value)
        assertNull(viewModel.cartState.value.orderDiscount)
    }

    @Test
    fun `P1 cambiar de cliente quita el premio de cartilla del cliente anterior`() = runTest {
        // El premio es de UN cliente: si viajara con otro, el servidor no lo aplica y el
        // carrito ya había bajado el total — se cobraría un descuento que no existe.
        val viewModel = createViewModel()
        viewModel.setSelectedCustomer("cust-7")
        viewModel.setPendingStampReward(
            com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Un café gratis", "FREE_PRODUCT", null),
        )

        viewModel.setSelectedCustomer("cust-7")
        assertEquals("el mismo cliente conserva su premio", "rw1", viewModel.cartState.value.pendingStampRewardId)

        viewModel.setSelectedCustomer("cust-other")
        assertNull(viewModel.cartState.value.pendingStampReward)
    }

    @Test
    fun `P1 quitar cliente deja la venta sin cliente, sin su premio y sin su referido`() = runTest {
        // «Quitar cliente» del carrito (founder, 23-oct): lo que era del cliente se va con él.
        val viewModel = createViewModel()
        viewModel.setSelectedCustomer("cust-7", "Ana")
        viewModel.setPendingStampReward(
            com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Un café gratis", "FREE_PRODUCT", null),
        )
        viewModel.onReferralCodeChange("AMIGO10")

        viewModel.setSelectedCustomer(null)

        assertNull(viewModel.selectedCustomer.value)
        assertNull(viewModel.cartState.value.pendingStampReward)
        assertEquals("", viewModel.referralCode.value)
    }

    @Test
    fun `P1 la respuesta tardia del referido no regresa el descuento si ya quitaron al cliente`() = runTest {
        // Codex (cliente en cobrar r1 #2): «Validar», y mientras responde se quita al cliente. La respuesta vieja
        // volvía a poner el descuento y la venta salía anónima con el descuento del cliente que ya no está.
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<ValidationResult>>()
        coEvery { validateReferralUseCase(any(), any(), any()) } coAnswers { respuesta.await() }
        val viewModel = createViewModel()
        selectCustomer(viewModel)
        viewModel.onReferralCodeChange("ANA-2026")

        viewModel.validateReferralCode()
        advanceUntilIdle()
        viewModel.setSelectedCustomer(null)
        respuesta.complete(Result.success(ValidationResult.Valid("Ana López", 10, "cust-ana")))
        advanceUntilIdle()

        assertNull(viewModel.cartState.value.orderDiscount)
        assertTrue(viewModel.referralValidation.value is ReferralCaptureUiState.Idle)
    }

    @Test
    fun `P1 la respuesta tardia tampoco vuelve si quitaron al cliente y lo eligieron otra vez`() = runTest {
        // Codex (cliente en cobrar r2 #1): quitar y volver a elegir a Ana antes de que responda; el id coincide otra vez,
        // pero el código quedó vacío: la respuesta vieja no aplica descuento ni deja «Validando» pegado.
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<ValidationResult>>()
        coEvery { validateReferralUseCase(any(), any(), any()) } coAnswers { respuesta.await() }
        val viewModel = createViewModel()
        selectCustomer(viewModel, "cust-7")
        viewModel.onReferralCodeChange("ANA-2026")

        viewModel.validateReferralCode()
        advanceUntilIdle()
        viewModel.setSelectedCustomer(null)
        viewModel.setSelectedCustomer("cust-7")
        respuesta.complete(Result.success(ValidationResult.Valid("Ana López", 10, "cust-ana")))
        advanceUntilIdle()

        assertNull(viewModel.cartState.value.orderDiscount)
        assertTrue(viewModel.referralValidation.value is ReferralCaptureUiState.Idle)
    }

    // MARK: - hz:f0195707:D2 · el código viaja con la venta

    private fun valida(nombre: String = "Ana López", porcentaje: Int = 15) {
        coEvery { validateReferralUseCase(any(), any(), any()) } returns
            Result.success(ValidationResult.Valid(nombre, porcentaje, "cust-ana"))
    }

    /** Una venta de un importe con la clienta elegida y el código ya validado. */
    private fun kotlinx.coroutines.test.TestScope.ventaConReferido(codigo: String = "ANA-2026"): CartViewModel {
        val viewModel = createViewModel()
        viewModel.addCustomAmount("Corte", 10_000)
        viewModel.setSelectedCustomer("cust-7", "Luz")
        viewModel.onReferralCodeChange(codigo)
        viewModel.validateReferralCode()
        advanceUntilIdle()
        return viewModel
    }

    @Test
    fun `D2 un codigo valido entra a la venta como lo guarda el SERVIDOR`() = runTest {
        valida()
        assertEquals(ReferidoDeLaVenta("ANA-2026", "Ana López", 15), ventaConReferido(" ana-2026 ").cartState.value.referido)
    }

    @Test
    fun `D2 con un programa en 0 por ciento el codigo viaja aunque no haya descuento`() = runTest {
        valida(porcentaje = 0)
        val venta = ventaConReferido().cartState.value
        assertEquals("ANA-2026", venta.referido?.codigo)
        assertNull(venta.orderDiscount)
    }

    @Test
    fun `D2 un codigo rechazado o sin respuesta no viaja`() = runTest {
        for (respuesta in listOf(
            Result.success<ValidationResult>(ValidationResult.Invalid(ValidationResult.Reason.EXISTING_CUSTOMER)),
            Result.failure(RuntimeException("sin red")),
        )) {
            valida()
            val viewModel = ventaConReferido()
            coEvery { validateReferralUseCase(any(), any(), any()) } returns respuesta
            viewModel.validateReferralCode()
            advanceUntilIdle()
            assertNull(viewModel.cartState.value.referido)
            assertNull(viewModel.cartState.value.orderDiscount)
        }
    }

    @Test
    fun `D2 editar un codigo ya validado lo saca de la venta con su descuento`() = runTest {
        valida()
        val viewModel = ventaConReferido()

        viewModel.onReferralCodeChange("ANA-2027")

        assertNull(viewModel.cartState.value.referido)
        assertNull(viewModel.cartState.value.orderDiscount)
    }

    @Test
    fun `D2 quitar el codigo, cambiar de clienta o quitarla lo saca de la venta`() = runTest {
        valida()
        val acciones = listOf<(CartViewModel) -> Unit>({ it.clearReferral() }, { it.setSelectedCustomer("cust-8", "Eva") }, { it.setSelectedCustomer(null) })
        for (accion in acciones) {
            val viewModel = ventaConReferido()
            accion(viewModel)
            assertNull(viewModel.cartState.value.referido)
            assertNull(viewModel.cartState.value.orderDiscount)
        }
    }

    /** La orden ya nació con su referido y su descuento; el código no pasa a la clienta que eligieron después. */
    @Test
    fun `D2 con una parte cobrada, cambiar de clienta saca el codigo aunque el descuento se quede`() = runTest {
        valida()
        val viewModel = ventaConReferido()
        viewModel.markPendingSplitOrder("order-1")

        viewModel.setSelectedCustomer("cust-8", "Eva")

        assertNull(viewModel.cartState.value.referido)
        assertEquals("REFERRAL_NEW_CUSTOMER", viewModel.cartState.value.orderDiscount?.source)
    }

    /** Founder, 18-ago: «capturar siempre». La tarjeta sigue diciendo «Referido por …», como en la terminal. */
    @Test
    fun `D2 si otro descuento reemplaza al del referido, el codigo sigue viajando`() = runTest {
        valida()
        val viewModel = ventaConReferido()

        viewModel.applyOrderDiscount(Discount(id = "manual-1", name = "Promo casa", value = 20.0, type = "PERCENTAGE", scope = "ORDER"))

        assertEquals("ANA-2026", viewModel.cartState.value.referido?.codigo)
        assertTrue(viewModel.referralValidation.value is ReferralCaptureUiState.Valid)
        assertEquals("manual-1", viewModel.cartState.value.orderDiscount?.id)
    }

    @Test
    fun `D2 la venta siguiente nace sin el codigo - cobro completo, por producto o con saldo`() = runTest {
        valida()
        for ((tipo, saldo) in listOf("FULLPAYMENT" to 0, "BYPRODUCT" to 0, "EQUALPARTS" to 4_250)) {
            val viewModel = ventaConReferido()
            val pagados = viewModel.cartState.value.items.map { it.id }.toSet()

            viewModel.aplicarCobroConfirmado(tipo, if (tipo == "BYPRODUCT") pagados else emptySet(), remainingBalanceCents = saldo)

            assertNull(tipo, viewModel.cartState.value.referido)
        }
    }

    /** Un cobro con saldo rechazado devuelve la foto de la MISMA venta: vuelve el descuento, su código y la tarjeta en pantalla. */
    @Test
    fun `D2 la venta que vuelve de su foto trae su codigo y su tarjeta`() = runTest {
        valida()
        val viewModel = ventaConReferido()
        val foto = viewModel.fotoDeLaVenta()
        viewModel.clearCart()
        viewModel.setSelectedCustomer(null)

        assertTrue(viewModel.restaurarFoto(foto))

        assertEquals("ANA-2026", viewModel.cartState.value.referido?.codigo)
        assertEquals("ANA-2026", viewModel.referralCode.value)
        assertEquals(ReferralCaptureUiState.Valid("Ana López", 15), viewModel.referralValidation.value)
        viewModel.clearReferral()
        assertNull("y se puede quitar", viewModel.cartState.value.orderDiscount)
    }

    /** Codex r1 #6: la foto manda también cuando no trae referido; antes quedaba en pantalla el de la otra venta. */
    @Test
    fun `D2 una venta que vuelve sin referido no deja en pantalla el de la otra venta`() = runTest {
        valida()
        val viewModel = createViewModel()
        viewModel.addCustomAmount("Corte", 10_000)
        viewModel.setSelectedCustomer("cust-7", "Luz")
        val sinReferido = viewModel.fotoDeLaVenta()
        viewModel.clearCart()
        viewModel.addCustomAmount("Tinte", 20_000)
        viewModel.setSelectedCustomer("cust-7", "Luz")
        viewModel.onReferralCodeChange("ANA-2026")
        viewModel.validateReferralCode()
        advanceUntilIdle()
        viewModel.removeItem(viewModel.cartState.value.items.single().id)

        assertTrue(viewModel.restaurarFoto(sinReferido))

        assertNull(viewModel.cartState.value.referido)
        assertEquals("", viewModel.referralCode.value)
        assertEquals(ReferralCaptureUiState.Idle, viewModel.referralValidation.value)
    }

    /** Codex r1 #5: misma clienta y mismo código otra vez: sólo cuenta la última validación, conteste cuando conteste la vieja. */
    @Test
    fun `D2 una validacion vieja que falla tarde no borra la nueva ni sube el total`() = runTest {
        val vieja = kotlinx.coroutines.CompletableDeferred<Result<ValidationResult>>()
        val viewModel = createViewModel()
        viewModel.addCustomAmount("Corte", 10_000)
        viewModel.setSelectedCustomer("cust-7", "Luz")
        viewModel.onReferralCodeChange("ANA-2026")
        coEvery { validateReferralUseCase(any(), any(), any()) } coAnswers { vieja.await() }
        viewModel.validateReferralCode()
        advanceUntilIdle()
        viewModel.setSelectedCustomer(null)
        viewModel.setSelectedCustomer("cust-7", "Luz")
        viewModel.onReferralCodeChange("ANA-2026")
        valida()
        viewModel.validateReferralCode()
        advanceUntilIdle()
        val total = viewModel.cartState.value.totalCents

        vieja.complete(Result.failure(RuntimeException("sin red")))
        advanceUntilIdle()

        assertEquals("ANA-2026", viewModel.cartState.value.referido?.codigo)
        assertEquals(total, viewModel.cartState.value.totalCents)
        assertEquals(ReferralCaptureUiState.Valid("Ana López", 15), viewModel.referralValidation.value)
    }

    /** Codex r2 #5: la respuesta es de la venta que se vació, aunque la nueva sea de la misma clienta y lleve el mismo código escrito. */
    @Test
    fun `D2 una validacion pedida para la venta que se vacio no toca la siguiente`() = runTest {
        val tardia = kotlinx.coroutines.CompletableDeferred<Result<ValidationResult>>()
        coEvery { validateReferralUseCase(any(), any(), any()) } coAnswers { tardia.await() }
        val viewModel = createViewModel()
        fun vender() {
            viewModel.addCustomAmount("Corte", 10_000)
            viewModel.setSelectedCustomer("cust-7", "Luz")
            viewModel.onReferralCodeChange("ANA-2026")
        }
        vender()
        viewModel.validateReferralCode()
        advanceUntilIdle()
        viewModel.clearCart()
        vender()

        tardia.complete(Result.success(ValidationResult.Valid("Ana López", 15, "cust-ana")))
        advanceUntilIdle()

        assertNull(viewModel.cartState.value.referido)
        assertNull(viewModel.cartState.value.orderDiscount)
        assertEquals(ReferralCaptureUiState.Idle, viewModel.referralValidation.value)
    }

    @Test
    fun `clearCart wipes referral state too`() = runTest {
        coEvery {
            validateReferralUseCase(any(), any(), any())
        } returns Result.success(
            ValidationResult.Valid(
                referrerName = "Ana",
                discountPercent = 10,
                referrerCustomerId = "cust-ana",
            ),
        )

        val viewModel = createViewModel()
        selectCustomer(viewModel)
        viewModel.onReferralCodeChange("ANA-2026")
        viewModel.validateReferralCode()
        advanceUntilIdle()
        viewModel.addCustomAmount("test", 1000)

        viewModel.clearCart()

        assertEquals("", viewModel.referralCode.value)
        assertEquals(ReferralCaptureUiState.Idle, viewModel.referralValidation.value)
        assertTrue(viewModel.cartState.value.items.isEmpty())
        assertNull(viewModel.cartState.value.orderDiscount)
    }

    @Suppress("UNUSED_PARAMETER")
    private fun productOf(id: String): CartItem = CartItem(
        type = CartItemType.ProductItem(id),
        name = "Item",
        unitPrice = 100,
    )

    // MARK: - Plan gating (REFERRAL_PROGRAM, Pro)

    @Test
    fun `referralPlanAllowed is false on FREE plan`() = runTest {
        every { secureStorage.planTier } returns "FREE"
        every { secureStorage.planExempt } returns false
        val viewModel = createViewModel()
        assertFalse(viewModel.referralPlanAllowed)
    }

    @Test
    fun `referralPlanAllowed is true on PRO plan`() = runTest {
        every { secureStorage.planTier } returns "PRO"
        every { secureStorage.planExempt } returns false
        val viewModel = createViewModel()
        assertTrue(viewModel.referralPlanAllowed)
    }

    @Test
    fun `referralPlanAllowed fails open when plan absent`() = runTest {
        every { secureStorage.planTier } returns null
        every { secureStorage.planExempt } returns false
        val viewModel = createViewModel()
        assertTrue(viewModel.referralPlanAllowed)
    }

    @Test
    fun `D9 el referido que termina de validarse con el cobro abierto no cambia la venta que se cobra`() = runTest {
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<ValidationResult>>()
        coEvery { validateReferralUseCase(any(), any(), any()) } coAnswers { respuesta.await() }
        val viewModel = createViewModel()
        selectCustomer(viewModel)
        viewModel.onReferralCodeChange("ANA-2026")
        viewModel.validateReferralCode()
        viewModel.abrirCobro()
        val antes = viewModel.cartState.value

        respuesta.complete(
            Result.success(ValidationResult.Valid(referrerName = "Ana López", discountPercent = 10, referrerCustomerId = "cust-ana")),
        )
        advanceUntilIdle()

        assertEquals(antes, viewModel.cartState.value)
        assertEquals(ReferralCaptureUiState.Idle, viewModel.referralValidation.value)
        assertEquals(com.avoqado.pos.pos.presentation.cart.AVISO_COBRO_ABIERTO, viewModel.avisoDelCobroAbierto.value)
    }
}
