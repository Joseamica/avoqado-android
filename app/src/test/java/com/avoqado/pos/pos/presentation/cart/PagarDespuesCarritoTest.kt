package com.avoqado.pos.pos.presentation.cart

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.payment.PrefsEnMemoria
import com.avoqado.pos.payment.data.CortesiaPersistida
import com.avoqado.pos.payment.data.detalleDePagarDespues
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.payment.data.PayLaterRow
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
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.SavedCartItem
import com.avoqado.pos.tables.presentation.VentaQueVuelve
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * «Pagar después» sin red (27-oct; promesa v4 en `docs/audit/2026-10-27-pagar-despues-sin-red/promesa.md`). La venta SALE del
 * carrito al mandarla (R3-2): lo que llega mientras es otra venta; si el servidor la rechaza vuelve completa (o a «Carritos
 * guardados» si ya hay otra); sin red queda en la fila y se dice; el premio nunca entra a la fila (R8); la llave es de la venta.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PagarDespuesCarritoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)
    private val ordenes = mockk<OrderRepository>(relaxed = true)
    private val vales = mockk<com.avoqado.pos.areatickets.data.AreaTicketRepository>(relaxed = true)
    private val validarReferido = mockk<com.avoqado.pos.referrals.domain.usecase.ValidateReferralUseCase>(relaxed = true)
    private val disco = PrefsEnMemoria()
    private val copias = PrefsEnMemoria()
    private val guardados by lazy { SavedCartsRepository(copias.context) }
    private val fila by lazy {
        PayLaterQueue(disco.context, ordenes, secureStorage, guardados, mockk(relaxed = true)).apply { io = Dispatchers.Unconfined }
    }

    private val cafe = Product(id = "p-cafe", name = "Café", priceValue = 100.0)
    private val pan = Product(id = "p-pan", name = "Pan", priceValue = 20.0)

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { secureStorage.venueId } returns "venue-1"
        every { secureStorage.accessToken } returns "token"
        every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-1"
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
    }

    private fun createViewModel(copiasGuardadas: SavedCartsRepository = guardados, cola: PayLaterQueue = fila,
        repository: OrderRepository = ordenes,
        terminal: com.avoqado.pos.payment.data.TerminalPaymentService? = null,
        semilla: ClassCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
        mesa: com.avoqado.pos.tables.data.TableSession = com.avoqado.pos.tables.data.TableSession(),
        automaticos: com.avoqado.pos.pos.domain.PonAutomaticos? = null,
    ): CartViewModel = CartViewModel(
        productsRepository = productsRepository,
        discountsRepository = discountsRepository,
        savedCartsRepository = copiasGuardadas,
        authRepository = authRepository,
        secureStorage = secureStorage,
        activeCartState = mockk<ActiveCartState>(relaxed = true),
        orderRepository = repository,
        staffRepository = staffRepository,
        classCheckoutSeed = semilla,
        validateReferralUseCase = validarReferido,
        planManager = PlanManager(secureStorage),
        tableSession = mesa,
        customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
        areaTicketRepository = vales,
        walletScanRepository = mockk(relaxed = true),
        payLaterQueue = cola,
        terminalPaymentService = terminal,
        ponAutomaticos = automaticos,
    )

    private val enviados = mutableListOf<String>()

    private fun responde(code: Int, body: String) {
        coEvery { ordenes.enviarPagarDespues(any(), any()) } answers {
            enviados += secondArg<String>()
            OrderRepository.RespuestaCruda(code, "application/json", null, correlationId = "cid", body = body)
        }
    }

    private fun sinRed() {
        coEvery { ordenes.enviarPagarDespues(any(), any()) } answers {
            enviados += secondArg<String>()
            throw java.io.IOException("sin red")
        }
    }

    private fun creada(total: Double) = """{"success":true,"order":{"id":"ord-1","total":$total}}"""

    /** Una venta de Ana con un café ($100) que vino de un carrito guardado. */
    private fun ventaDeAna(vm: CartViewModel) {
        vm.addProduct(cafe)
        assertTrue(vm.saveCurrentCart("Mesa de Ana"))
        vm.restoreSavedCart(guardados.savedCarts.value.single())
        vm.setSelectedCustomer("cli-1", "Ana")
    }

    /** hz:5e806e4b:D10: la cuenta es de quien tocó, aunque entre otra persona mientras se arma. Con premio no hay fila: sale con su sello. */
    @Test
    fun `P1 D10 la cuenta guarda a quien toco y sale con su sesion aunque entre otra persona a la mitad`() = runTest {
        var quien = "ana"
        every { secureStorage.userId } answers { "staff-$quien" }
        every { secureStorage.userFirstName } answers { quien }
        every { secureStorage.generacion } answers { if (quien == "ana") 7L else 8L }
        val terminal = mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true) {
            every { hayDudaDe(any()) } answers { quien = "beto"; false } // entra Beto en la espera de antes de armarla
            every { ventaYaCobrada(any()) } returns false
        }
        val sellos = mutableListOf<Long?>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers {
            sellos += com.avoqado.pos.core.data.network.selloDeLaPasadaEnCurso()
            throw java.io.IOException("sin red")
        }
        val vm = createViewModel(terminal = terminal)
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Lupita")
        vm.createPayLaterOrder("cli-1")
        assertEquals("beto", quien)
        val guardada = fila.filas.value.single()
        assertEquals(listOf("staff-ana", "ana"), listOf(guardada.operadorId, guardada.operadorNombre))
        assertEquals(listOf<Long?>(7L), sellos)

        // Con un descuento que aprobó el gerente no hay fila: también sale con la sesión de quien tocó.
        quien = "ana"
        every { secureStorage.venuePermissions } returns listOf("orders:create", "discounts:apply", "tpv-orders:discount")
        val conAprobacion = createViewModel(terminal = terminal)
        conAprobacion.addProduct(cafe)
        conAprobacion.setSelectedCustomer("cli-1", "Lupita")
        conAprobacion.applyOrderDiscount(Discount(id = "d-gerente", name = "10% gerencial", value = 10.0, requiresApproval = true))
        conAprobacion.createPayLaterOrder("cli-1")
        assertEquals("beto", quien)
        assertEquals(listOf<Long?>(7L, 7L), sellos)
        assertEquals("Sigue habiendo una sola fila", 1, fila.filas.value.size)
    }

    @Test
    fun `D5 r6-1 una aprobacion que llega mientras se arma la cuenta la frena antes de mandarla`() = runTest {
        val terminal = mockk<com.avoqado.pos.payment.data.TerminalPaymentService>(relaxed = true)
        val vm = createViewModel(terminal = terminal)
        ventaDeAna(vm)
        val venta = vm.cartState.value.llaveParaLaMaquina
        every { terminal.ventaYaCobrada(venta) } returnsMany listOf(false, false, true) // la aprueba tras las dos miradas de antes
        every { terminal.ventaCobradaEn(venta) } returns 1_000L
        responde(201, creada(100.0))

        assertEquals(ResultadoPagarDespues.Error(textoVentaYaCobrada(1_000L)), vm.createPayLaterOrder("cli-1"))
        assertTrue("no se mandó", enviados.isEmpty())
        assertTrue(fila.filas.value.isEmpty())
        assertEquals("la venta sigue en pantalla", listOf("Café"), vm.cartState.value.items.map { it.name })
        io.mockk.verify(exactly = 4) { terminal.ventaYaCobrada(venta) } // 1 al restaurar + 3 al mandar: la frenó la nueva (Codex r7 y r8)
    }

    @Test
    fun `la venta sale del carrito al mandarla, y lo que llega mientras tanto es otra venta`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }

        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()

        assertTrue("la venta ya no está en el carrito", vm.cartState.value.isEmpty)
        assertNull(vm.selectedCustomer.value)
        assertEquals(EnvioPagarDespues("Ana", 10000), vm.pagarDespuesEnCurso.value)
        assertEquals(PayLaterRow.Estado.EN_VUELO, fila.filas.value.single().estado)
        vm.addProduct(pan) // el lector, mientras se manda

        respuesta.complete(OrderRepository.RespuestaCruda(201, "application/json", null, creada(100.0)))

        assertEquals(ResultadoPagarDespues.Creada, resultado.await())
        assertEquals(listOf("Pan"), vm.cartState.value.items.map { it.name })
        assertTrue(fila.filas.value.isEmpty())
        assertTrue("la copia guardada se retira al aceptar la cuenta", guardados.savedCarts.value.isEmpty())
        assertNull(vm.pagarDespuesEnCurso.value)
    }

    @Test
    fun `D2 una cuenta que el descuento deja en 0, sin permiso de cortesia - no se deja para despues ni se guarda`() = runTest {
        every { secureStorage.venuePermissions } returns listOf("orders:create", "discounts:apply")
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.applyOrderDiscount(Discount(id = "d", name = "Descuento", value = 100.0))
        responde(201, creada(0.0))

        assertEquals(ResultadoPagarDespues.Error(CORTESIA_NO_PAGAR_DESPUES), vm.createPayLaterOrder("cli-1"))
        assertTrue("no sale nada", enviados.isEmpty())
        assertTrue("no se guarda nada", fila.filas.value.isEmpty())
    }

    @Test
    fun `D4 un descuento que pide aprobacion, sin el permiso - no se deja para despues ni se guarda`() = runTest {
        every { secureStorage.venuePermissions } returns listOf("orders:create", "discounts:apply")
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.applyOrderDiscount(Discount(id = "d-gerente", name = "10% gerencial", value = 10.0, requiresApproval = true))
        responde(201, creada(90.0))

        assertEquals(ResultadoPagarDespues.Error(APROBACION_NO_PAGAR_DESPUES), vm.createPayLaterOrder("cli-1"))
        assertTrue("no sale nada", enviados.isEmpty())
        assertTrue("no se guarda nada", fila.filas.value.isEmpty())
    }

    @Test
    fun `D4 con el permiso sale con la etiqueta y nunca entra a la fila - sin red se queda en el carrito y lo dice`() = runTest {
        every { secureStorage.venuePermissions } returns listOf("orders:create", "discounts:apply", "tpv-orders:discount")
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.applyOrderDiscount(Discount(id = "d-gerente", name = "10% gerencial", value = 10.0, requiresApproval = true))
        sinRed()

        assertEquals(
            ResultadoPagarDespues.Error(com.avoqado.pos.payment.data.model.DESCUENTO_CON_APROBACION_SIN_RED),
            vm.createPayLaterOrder("cli-1"),
        )
        assertTrue("el cuerpo lleva la etiqueta", enviados.single().contains("\"descuentoDeCatalogoId\":\"d-gerente\""))
        assertTrue("nada en la fila de reenvío", fila.filas.value.isEmpty())
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
    }

    @Test
    fun `D2 con permiso de cortesia la cuenta en 0 sigue como hoy`() = runTest {
        every { secureStorage.venuePermissions } returns listOf("orders:create", "discounts:apply", "orders:comp")
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.applyOrderDiscount(Discount(id = "d", name = "Descuento", value = 100.0))
        responde(201, creada(0.0))

        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))
    }

    // ---- hz:3d4be3d8:D3: el descuento automático ----

    @Test
    fun `P1 el descuento automatico viaja a la cuenta, en linea y desde la fila sin red, con el total que se vio`() = runTest {
        val auto = com.avoqado.pos.pos.data.model.AutomaticoDelRenglon("regla-1", "Hora feliz", 15.0, "firma-1", "2026-12-29T00:30:00Z")
        val vm = createViewModel(automaticos = mockk { every { para(any<Product>(), any()) } returns auto })
        fun autoDe(cuerpo: String) = JSONObject(cuerpo).getJSONArray("items").getJSONObject(0).getJSONObject("autoDiscount")
            .let { it.getString("firma") to it.getString("addedAt") }

        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        responde(201, creada(85.0))
        assertEquals("la cuenta quedó en lo que se veía: $85.00", ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))
        assertEquals("firma-1" to "2026-12-29T00:30:00Z", autoDe(enviados.single()))

        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        sinRed()
        vm.createPayLaterOrder("cli-1")
        val guardada = fila.filas.value.single()
        assertEquals(8_500, guardada.totalEsperadoCents)
        assertEquals("firma-1" to "2026-12-29T00:30:00Z", autoDe(guardada.cuerpo))
    }

    /** hz:2eb4740a:D14: la venta guardada reenvía lo mismo; si el SERVIDOR la rechaza, regresa con su grupo y sin decidir nada otra vez. */
    @Test
    fun `P1 cada producto manda cuando se agrego y los que se le quitaron, y la que regresa conserva su grupo`() = runTest {
        val deGrupo = com.avoqado.pos.pos.data.model.ReglaAutomatica(
            id = "socias", name = "Socias", porcentaje = 30.0, customerGroupId = "grupo-a", requiere = listOf("GRUPO"), scope = "ITEM", firma = "firma-socias",
        )
        val hora = com.avoqado.pos.tables.presentation.HoraFelizDePrueba(reglas = listOf(deGrupo))
        val agregado = com.avoqado.pos.tables.presentation.HoraFelizDePrueba.AGREGADO
        val ana = com.avoqado.pos.customers.data.model.Customer(
            id = "cli-1", firstName = "Ana", customerGroup = com.avoqado.pos.customers.data.model.GrupoDelCliente("grupo-a", "Socias"),
        )
        val vm = createViewModel(automaticos = hora.pon)
        fun armar() {
            hora.empieza()
            vm.setSelectedCustomer(ana)
            vm.addProduct(cafe)
            vm.addProduct(pan)
            vm.quitarAutomatico(vm.cartState.value.items.last().id)
            vm.addCustomAmount("Envío", 1_000)
            assertEquals(7_000 + 2_000 + 1_000, vm.cartState.value.totalCents)
            hora.termina() // se manda dos horas después
        }
        fun renglones(cuerpo: String) = JSONObject(cuerpo).getJSONArray("items").let { a -> List(a.length()) { a.getJSONObject(it) } }

        armar()
        responde(400, """{"message":"No se pudo"}""")
        vm.createPayLaterOrder("cli-1")
        assertEquals("grupo-a", vm.selectedCustomer.value?.grupoId)
        assertEquals(10_000, vm.cartState.value.totalCents)
        assertEquals(listOf(agregado, agregado, null), vm.cartState.value.items.map { it.agregadoEn })

        vm.clearCart()
        armar()
        sinRed()
        vm.createPayLaterOrder("cli-1")
        listOf(enviados.first(), fila.filas.value.single().cuerpo).map(::renglones).forEach { mandados ->
            assertEquals(listOf(agregado, agregado, ""), mandados.map { it.optString("addedAt") })
            assertEquals(listOf("", """["socias"]""", ""), mandados.map { it.optString("removedAutoDiscounts") })
            assertEquals(listOf("firma-socias", null, null), mandados.map { it.optJSONObject("autoDiscount")?.getString("firma") })
        }
    }

    /** hz:2eb4740a:D14: el catálogo nuevo baja mientras la venta va en camino. */
    @Test
    fun `P1 el dueno cambio las reglas mientras se mandaba y la que el SERVIDOR regresa vuelve como la vio la clienta`() = runTest {
        listOf(VentaQueVuelve.SUBIERON, VentaQueVuelve.APAGADAS).forEach { reglas ->
            val caja = com.avoqado.pos.tables.presentation.HoraFelizDePrueba(reglas = VentaQueVuelve.ANTES)
            val vm = createViewModel(automaticos = caja.pon).also(VentaQueVuelve::armar)
            val antes = vm.cartState.value.items
            coEvery { ordenes.enviarPagarDespues(any(), any()) } answers {
                caja.cambia(reglas)
                OrderRepository.RespuestaCruda(400, "application/json", null, correlationId = "cid", body = """{"message":"No se pudo"}""")
            }
            vm.createPayLaterOrder("c-lupita")
            assertEquals(VentaQueVuelve.COMO_LA_VIO, VentaQueVuelve.vista(vm))
            assertEquals(antes, vm.cartState.value.items)
        }
    }

    @Test
    fun `una firma que el SERVIDOR no reconoce regresa la venta al carrito con su texto`() = runTest {
        val texto = "Un descuento de esta venta no se pudo comprobar. Quítalo y vuelve a cobrar."
        val auto = com.avoqado.pos.pos.data.model.AutomaticoDelRenglon("regla-1", "Hora feliz", 15.0, "firma-1", "2026-12-29T00:30:00Z")
        val vm = createViewModel(automaticos = mockk { every { para(any<Product>(), any()) } returns auto })
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        responde(400, """{"code":"AUTO_DISCOUNT_INVALIDO","message":"$texto"}""")

        val r = vm.createPayLaterOrder("cli-1")

        assertTrue("$r", r is ResultadoPagarDespues.Error && r.texto.contains(texto))
        assertEquals(8_500, vm.cartState.value.totalCents)
        assertTrue(fila.filas.value.isEmpty())
    }

    // ---- hz:f240839f:D14: una cuenta sólo con «Otro importe» ----

    /** El SERVIDOR acepta un renglón sin producto con nombre y precio; el freno era de la app. */
    @Test
    fun `D14 solo con Otro importe la cuenta se crea por ese importe`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount("Compostura", 5_000)
        vm.setSelectedCustomer("cli-1", "Ana")
        responde(201, creada(50.0))

        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))
        val renglon = JSONObject(enviados.single()).getJSONArray("items").getJSONObject(0)
        assertEquals("Compostura", renglon.getString("name"))
        assertEquals(5_000, renglon.getInt("unitPrice"))
        assertTrue("sin producto", renglon.isNull("productId"))
        assertTrue(vm.cartState.value.isEmpty)
        assertTrue(fila.filas.value.isEmpty())
    }

    @Test
    fun `D14 solo con Otro importe y sin red queda en la fila y lo dice`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount("Compostura", 5_000)
        vm.setSelectedCustomer("cli-1", "Ana")
        sinRed()

        assertEquals(ResultadoPagarDespues.Aviso(pagarDespuesGuardadaSinRed("Ana")), vm.createPayLaterOrder("cli-1"))
        assertEquals(PayLaterRow.Estado.PENDIENTE, fila.filas.value.single().estado)
        assertTrue(vm.cartState.value.isEmpty)
    }

    private fun mesaEnCobro(modo: com.avoqado.pos.tables.data.TableSession.Mode = com.avoqado.pos.tables.data.TableSession.Mode.PAYING) =
        com.avoqado.pos.tables.data.TableSession().apply {
            start(com.avoqado.pos.tables.data.TableSession.Active(tableId = "t5", tableNumber = "5", areaName = null, orderId = "orden-mesa",
                orderNumber = "ORD-5", version = 1, totalCents = 45_000, mode = modo))
        }

    /**
     * 🔴 DINERO (Codex r1 #1). La mesa ya se cobró, pero su sesión se quedó en PAYING. Su importe no entra a «Cobrar»: ahí se podía dejar
     * para después al abrir otra mesa, y el CLIENTE debía otra vez lo que ya pagó. La venta del mostrador sigue y es la única que se difiere.
     */
    @Test
    fun `D14 la cuenta de una mesa que se quedo cobrando no entra a Cobrar ni se deja para despues`() = runTest {
        val mesa = mesaEnCobro()
        val vm = createViewModel(mesa = mesa)
        vm.consumePendingTableCobrar()
        assertTrue("la cuenta de la mesa no se pone aquí", vm.cartState.value.isEmpty)
        assertNull("la mesa ya no se está cobrando", mesa.current())

        vm.addCustomAmount("Compostura", 5_000)
        vm.setSelectedCustomer("cli-1", "Ana")
        responde(201, creada(50.0))
        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))
        assertEquals(1, JSONObject(enviados.single()).getJSONArray("items").length())
    }

    /** 🔴 DINERO (Codex r1 #3): 43 × $1,000,000 no cabe en 32 bits; la caja enseñaba $50,327.04 y Avoqado registraba $43,000,000. */
    @Test
    fun `D14 un importe que no cabe en la caja no se deja para despues`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount("Compostura", 100_000_000)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.updateQuantity(vm.cartState.value.items.single().id, 43)
        assertEquals("lo que enseña", 5_032_704, vm.cartState.value.totalCents)

        assertEquals(ResultadoPagarDespues.Error(IMPORTE_MUY_GRANDE), vm.createPayLaterOrder("cli-1"))
        // Dos renglones que caben solos, pero juntos no.
        vm.clearCart()
        repeat(2) { vm.addCustomAmount("Compostura $it", 100_000_000) }
        vm.cartState.value.items.forEach { vm.updateQuantity(it.id, 15) }
        assertEquals(ResultadoPagarDespues.Error(IMPORTE_MUY_GRANDE), vm.createPayLaterOrder("cli-1"))
        assertTrue("no sale nada", enviados.isEmpty())
        assertTrue("no se guarda nada", fila.filas.value.isEmpty())
    }

    /** 🔴 DINERO (Codex r2 #2 y #4): el peso y los extras también se cuentan completos; lo que va de cortesía no cuenta. */
    @Test
    fun `D14 el tope cuenta el peso y los extras y no las cortesias`() {
        fun pieza(precio: Int) = CartItem(type = CartItemType.CustomAmount, name = "Compostura", unitPrice = precio, quantity = 1)
        assertEquals(6_442_450_943L, pieza(64_434_819).copy(weightKg = 99.984).brutoSinTope)
        val conExtras = pieza(10_000).copy(selectedModifiers = List(3) {
            com.avoqado.pos.pos.data.model.SelectedModifier("g", "Extras", "m$it", "Extra", 1_500_000_000)
        })
        assertEquals(4_500_010_000L, conExtras.brutoSinTope)
        assertEquals(0L, conExtras.copy(isCortesia = true).brutoSinTope)
        assertEquals(10_000L, pieza(10_000).brutoSinTope)
    }

    /** 🔴 DINERO (Codex r2 #1): un carrito que se guardó con la cuenta de una mesa antes de actualizar no se vuelve otra deuda. */
    @Test
    fun `D14 la cuenta de una mesa que venia en un carrito viejo no se deja para despues`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount("Cuenta Mesa 5", 45_000)
        vm.setSelectedCustomer("cli-1", "Ana")
        assertEquals(ResultadoPagarDespues.Error(IMPORTE_DE_UNA_MESA), vm.createPayLaterOrder("cli-1"))
        assertTrue(enviados.isEmpty() && fila.filas.value.isEmpty())
        assertEquals("la venta se queda en el carrito", 45_000, vm.cartState.value.totalCents)
    }

    /** Con una mesa abierta PIDIENDO, el mostrador sigue vendiendo: su venta sí se deja para después. */
    @Test
    fun `D14 con una mesa pidiendo la venta de mostrador si se deja para despues`() = runTest {
        val vm = createViewModel(mesa = mesaEnCobro(com.avoqado.pos.tables.data.TableSession.Mode.ORDERING))
        vm.addCustomAmount("Compostura", 5_000)
        vm.setSelectedCustomer("cli-1", "Ana")
        responde(201, creada(50.0))

        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))
    }

    @Test
    fun `D9 la fila nace con su venta - el id de su copia, el cliente elegido, su llave y su sucursal`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        sinRed()

        vm.createPayLaterOrder("cli-1")

        val guardada = fila.filas.value.single()
        val venta = checkNotNull(guardada.venta)
        assertEquals(guardada.carritoGuardadoId, venta.id)
        assertEquals("cli-1", venta.attachedCustomerId)
        assertEquals("Ana", venta.name)
        assertEquals(guardada.id, venta.llavePagarDespues)
        assertEquals("venue-1", venta.venueId)
        assertEquals(listOf("Café"), venta.items.map { it.name })
    }

    @Test
    fun `sin red la cuenta queda guardada en el aparato, se dice, y la copia guardada se retira`() = runTest {
        every { secureStorage.userId } returns "staff-cajera"
        val vm = createViewModel()
        ventaDeAna(vm)
        sinRed()

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals(
            ResultadoPagarDespues.Aviso("Sin conexión: la cuenta de Ana quedó guardada en el aparato y se sube sola."),
            resultado,
        )
        assertTrue(vm.cartState.value.isEmpty)
        assertTrue(guardados.savedCarts.value.isEmpty())
        val guardada = fila.filas.value.single()
        assertEquals(PayLaterRow.Estado.PENDIENTE, guardada.estado)
        assertEquals(10000, guardada.totalEsperadoCents)
        assertEquals("Ana", guardada.customerName)
        // En línea va SIN isOfflineReplay (se respeta el 409 de precio); el reenvío lleva la MISMA llave, con isOfflineReplay.
        val enLinea = JSONObject(enviados.single())
        val reenvio = JSONObject(guardada.cuerpo)
        assertFalse(enLinea.has("isOfflineReplay"))
        assertTrue(reenvio.getBoolean("isOfflineReplay"))
        assertTrue(reenvio.has("createdAtLocal"))
        // hz:20d9a92c:D1: la puede subir otra persona; el reenvío dice quién la dejó, aparte del vendedor. En línea lo dice la sesión.
        assertEquals("staff-cajera", reenvio.getString("operadorId"))
        assertEquals("staff-1", reenvio.getString("staffId"))
        assertFalse(enLinea.has("operadorId"))
        assertEquals(guardada.id, enLinea.getString("externalId"))
        assertEquals(guardada.id, reenvio.getString("externalId"))
        assertTrue(guardada.id.startsWith("pay-later:"))
        assertEquals("PAY_LATER", reenvio.getString("paymentMethod"))
        assertEquals("cli-1", reenvio.getString("customerId"))
    }

    /** «Inscribir y cobrar» de Ana: su clase (el café, $100) entra al carrito ligada a la reserva `res-1`. */
    private fun claseDeAna(): CartViewModel {
        every { productsRepository.products } returns MutableStateFlow(listOf(cafe))
        val semilla = ClassCheckoutSeed().apply {
            put(ClassCheckoutSeed.Seed(productId = cafe.id, quantity = 1, reservationId = "res-1", persona = "Ana", venueId = "venue-1"))
        }
        val vm = createViewModel(semilla = semilla)
        vm.consumePendingClassSeed()
        assertEquals("res-1", vm.cartState.value.reservationId)
        vm.setSelectedCustomer("cli-1", "Ana")
        return vm
    }

    @Test
    fun `hz0fd37c8c-D1 la clase que se deja para despues manda su reserva, en linea y en la fila sin red`() = runTest {
        val vm = claseDeAna()
        sinRed()

        vm.createPayLaterOrder("cli-1")

        assertEquals("res-1", JSONObject(enviados.single()).getString("reservationId"))
        assertEquals("y con cuántas personas se armó (hz:539f3754:D1)", 1, JSONObject(enviados.single()).getInt("personasDeLaCita"))
        assertEquals("el reenvío también", "res-1", JSONObject(fila.filas.value.single().cuerpo).getString("reservationId"))
    }

    @Test
    fun `hz0fd37c8c-D1 si la cajera quita la clase y deja otra cosa, la venta ya no va ligada a la reserva`() = runTest {
        val vm = claseDeAna()
        vm.addProduct(pan)
        sinRed()

        vm.removeItem(vm.cartState.value.items.first { it.name == "Café" }.id)

        assertEquals(null, vm.cartState.value.reservationId)
        vm.createPayLaterOrder("cli-1")
        assertFalse("sin la clase, su llegada abre su propia cuenta", JSONObject(enviados.single()).has("reservationId"))
    }

    @Test
    fun `hz0fd37c8c-D1 si la cajera quita otra cosa, la clase sigue ligada a su reserva`() = runTest {
        val vm = claseDeAna()
        vm.addProduct(pan)

        vm.removeItem(vm.cartState.value.items.first { it.name == "Pan" }.id)

        assertEquals("res-1", vm.cartState.value.reservationId)
    }

    @Test
    fun `hz0fd37c8c-D1 si la cita ya tiene su cuenta, no se crea otra y la clase vuelve al carrito ligada a su reserva`() = runTest {
        val vm = claseDeAna()
        responde(409, """{"message":"Esta cita ya tiene su cuenta #12.","code":"RESERVATION_ORDER_EXISTS"}""")

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals(ResultadoPagarDespues.Error("Esta cita ya tiene su cuenta #12."), resultado)
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
        assertEquals("res-1", vm.cartState.value.reservationId)
        assertTrue(fila.filas.value.isEmpty())
        assertEquals("«¿Vaciar carrito?» no dirá «SIN cobro» (Codex r2 #3)",
            com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CitaEnOtraCuenta("res-1", "Esta cita ya tiene su cuenta #12."),
            vm.citaEnOtraCuentaDe(vm.cartState.value))

        // Codex r3 #3: otra venta con la MISMA reserva (un carrito restaurado) no hereda el aviso.
        vm.clearCart()
        guardados.saveCart(SavedCart(id = "otra", name = "Ana", reservationId = "res-1", productoDeLaCita = cafe.id,
            items = listOf(SavedCartItem(productId = cafe.id, name = "Café", unitPrice = 10000, quantity = 1))))
        vm.restoreSavedCart(guardados.savedCarts.value.first { it.id == "otra" })
        assertEquals("res-1", vm.cartState.value.reservationId)
        assertEquals(null, vm.citaEnOtraCuentaDe(vm.cartState.value))
    }

    @Test
    fun `hz0fd37c8c-D1 si la cita sólo cambió de personas, no se toma como cobrada en otra cuenta`() = runTest {
        val vm = claseDeAna()
        responde(409, """{"message":"La reserva de Ana ahora es de 2 personas.","code":"RESERVATION_PARTY_SIZE_CHANGED"}""")

        vm.createPayLaterOrder("cli-1")

        assertEquals(null, vm.citaEnOtraCuentaDe(vm.cartState.value))
    }

    @Test
    fun `hz0fd37c8c-D1 un rechazo nuevo de la misma venta borra el aviso de otra cuenta`() = runTest {
        val vm = claseDeAna()
        responde(409, """{"message":"Esta cita ya tiene su cuenta #12.","code":"RESERVATION_ORDER_EXISTS"}""")
        vm.createPayLaterOrder("cli-1")
        assertEquals("Esta cita ya tiene su cuenta #12.", vm.citaEnOtraCuentaDe(vm.cartState.value)?.motivo)

        // El GERENTE cancela la cuenta #12 y cambia las personas: el siguiente intento ya no dice «otra cuenta» (Codex r4).
        responde(409, """{"message":"La reserva de Ana ahora es de 2 personas.","code":"RESERVATION_PARTY_SIZE_CHANGED"}""")
        vm.createPayLaterOrder("cli-1")

        assertEquals(null, vm.citaEnOtraCuentaDe(vm.cartState.value))
    }

    @Test
    fun `hz0fd37c8c-D1 un rechazo que no es de la cita deja el aviso de otra cuenta`() = runTest {
        val vm = claseDeAna()
        responde(409, """{"message":"Esta cita ya tiene su cuenta #12.","code":"RESERVATION_ORDER_EXISTS"}""")
        vm.createPayLaterOrder("cli-1")

        // El GERENTE borra un extra del catálogo: el rechazo nuevo no dice nada de la cita; la cuenta #12 sigue viva (Codex r5).
        responde(400, """{"message":"Un extra de esta venta ya no existe en el catálogo."}""")
        vm.createPayLaterOrder("cli-1")

        assertEquals("Esta cita ya tiene su cuenta #12.", vm.citaEnOtraCuentaDe(vm.cartState.value)?.motivo)
    }

    @Test
    fun `hz0fd37c8c-D1 una venta guardada por una version anterior no sabe cual es la clase - se deja sin liga, como antes`() = runTest {
        every { productsRepository.products } returns MutableStateFlow(listOf(cafe, pan))
        val vm = createViewModel()
        guardados.saveCart(SavedCart(id = "viejo", name = "Ana", reservationId = "res-1", items = listOf(
            SavedCartItem(productId = cafe.id, name = "Café", unitPrice = 10000, quantity = 1),
            SavedCartItem(productId = pan.id, name = "Pan", unitPrice = 2000, quantity = 1),
        )))
        vm.restoreSavedCart(guardados.savedCarts.value.single())
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.removeItem(vm.cartState.value.items.first { it.name == "Café" }.id)
        sinRed()

        vm.createPayLaterOrder("cli-1")

        assertFalse("ligada sin su clase, la llegada reusaría la cuenta (Codex r3 #1 y #2)", JSONObject(enviados.single()).has("reservationId"))
    }

    @Test
    fun `un rechazo con el carrito vacio devuelve la venta completa con su cliente, y la copia se queda`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        responde(404, """{"message":"Cliente no encontrado"}""")

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals(ResultadoPagarDespues.Error("Cliente no encontrado"), resultado)
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
        assertEquals("Ana", vm.selectedCustomer.value?.name)
        assertTrue(fila.filas.value.isEmpty())
        assertEquals("la copia guardada no se retira con un rechazo (R3-1)", 1, guardados.savedCarts.value.size)
    }

    @Test
    fun `un rechazo con otra venta en el carrito guarda la de Ana en Carritos guardados, sin mezclarlas`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.setOrderType("TAKEOUT")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }

        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        vm.addProduct(pan)
        respuesta.complete(OrderRepository.RespuestaCruda(400, "application/json", null, correlationId = "cid", body = """{"message":"Producto inválido"}"""))

        assertEquals(
            ResultadoPagarDespues.Error("La venta de Ana no se pudo dejar para después: quedó en Carritos guardados."),
            resultado.await(),
        )
        assertEquals(listOf("Pan"), vm.cartState.value.items.map { it.name })
        val deAna = guardados.savedCarts.value.single()
        assertEquals("Ana", deAna.name)
        assertEquals("cli-1", deAna.attachedCustomerId)
        assertEquals(listOf("Café"), deAna.items.map { it.name })
        assertEquals("con su tipo de pedido (hz:0dc01bdd:D3)", "TAKEOUT", deAna.orderType)
        assertEquals("dice por qué volvió (hz:0fd37c8c:D1, Codex r2 #2)", "Producto inválido", deAna.motivoPagarDespues)
    }

    @Test
    fun `D8 si la respuesta del rechazo llega despues de cambiar de sucursal, la venta guardada se queda con la del intento`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }

        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        vm.addProduct(pan)
        every { secureStorage.venueId } returns "venue-2"
        respuesta.complete(OrderRepository.RespuestaCruda(400, "application/json", null, correlationId = "cid", body = """{"message":"Producto inválido"}"""))
        resultado.await()

        assertEquals(listOf("venue-1"), guardados.savedCarts.value.map { it.venueId })
    }

    @Test
    fun `la venta con premio nunca entra a la fila, y sin red se queda en el carrito`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Café gratis", "FIXED_AMOUNT", 30.0))
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }

        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        assertTrue("ni siquiera mientras se manda", disco.guardado.isEmpty())
        respuesta.completeExceptionally(java.io.IOException("sin red"))

        assertEquals(
            ResultadoPagarDespues.Error("Sin conexión: el premio de sellos necesita internet. Quita el premio o espera la red."),
            resultado.await(),
        )
        assertTrue(disco.guardado.isEmpty())
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
        assertEquals("rw1", vm.cartState.value.pendingStampRewardId)
        assertEquals("Ana", vm.selectedCustomer.value?.name)
    }

    @Test
    fun `la llave es de la venta - el siguiente intento de la misma venta manda la misma`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        responde(409, """{"message":"Algo cambió"}""")
        vm.createPayLaterOrder("cli-1")
        responde(201, creada(100.0))

        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))

        val (primera, segunda) = enviados.map { JSONObject(it).getString("externalId") }
        assertEquals(primera, segunda)
        // La venta siguiente estrena la suya.
        vm.addProduct(pan)
        vm.setSelectedCustomer("cli-2", "Beto")
        vm.createPayLaterOrder("cli-2")
        assertFalse(JSONObject(enviados.last()).getString("externalId") == primera)
    }

    @Test
    fun `la cuenta creada por otro importe se dice en ese momento`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        responde(201, creada(90.0))

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals(
            ResultadoPagarDespues.Aviso("La cuenta de Ana quedó por \$90.00, no por \$100.00. Revísala en el panel."),
            resultado,
        )
        assertTrue(vm.cartState.value.isEmpty)
        assertTrue(fila.filas.value.isEmpty())
    }

    // MARK: - Codex ANDROID r1

    @Test
    fun `A-3 la venta no sale del carrito hasta estar en disco, y lo que entra mientras se queda`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        responde(201, creada(100.0))
        var alEscribirEnDisco: List<Pair<String, Int>>? = null
        disco.alEscribir = {
            if (alEscribirEnDisco == null) {
                alEscribirEnDisco = vm.cartState.value.items.map { it.name to it.quantity }
                vm.addProduct(cafe) // el lector, mientras se escribe: se junta con la línea del café
                vm.addProduct(pan)
            }
        }

        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))

        assertEquals("al escribirse la cuenta, la venta seguía en el carrito", listOf("Café" to 1), alEscribirEnDisco)
        assertEquals(listOf("Café" to 1, "Pan" to 1), vm.cartState.value.items.map { it.name to it.quantity })
        assertNull("el cliente era de la venta que se fue", vm.selectedCustomer.value)
        assertEquals(1, JSONObject(enviados.single()).getJSONArray("items").getJSONObject(0).getInt("quantity"))
    }

    /** hz:fb02e3e1:D6 (auditoría r2 #1): el café ya había ido a la cocina con la parte cobrada; el que entra después, no. */
    @Test
    fun `lo que entra mientras la venta se va a Pagar despues no hereda la marca de la cocina`() = runTest {
        val vm = createViewModel()
        vm.addProduct(pan)
        vm.addProduct(cafe)
        val elPan = vm.cartState.value.items.first { it.name == "Pan" }.id
        vm.aplicarCobroConfirmado(splitType = "BYPRODUCT", paidItemIds = setOf(elPan), remainingBalanceCents = 100_00, comandaMandada = true)
        assertEquals("el café ya fue con la primera parte", 0, vm.cartState.value.items.single().piezasPorMandar)
        vm.setSelectedCustomer("cli-1", "Ana")
        responde(201, creada(100.0))
        var yaEntro = false
        disco.alEscribir = { if (!yaEntro) { yaEntro = true; vm.addProduct(cafe) } }

        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))

        assertEquals(listOf("Café" to 1), vm.cartState.value.items.map { it.name to it.piezasPorMandar })
    }

    @Test
    fun `A-2 si la cuenta no se puede escribir, la venta se queda y nada se manda`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        disco.discoSano = false

        assertEquals(ResultadoPagarDespues.Error("No se pudo guardar la cuenta en el aparato. Intenta de nuevo."), vm.createPayLaterOrder("cli-1"))

        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
        assertEquals("Ana", vm.selectedCustomer.value?.name)
        assertTrue(disco.guardado.isEmpty())
        assertTrue(fila.filas.value.isEmpty())
        coVerify(exactly = 0) { ordenes.enviarPagarDespues(any(), any()) }
    }

    @Test
    fun `A-4 rechazo con otra venta y Carritos guardados que no escribe - queda por revisar y se dice`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }

        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        vm.addProduct(pan)
        copias.discoSano = false
        respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))

        assertEquals(
            ResultadoPagarDespues.Error("La venta de Ana no se pudo dejar para después ni guardar: quedó en Pendientes por revisar."),
            resultado.await(),
        )
        val porRecuperar = fila.filas.value.single()
        assertEquals(PayLaterRow.Estado.RECUPERAR, porRecuperar.estado)
        assertEquals("El precio cambió.", porRecuperar.motivo)
        // Nunca se reenvía: como venta sin red se saltaría el rechazo de precio.
        fila.drenar()
        assertEquals(1, enviados.size)
        assertEquals(listOf("Pan"), vm.cartState.value.items.map { it.name })
    }

    @Test
    fun `A-4 rechazo con otra venta - la fila se borra sólo cuando la venta ya quedó en Carritos guardados`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        vm.addProduct(pan)
        var filasAlGuardarLaCopia: List<PayLaterRow.Estado>? = null
        copias.alEscribir = { filasAlGuardarLaCopia = fila.filas.value.map { it.estado } }

        respuesta.complete(OrderRepository.RespuestaCruda(400, "application/json", null, correlationId = "cid", body = """{"message":"Producto inválido"}"""))

        assertEquals(ResultadoPagarDespues.Error("La venta de Ana no se pudo dejar para después: quedó en Carritos guardados."), resultado.await())
        assertEquals("al guardar la copia, la cuenta seguía en disco", listOf(PayLaterRow.Estado.RECUPERAR), filasAlGuardarLaCopia)
        assertTrue(fila.filas.value.isEmpty())
    }

    @Test
    fun `A-5 la copia de una cuenta viva no se restaura, y si su retiro falla la fila espera a retirarla`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        val copia = guardados.savedCarts.value.single()

        // Mientras se manda: ligada a la fila EN_VUELO. Ni confirmando se restaura.
        assertEquals(Restauracion.YaDejadaParaDespues, vm.restoreSavedCart(copia))
        assertEquals(Restauracion.YaDejadaParaDespues, vm.restoreSavedCart(copia, confirmado = true))
        assertEquals("la copia lleva la llave de la venta", JSONObject(enviados.single()).getString("externalId"), copia.llavePagarDespues)
        assertNotNull(copia.cobroIniciadoEn)

        copias.discoSano = false // el retiro de la copia no se escribe (archivo ocupado en WINDOWS)
        respuesta.complete(OrderRepository.RespuestaCruda(201, "application/json", null, creada(100.0)))
        assertEquals(ResultadoPagarDespues.Creada, resultado.await())

        val esperando = fila.filas.value.single()
        assertEquals(PayLaterRow.Estado.RETIRO_PENDIENTE, esperando.estado)
        assertEquals(0, fila.porSubir.first())
        assertEquals(0, fila.porRevisar.first())
        assertEquals(Restauracion.YaDejadaParaDespues, vm.restoreSavedCart(guardados.savedCarts.value.single(), confirmado = true))

        copias.discoSano = true
        fila.mantenimientoLocal() // al arrancar y en cada pasada, sin red

        assertTrue(guardados.savedCarts.value.isEmpty())
        assertTrue(fila.filas.value.isEmpty())
        assertEquals("nada se volvió a mandar", 1, enviados.size)
    }

    // MARK: - Codex ANDROID r2

    /** Rechazo de la venta de Ana con un Pan ya en el carrito; el borrado de la fila falla justo después de guardar la venta. */
    private suspend fun kotlinx.coroutines.test.TestScope.rechazoConBorradoFallido(vm: CartViewModel) {
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        vm.addProduct(pan)
        copias.alEscribir = { copias.alEscribir = null; disco.discoSano = false }
        respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))
        assertEquals(ResultadoPagarDespues.Error("La venta de Ana no se pudo dejar para después: quedó en Carritos guardados."), resultado.await())
        assertEquals("el borrado falló: queda la fila", PayLaterRow.Estado.RECUPERAR, fila.filas.value.single().estado)
        disco.discoSano = true
    }

    @Test
    fun `r2-1 si el borrado de la fila falla tras guardar la venta, la recuperacion automatica no deja dos carritos`() = runTest {
        val vm = createViewModel()
        rechazoConBorradoFallido(vm)

        fila.mantenimientoLocal()

        assertEquals(1, guardados.savedCarts.value.size)
        assertTrue(fila.filas.value.isEmpty())
    }

    @Test
    fun `r2-1 lo mismo con Pasar a carritos guardados a mano`() = runTest {
        val vm = createViewModel()
        rechazoConBorradoFallido(vm)

        assertEquals(true, fila.pasarACarritosGuardados(fila.filas.value.single().id))
        fila.mantenimientoLocal()

        assertEquals(1, guardados.savedCarts.value.size)
        assertTrue(fila.filas.value.isEmpty())
    }

    // MARK: - D3 (29-oct): el borrado de la fila falla con la venta ya puesta a salvo

    @Test
    fun `D3 rechazo con el carrito libre y el borrado de la fila fallido - la venta queda en un solo lugar`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        // La fila pasa bien a RECUPERAR; el disco falla justo en la escritura siguiente (su borrado).
        disco.alEscribir = { disco.alEscribir = { disco.alEscribir = null; disco.discoSano = false } }
        respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))
        val aviso = resultado.await()
        disco.discoSano = true

        val enElCarrito = if (vm.cartState.value.items.any { it.name == "Café" }) 1 else 0
        assertEquals("una sola copia viva de la venta de Ana", 1, enElCarrito + guardados.savedCarts.value.size)
        assertEquals(ResultadoPagarDespues.Error(pagarDespuesACarritosGuardados("Ana")), aviso)
        assertEquals("ligada a su fila: no se vende", Restauracion.YaDejadaParaDespues, vm.restoreSavedCart(guardados.savedCarts.value.single()))

        fila.mantenimientoLocal() // la pasada siguiente (o el siguiente arranque)

        assertEquals(1, guardados.savedCarts.value.size)
        assertTrue(vm.cartState.value.isEmpty)
        assertTrue(fila.filas.value.isEmpty())
        assertEquals(1, enviados.size)
    }

    @Test
    fun `D3 la venta ya guardada no se restaura mientras su fila siga viva - venderla y trasladarla la duplicaria`() = runTest {
        val vm = createViewModel()
        rechazoConBorradoFallido(vm)
        val copia = guardados.savedCarts.value.single()
        vm.clearCart()

        assertEquals(Restauracion.YaDejadaParaDespues, vm.restoreSavedCart(copia, confirmado = true))

        fila.mantenimientoLocal()
        assertTrue(fila.filas.value.isEmpty())
        assertEquals(Restauracion.Hecha, vm.restoreSavedCart(guardados.savedCarts.value.single(), confirmado = true))
    }

    /** Arranque en frío: sólo sobrevive lo que llegó al disco ([PrefsEnMemoria.enDisco]). */
    private fun PrefsEnMemoria.trasReiniciar() = PrefsEnMemoria().also { it.guardado.putAll(enDisco); it.enDisco.putAll(enDisco) }

    private class LaAppMurio : RuntimeException("la app murió aquí")

    @Test
    fun `D3 r1 la app muere antes de cada escritura del rechazo - al arrancar queda exactamente una copia`() = runTest {
        for (muereEn in 1..4) { // 3 escrituras: fila a RECUPERAR, copia guardada, borrado de la fila; la 4 = no muere
            val disco = PrefsEnMemoria()
            val copias = PrefsEnMemoria()
            val guardados = SavedCartsRepository(copias.context)
            val fila = PayLaterQueue(disco.context, ordenes, secureStorage, guardados, mockk(relaxed = true)).apply { io = Dispatchers.Unconfined }
            val vm = createViewModel(guardados, fila)
            vm.addProduct(cafe)
            vm.setSelectedCustomer("cli-1", "Ana")
            val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
            coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }
            val resultado = async { runCatching { vm.createPayLaterOrder("cli-1") } }
            runCurrent()
            var escrituras = 0
            val muere = { if (++escrituras == muereEn) throw LaAppMurio() }
            disco.alEscribir = muere
            copias.alEscribir = muere
            respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))
            resultado.await()

            val guardados2 = SavedCartsRepository(copias.trasReiniciar().context)
            val fila2 = PayLaterQueue(disco.trasReiniciar().context, ordenes, secureStorage, guardados2, mockk(relaxed = true))
                .apply { io = Dispatchers.Unconfined }
            val vm2 = createViewModel(guardados2, fila2)
            fila2.mantenimientoLocal()

            assertTrue(vm2.cartState.value.isEmpty)
            assertEquals("muere antes de la escritura $muereEn: una sola copia", 1, guardados2.savedCarts.value.size + fila2.filas.value.size)
        }
    }

    @Test
    fun `D3 r1 la fila borrada y nada mas se escribe - la venta nunca se queda sin respaldo`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        // El camino de Codex r1: RECUPERAR y el borrado salen bien, entra otra venta mientras, y ya nada más se escribe.
        copias.discoSano = false
        var escrituras = 0
        disco.alEscribir = {
            escrituras++
            if (escrituras == 2) vm.addProduct(pan)
            if (escrituras >= 3) disco.discoSano = false
        }
        respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))
        val aviso = resultado.await()
        disco.alEscribir = null

        assertEquals("la venta de Ana sigue en disco", PayLaterRow.Estado.RECUPERAR, fila.filas.value.singleOrNull()?.estado)
        assertEquals(ResultadoPagarDespues.Error(pagarDespuesNiGuardada("Ana")), aviso)
        assertFalse(vm.cartState.value.items.any { it.name == "Café" })
        disco.discoSano = true
        copias.discoSano = true
        fila.mantenimientoLocal()
        assertEquals(listOf("Café"), guardados.savedCarts.value.single().items.map { it.name })
    }

    @Test
    fun `D3 r1 entra otra venta mientras se borra la fila - la de Ana se queda en Carritos guardados y no se mezcla`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        var escrituras = 0
        disco.alEscribir = { if (++escrituras == 2) vm.addProduct(pan) } // la 2a de la cola es el borrado
        respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))

        assertEquals(ResultadoPagarDespues.Error(pagarDespuesACarritosGuardados("Ana")), resultado.await())
        disco.alEscribir = null
        assertEquals(listOf("Pan"), vm.cartState.value.items.map { it.name })
        assertEquals(listOf("Café"), guardados.savedCarts.value.single().items.map { it.name })
        assertTrue(fila.filas.value.isEmpty())
    }

    @Test
    fun `D3 r1 con el carrito libre vuelve ligada a su copia guardada, como un carrito restaurado, y cobrarla la retira`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        responde(409, """{"message":"El precio cambió."}""")

        assertEquals(ResultadoPagarDespues.Error("El precio cambió."), vm.createPayLaterOrder("cli-1"))

        val copia = guardados.savedCarts.value.singleOrNull()
        assertNotNull("la venta que volvió tiene respaldo en Carritos guardados", copia)
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
        assertEquals(copia?.id, vm.cartState.value.carritoGuardadoId)
        assertTrue(vm.cartState.value.vinoDeCarritoGuardado)
        assertTrue(fila.filas.value.isEmpty())
        vm.aplicarCobroConfirmado(splitType = "FULLPAYMENT", paidItemIds = emptySet(), remainingBalanceCents = 0)
        assertTrue("el cobro retira la copia", guardados.savedCarts.value.isEmpty())
    }

    // MARK: - D3 r2 (30-oct): pasada exhaustiva de `ponerASalvo` (tabla en .superpowers/sdd/2026-10-29-d3-pagar-despues/tabla-de-casos.md)

    /**
     * Un rechazo con cada escritura que puede fallar (`commit()` = false) y la app muerta justo ANTES de la escritura
     * [muereAntesDe] (null = no muere; luego igual se arranca en frío). Las escrituras se reconocen por lo que cambian en disco:
     * la MARCA (la fila pasa a RECUPERAR), la COPIA («Carritos guardados») y el BORRADO de la fila; las compensaciones que no
     * cambian el disco no cuentan. Devuelve lo que rompe la regla: UNA venta vendible, nunca 0 ni 2, y una venta cuya marca
     * llegó al disco nunca se reenvía. Al arrancar corre `drenar()` (mantenimiento + reenvío, el SERVIDOR acepta).
     */
    private suspend fun kotlinx.coroutines.test.TestScope.correrCaso(
        desdeGuardado: Boolean, fallaMarca: Boolean, fallaCopia: Boolean, fallaBorrado: Boolean, ocupado: Boolean, muereAntesDe: String?,
    ): List<String> {
        val caso = "guardada=$desdeGuardado marca=${!fallaMarca} copia=${!fallaCopia} borrado=${!fallaBorrado} ocupado=$ocupado muereAntesDe=$muereAntesDe"
        val problemas = mutableListOf<String>()
        val disco = PrefsEnMemoria()
        val copias = PrefsEnMemoria()
        val guardados = SavedCartsRepository(copias.context)
        val fila = PayLaterQueue(disco.context, ordenes, secureStorage, guardados, mockk(relaxed = true)).apply { io = Dispatchers.Unconfined }
        val vm = createViewModel(guardados, fila)
        vm.addProduct(cafe)
        if (desdeGuardado) {
            assertTrue(vm.saveCurrentCart("Mesa de Ana"))
            vm.restoreSavedCart(guardados.savedCarts.value.single())
        }
        vm.setSelectedCustomer("cli-1", "Ana")
        var enLinea: String? = null
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enLinea = secondArg(); respuesta.await() }
        val resultado = async { runCatching { vm.createPayLaterOrder("cli-1") } }
        runCurrent()
        if (ocupado) vm.addProduct(pan)
        var murio = false
        var marcaEnDisco = false
        fun escritura(prefs: PrefsEnMemoria, clase: String?) {
            if (clase == null) return
            if (!murio && clase == muereAntesDe) { murio = true; throw LaAppMurio() }
            val falla = clase == "marca" && fallaMarca || clase == "copia" && fallaCopia || clase == "borrado" && fallaBorrado
            prefs.discoSano = !falla
            if (clase == "marca" && !falla) marcaEnDisco = true
        }
        disco.alEscribir = {
            val k = (disco.guardado.keys + disco.enDisco.keys).firstOrNull { it.startsWith("fila:") }
            val nuevo = k?.let { disco.guardado[it] }
            escritura(disco, when {
                k == null || nuevo == disco.enDisco[k] -> null
                nuevo == null -> "borrado"
                nuevo.contains("RECUPERAR") -> "marca"
                else -> null
            })
        }
        copias.alEscribir = { escritura(copias, "copia".takeIf { copias.guardado["carts"] != copias.enDisco["carts"] }) }
        respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))
        resultado.await()
        disco.alEscribir = null
        copias.alEscribir = null

        if (!murio) {
            val carrito = vm.cartState.value
            val vendibles = (if (carrito.items.any { it.name == "Café" }) 1 else 0) +
                guardados.savedCarts.value.count { !fila.copiaLigada(it.id) && it.id != carrito.carritoGuardadoId } +
                fila.filas.value.count { it.estado == PayLaterRow.Estado.RECUPERAR || it.porSubir }
            if (vendibles != 1) problemas += "$caso: $vendibles vendibles en el aparato"
        }

        val reenvios = mutableListOf<String>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } answers {
            reenvios += secondArg<String>()
            OrderRepository.RespuestaCruda(201, "application/json", null, creada(100.0))
        }
        val guardados2 = SavedCartsRepository(copias.trasReiniciar().context)
        val fila2 = PayLaterQueue(disco.trasReiniciar().context, ordenes, secureStorage, guardados2, mockk(relaxed = true))
            .apply { io = Dispatchers.Unconfined }
        val vm2 = createViewModel(guardados2, fila2)
        fila2.drenar()
        val alArrancar = reenvios.size + guardados2.savedCarts.value.size + fila2.filas.value.size
        if (!vm2.cartState.value.isEmpty || alArrancar != 1) problemas += "$caso: $alArrancar al arrancar"
        if (marcaEnDisco && reenvios.isNotEmpty()) problemas += "$caso: la rechazada se reenvió"
        reenvios.forEach {
            val cuerpo = JSONObject(it)
            if (cuerpo.getString("externalId") != JSONObject(enLinea!!).getString("externalId") || !cuerpo.getBoolean("isOfflineReplay")) {
                problemas += "$caso: el reenvío no lleva la misma llave como venta sin red"
            }
        }
        return problemas
    }

    @Test
    fun `D3 r2 la marca falla, el borrado saldria bien y la app muere antes de la copia - la venta no se pierde`() = runTest {
        assertEquals(emptyList<String>(), correrCaso(false, fallaMarca = true, fallaCopia = false, fallaBorrado = false, ocupado = false, muereAntesDe = "copia"))
    }

    @Test
    fun `D3 r2 la marca y la copia fallan con otra venta en el carrito - la venta no se pierde`() = runTest {
        assertEquals(emptyList<String>(), correrCaso(false, fallaMarca = true, fallaCopia = true, fallaBorrado = false, ocupado = true, muereAntesDe = null))
    }

    @Test
    fun `D3 r2 tabla completa - cualquier escritura fallida y la app muerta en cualquier punto dejan UNA venta`() = runTest {
        val problemas = mutableListOf<String>()
        val bools = listOf(false, true)
        for (desdeGuardado in bools) for (marca in bools) for (copia in bools) for (borrado in bools) for (ocupado in bools)
            for (muere in listOf("marca", "copia", "borrado", null)) {
                problemas += correrCaso(desdeGuardado, marca, copia, borrado, ocupado, muere)
            }
        assertEquals(emptyList<String>(), problemas)
    }

    @Test
    fun `r2-3 rechazo sin poder marcar ni borrar la fila - la venta no vuelve, el aviso lo dice y este proceso no la reenvia`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        disco.discoSano = false
        respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))

        assertEquals(ResultadoPagarDespues.Error("No se pudo guardar la cuenta en el aparato. Intenta de nuevo."), resultado.await())
        assertTrue("la venta sigue en la fila, no en el carrito", vm.cartState.value.isEmpty)
        assertEquals(PayLaterRow.Estado.EN_VUELO, fila.filas.value.single().estado)
        disco.discoSano = true
        fila.drenar()
        assertEquals(1, enviados.size)
    }

    @Test
    fun `r2-4 con premio la venta no sale del carrito - si falla, siguen el premio y el total con lo escaneado`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Descuento", "FIXED_AMOUNT", 30.0))
        val antes = vm.cartState.value.totalCents
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        assertEquals("mientras se manda, la venta y su premio siguen en el carrito", listOf("Café"), vm.cartState.value.items.map { it.name })
        vm.addProduct(pan)
        respuesta.completeExceptionally(java.io.IOException("sin red"))

        assertEquals(ResultadoPagarDespues.Error("Sin conexión: el premio de sellos necesita internet. Quita el premio o espera la red."), resultado.await())
        assertEquals(listOf("Café", "Pan"), vm.cartState.value.items.map { it.name })
        assertEquals("rw1", vm.cartState.value.pendingStampRewardId)
        assertEquals(antes + 2000, vm.cartState.value.totalCents)
        assertEquals("Ana", vm.selectedCustomer.value?.name)
        assertTrue(fila.filas.value.isEmpty())
        assertTrue(disco.guardado.isEmpty())
    }

    @Test
    fun `r2-4 con premio, si la cuenta se crea sale sólo lo capturado y queda lo escaneado`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Descuento", "FIXED_AMOUNT", 30.0))
        val anunciado = vm.cartState.value.totalCents
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        vm.addProduct(pan)
        respuesta.complete(OrderRepository.RespuestaCruda(201, "application/json", null,
            """{"success":true,"order":{"id":"ord-1","total":${anunciado / 100.0},"stampReward":{"applied":true,"discountAmount":30.0}}}"""))

        assertEquals(ResultadoPagarDespues.Creada, resultado.await())
        assertEquals(listOf("Pan"), vm.cartState.value.items.map { it.name })
        assertNull(vm.cartState.value.pendingStampRewardId)
        assertNull(vm.selectedCustomer.value)
    }

    @Test
    fun `r2-5 con premio, si la cuenta se crea y su copia no se puede retirar, la copia no se vende ni confirmando`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Descuento", "FIXED_AMOUNT", 30.0))
        val anunciado = vm.cartState.value.totalCents
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        copias.discoSano = false
        disco.discoSano = false
        respuesta.complete(OrderRepository.RespuestaCruda(201, "application/json", null,
            """{"success":true,"order":{"id":"ord-1","total":${anunciado / 100.0},"stampReward":{"applied":true,"discountAmount":30.0}}}"""))
        assertEquals(ResultadoPagarDespues.Creada, resultado.await())
        copias.discoSano = true
        disco.discoSano = true

        val copia = guardados.savedCarts.value.single()
        assertEquals(Restauracion.YaDejadaParaDespues, vm.restoreSavedCart(copia))
        assertEquals(Restauracion.YaDejadaParaDespues, vm.restoreSavedCart(copia, confirmado = true))
        fila.drenar()
        assertEquals(1, enviados.size)
    }

    @Test
    fun `r3 mientras se manda un Pagar despues con premio, cobrar, guardar y vaciar esa venta se detienen y lo dicen`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Descuento", "FIXED_AMOUNT", 30.0))
        val total = vm.cartState.value.totalCents
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()

        // La entrada del cobro (botón Cobrar y F12 en WINDOWS), de Dividir y de los atajos.
        assertTrue(vm.detenerPorPagarDespues())
        assertEquals("Se está dejando esta venta para pagar después: espera a que termine.", vm.avisoDeVales.value)
        assertFalse(vm.saveCurrentCart())
        vm.vaciar()

        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
        assertEquals("rw1", vm.cartState.value.pendingStampRewardId)
        assertEquals(total, vm.cartState.value.totalCents)
        assertEquals("sólo la copia de antes", 1, guardados.savedCarts.value.size)
        coVerify(exactly = 0) { ordenes.createOrder(any(), any(), any(), any(), any(), any(), any(), any()) }

        respuesta.completeExceptionally(java.io.IOException("sin red"))
        resultado.await()
        assertFalse("al terminar, ya se puede cobrar", vm.detenerPorPagarDespues())
    }

    /** D10: una venta de Ana con premio cuyo «Pagar después» se queda esperando al SERVIDOR hasta [respuesta]. */
    private fun kotlinx.coroutines.test.TestScope.ventaConPremioMandandose(
        vm: CartViewModel,
        respuesta: CompletableDeferred<OrderRepository.RespuestaCruda>,
    ): kotlinx.coroutines.Deferred<ResultadoPagarDespues> {
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Descuento", "FIXED_AMOUNT", 30.0))
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        return async { vm.createPayLaterOrder("cli-1") }.also { runCurrent() }
    }

    @Test
    fun `D10 mientras se manda un Pagar despues con premio, un vale escaneado no entra ni se aparta`() = runTest {
        // La venta con premio se queda en el carrito mientras espera al SERVIDOR y al terminar sale conservando lo que entró:
        // un vale leído ahí pasaba a la venta siguiente con su apartado a nombre de la anterior (Codex, merge iOS r3 #2).
        val vm = createViewModel()
        coEvery { vales.resolveCheckoutScan("9470000015") } returns
            com.avoqado.pos.areatickets.data.AreaTicketScanData(type = "AREA_TICKET", code = "9470000015")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        val resultado = ventaConPremioMandandose(vm, respuesta)

        val leido = vm.resolveScannedBarcode("9470000015")

        assertEquals(ScannedBarcodeResult.Error(PAGAR_DESPUES_EN_CURSO), leido)
        coVerify(exactly = 0) { vales.addTicket(any()) }
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })

        respuesta.completeExceptionally(java.io.IOException("sin red"))
        resultado.await()
    }

    @Test
    fun `D10 un producto con codigo de forma de vale si entra mientras se manda`() = runTest {
        // Codex D10 r1 #2: la forma del código no dice que sea un vale; el SERVIDOR también busca productos por SKU.
        val gomitas = Product(id = "p-gomitas", name = "Gomitas", priceValue = 15.0, sku = "9470000015")
        every { productsRepository.products } returns MutableStateFlow(listOf(gomitas))
        val vm = createViewModel()
        coEvery { vales.resolveCheckoutScan("9470000015") } returns
            com.avoqado.pos.areatickets.data.AreaTicketScanData(type = "PRODUCT", code = "9470000015")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        val resultado = ventaConPremioMandandose(vm, respuesta)

        assertEquals(ScannedBarcodeResult.ProductFound(gomitas), vm.resolveScannedBarcode("9470000015"))

        respuesta.completeExceptionally(java.io.IOException("sin red"))
        resultado.await()
    }

    @Test
    fun `D10 los vales de un apartado restaurado no entran a la venta mientras se manda`() = runTest {
        // Codex D10 r1 #1: la restauración al entrar a Cobrar no pasa por el escaneo; si respondía durante el envío, sus vales
        // se proyectaban en la venta que se está yendo. Se quedan apartados y siguen las reglas de siempre (regla 8).
        val sesion = com.avoqado.pos.areatickets.data.AreaTicketSession(secureStorage)
        every { vales.session } returns sesion
        val vm = createViewModel()
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        val resultado = ventaConPremioMandandose(vm, respuesta)
        sesion.update("venue-1", apartadoConUnVale())

        vm.traerValesDeLaSesion()

        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })

        respuesta.completeExceptionally(java.io.IOException("sin red"))
        resultado.await()
    }

    @Test
    fun `D10 el vale que ya se estaba apartando al tocar Continuar entra y Pagar despues lo rechaza como siempre`() = runTest {
        // Codex D10 r2: el freno se activaba al tocar «Continuar», antes de esperar los escaneos en curso; este vale ya no se
        // proyectaba y la cuenta se iba sin él. El freno va desde la foto de la venta: lo leído antes entra y se rechaza la venta.
        val sesion = com.avoqado.pos.areatickets.data.AreaTicketSession(secureStorage)
        every { vales.session } returns sesion
        coEvery { vales.settings() } returns com.avoqado.pos.areatickets.data.AreaTicketSettingsData(
            venueId = "venue-1",
            areaTickets = com.avoqado.pos.areatickets.data.AreaTicketModuleSettings(entitled = true, enabled = true, allowMixedCart = true),
            terminal = com.avoqado.pos.areatickets.data.AreaTicketTerminalCapabilities(id = "t1", name = "Caja"),
            scaleIntegration = com.avoqado.pos.areatickets.data.ScaleIntegrationSettings(entitled = false, enabled = false),
        )
        coEvery { vales.resolveCheckoutScan("9470000015") } returns
            com.avoqado.pos.areatickets.data.AreaTicketScanData(type = "AREA_TICKET", code = "9470000015")
        val apartando = CompletableDeferred<Unit>()
        coEvery { vales.addTicket("9470000015") } coAnswers {
            apartando.await()
            apartadoConUnVale().also { sesion.update("venue-1", it) }
        }
        val vm = createViewModel()
        ventaDeAna(vm)
        val escaneo = async { vm.resolveScannedBarcode("9470000015") }
        runCurrent()
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()

        apartando.complete(Unit)

        assertEquals(ScannedBarcodeResult.AreaTicketsAdded(1), escaneo.await())
        assertEquals(ResultadoPagarDespues.Error(VALES_NO_PAGAR_DESPUES), resultado.await())
        assertEquals(listOf("Café", "Helado"), vm.cartState.value.items.map { it.name })
        assertTrue("nada se mandó", enviados.isEmpty())
    }

    private fun apartadoConUnVale() = com.avoqado.pos.areatickets.data.AreaTicketCheckout(
        id = "apartado-1", status = "OPEN", version = 1, expiresAt = "2999-01-01T00:00:00Z", createdAt = "2026-10-28T10:00:00Z",
        tickets = listOf(
            com.avoqado.pos.areatickets.data.AreaTicket(
                id = "t1", code = "9470000015", status = "OPEN",
                fulfillmentArea = com.avoqado.pos.areatickets.data.AreaTicketArea("area-1", "Barra", "PICKUP"),
                subtotal = "50.00", total = "50.00", issuedAt = "2026-10-28T10:00:00Z",
                lines = listOf(
                    com.avoqado.pos.areatickets.data.AreaTicketLine(
                        id = "l1", clientLineId = "c1", productNameSnapshot = "Helado", quantity = "1", unitPrice = "50.00", total = "50.00",
                    ),
                ),
            ),
        ),
        totals = com.avoqado.pos.areatickets.data.AreaTicketCheckoutTotals("50.00", "0.00", "50.00"),
    )

    @Test
    fun `A-4 la venta por recuperar pasa sola a Carritos guardados con su llave, sin mandar nada`() = runTest {
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }
        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        vm.addProduct(pan)
        copias.discoSano = false
        respuesta.complete(OrderRepository.RespuestaCruda(409, "application/json", null, correlationId = "cid", body = """{"message":"El precio cambió."}"""))
        resultado.await()
        val llave = fila.filas.value.single().id

        fila.mantenimientoLocal()
        assertEquals("sin disco sigue por recuperar", PayLaterRow.Estado.RECUPERAR, fila.filas.value.single().estado)
        copias.discoSano = true
        fila.mantenimientoLocal()

        assertTrue(fila.filas.value.isEmpty())
        val deAna = guardados.savedCarts.value.single()
        assertEquals(listOf("Café"), deAna.items.map { it.name })
        assertEquals("cli-1", deAna.attachedCustomerId)
        assertEquals(llave, deAna.llavePagarDespues)
        assertEquals(1, enviados.size)
    }

    @Test
    fun `A-5 si la llave no se puede escribir en la copia, no se sigue`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        copias.discoSano = false

        assertEquals(ResultadoPagarDespues.Error("No se pudo guardar la cuenta en el aparato. Intenta de nuevo."), vm.createPayLaterOrder("cli-1"))

        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
        coVerify(exactly = 0) { ordenes.enviarPagarDespues(any(), any()) }
        assertTrue(fila.filas.value.isEmpty())
    }

    @Test
    fun `A-7 con premio, una cuenta por otro importe tambien se dice`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Descuento", "FIXED_AMOUNT", 30.0))
        val anunciado = vm.cartState.value.totalCents
        responde(201, """{"success":true,"order":{"id":"ord-1","total":80.0,"stampReward":{"applied":true,"discountAmount":30.0}}}""")

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals(ResultadoPagarDespues.Aviso(pagarDespuesOtroImporte("Ana", 8000, anunciado)), resultado)
        assertTrue(fila.filas.value.isEmpty())
    }

    /**
     * hz:1c2e2347:D2 (Codex r2): un carrito con una membresía que armó otra persona (guardado, o tras «Cambiar usuario») no se cobra
     * sin `creditPacks:sell`: se cobraría y la entrega (`sell`) quedaría por revisar. Se frena ANTES de abrir el cobro.
     */
    @Test
    fun `una membresia en el carrito no se cobra sin permiso de vender`() = runTest {
        val vm = createViewModel()
        every { secureStorage.listaDePermisosVigente } returns true
        every { secureStorage.venuePermissions } returns listOf("orders:create", "creditPacks:read")
        vm.addProduct(cafe)
        assertNull("sin membresía no frena nada", vm.bloqueoPorMembresia())
        vm.addCreditPack(com.avoqado.pos.articles.data.model.CreditPack(id = "pack-1", name = "10 clases", price = 500.0))
        assertEquals(MEMBRESIA_SIN_PERMISO_DE_VENDER, vm.bloqueoPorMembresia())
        assertEquals("el carrito no se toca", 2, vm.cartState.value.items.size)
        every { secureStorage.venuePermissions } returns listOf("orders:create", "creditPacks:read", "creditPacks:sell")
        assertNull("con el permiso se cobra", vm.bloqueoPorMembresia())
    }

    @Test
    fun `los paquetes no se dejan para despues`() = runTest {
        val vm = createViewModel()
        vm.addCreditPack(com.avoqado.pos.articles.data.model.CreditPack(id = "pack-1", name = "10 clases", price = 500.0))
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals(
            ResultadoPagarDespues.Error("Los paquetes se cobran en el momento: no se pueden dejar para pagar después."),
            resultado,
        )
        assertEquals(2, vm.cartState.value.items.size)
        coVerify(exactly = 0) { ordenes.enviarPagarDespues(any(), any()) }
        assertNotNull(vm.selectedCustomer.value)
    }

    // Task10 F3: the active writer must retain original comp evidence, not only compare the total.
    private enum class RespuestaCortesia { CANONICA, SIN_ITEMS, MOTIVO_CAMBIADO }

    /** Only the HTTP transport is replaced; both writers and the response parser remain production code. */
    private inner class CortesiaActiva(val conPremio: Boolean = false) : AutoCloseable {
        var respuesta = RespuestaCortesia.CANONICA
        var sinConexion = false
        val enviados = mutableListOf<String>()
        var filasAlEnviar = emptyList<PayLaterRow>()
        var carritoAlEnviar: CartState? = null
        var copiaAlEnviar: com.avoqado.pos.pos.data.model.SavedCart? = null
        private val http = OkHttpClient.Builder().addInterceptor { chain -> contestar(chain.request()) }.build()
        val repository = OrderRepository(secureStorage, http).apply { baseUrl = "http://127.0.0.1:9/api/v1" }
        val queue = PayLaterQueue(disco.context, repository, secureStorage, guardados, mockk(relaxed = true))
            .apply { io = Dispatchers.Unconfined }
        val vm = createViewModel(repository = repository, cola = queue)
        val totalCents = if (conPremio) 1500 else 2000
        var totalCanonicoCents: Int? = totalCents
        var antesDeContestar: (() -> Unit)? = null
        val lineaCortesia: String

        init {
            vm.addProduct(cafe)
            lineaCortesia = vm.cartState.value.items.single().id
            vm.markItemAsCortesia(lineaCortesia, "Invitación")
            vm.addProduct(pan)
            assertTrue(vm.saveCurrentCart("Cortesía original de Ana"))
            vm.restoreSavedCart(guardados.savedCarts.value.single())
            vm.setSelectedCustomer("cli-1", "Ana")
            if (conPremio) assertTrue(vm.setPendingStampReward(
                com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Descuento", "FIXED_AMOUNT", 5.0)))
            assertEquals(totalCents, vm.cartState.value.totalCents)
            assertEquals(lineaCortesia, vm.cartState.value.items.single { it.isCortesia }.id)
        }

        private fun contestar(request: Request): Response {
            val raw = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
            enviados += raw
            filasAlEnviar = queue.filas.value
            carritoAlEnviar = vm.cartState.value
            copiaAlEnviar = guardados.savedCarts.value.singleOrNull()
            if (sinConexion) throw java.io.IOException("sin red")
            antesDeContestar?.invoke()
            val order = JSONObject().put("id", "ord-1")
            totalCanonicoCents?.let { order.put("total", it / 100.0) }
            if (respuesta != RespuestaCortesia.SIN_ITEMS) {
                order.put("items", JSONArray().put(JSONObject().put("externalId", lineaCortesia)
                    .put("isCortesia", true)
                    .put("cortesiaReason", if (respuesta == RespuestaCortesia.MOTIVO_CAMBIADO) "Otro motivo" else "Invitación")))
            }
            if (conPremio) order.put("stampReward", JSONObject().put("applied", true).put("discountAmount", 5.0))
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(201).message("Created")
                .body(JSONObject().put("success", true).put("order", order).toString()
                    .toResponseBody("application/json".toMediaType())).build()
        }

        fun comprobarCaptura(body: String) {
            val request = JSONObject(body)
            assertEquals(totalCents, request.getInt("total"))
            assertEquals("PAY_LATER", request.getString("paymentMethod"))
            val items = request.getJSONArray("items")
            val comp = (0 until items.length()).map { items.getJSONObject(it) }.single { it.optBoolean("isCortesia") }
            assertEquals(lineaCortesia, comp.getString("externalId"))
            assertEquals("Invitación", comp.getString("cortesiaReason"))
        }

        suspend fun comprobarFuente(original: PayLaterRow) {
            assertEquals("The original queue key must remain available for review", listOf(original.id), queue.filas.value.map { it.id })
            val actual = queue.filas.value.single()
            // Resolution metadata may change; every captured source field must remain byte exact.
            assertEquals(original, actual.copy(estado = original.estado, intentos = original.intentos,
                motivo = original.motivo, orderId = original.orderId, totalRegistradoCents = original.totalRegistradoCents))
            assertTrue("An existing account with unconfirmed comp evidence needs human review", actual.paraRevisar)
            assertEquals(1, queue.porRevisar.first())
            assertEquals("ord-1", actual.orderId)
            assertEquals("${CortesiaPersistida.AVISO} Folio: ord-1.", actual.motivo)
            assertEquals(actual.motivo, detalleDePagarDespues(actual))
        }

        override fun close() {
            vm.viewModelScope.cancel()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    private suspend fun cortesiaOnlineSinPrueba(respuesta: RespuestaCortesia) {
        CortesiaActiva().use { f ->
            f.respuesta = respuesta
            val resultado = f.vm.createPayLaterOrder("cli-1")
            val original = f.filasAlEnviar.single()
            f.comprobarCaptura(original.cuerpo)
            assertEquals(original.id, JSONObject(f.enviados.single()).getString("externalId"))
            f.comprobarFuente(original)
            assertFalse("A matching total alone must not report the original comp as created", resultado == ResultadoPagarDespues.Creada)
        }
    }

    private suspend fun cortesiaReplaySinPrueba(respuesta: RespuestaCortesia) {
        CortesiaActiva().use { f ->
            f.sinConexion = true
            assertTrue(f.vm.createPayLaterOrder("cli-1") is ResultadoPagarDespues.Aviso)
            val original = f.queue.filas.value.single()
            f.comprobarCaptura(original.cuerpo)
            assertEquals(PayLaterRow.Estado.PENDIENTE, original.estado)
            assertTrue(JSONObject(original.cuerpo).getBoolean("isOfflineReplay"))
            f.sinConexion = false; f.respuesta = respuesta
            f.queue.drenar()
            assertEquals(2, f.enviados.size)
            assertEquals(original.cuerpo, f.enviados.last())
            f.comprobarFuente(original)
        }
    }

    private suspend fun cortesiaPremioSinPrueba(respuesta: RespuestaCortesia) {
        CortesiaActiva(conPremio = true).use { f ->
            f.respuesta = respuesta
            val resultado = f.vm.createPayLaterOrder("cli-1")
            f.comprobarCaptura(f.enviados.single())
            assertEquals("rw1", JSONObject(f.enviados.single()).getString("stampRewardId"))
            assertTrue("Rewards never enter the replay queue", f.filasAlEnviar.isEmpty())
            assertTrue(f.queue.filas.value.isEmpty())
            assertTrue(disco.enDisco.isEmpty())
            assertEquals("Original reward sale must remain when its comp is not confirmed", f.carritoAlEnviar, f.vm.cartState.value)
            assertEquals(listOf(requireNotNull(f.copiaAlEnviar)), guardados.savedCarts.value)
            assertEquals(JSONObject(f.enviados.single()).getString("externalId"), f.vm.cartState.value.llavePagarDespues)
            assertFalse(resultado == ResultadoPagarDespues.Creada)
        }
    }

    @Test fun F3_online_con_total_igual_sin_items_conserva_fuente() = runTest { cortesiaOnlineSinPrueba(RespuestaCortesia.SIN_ITEMS) }
    @Test fun F3_online_con_total_igual_motivo_cambiado_conserva_fuente() = runTest { cortesiaOnlineSinPrueba(RespuestaCortesia.MOTIVO_CAMBIADO) }
    @Test fun F3_replay_con_total_igual_sin_items_conserva_fuente() = runTest { cortesiaReplaySinPrueba(RespuestaCortesia.SIN_ITEMS) }
    @Test fun F3_replay_con_total_igual_motivo_cambiado_conserva_fuente() = runTest { cortesiaReplaySinPrueba(RespuestaCortesia.MOTIVO_CAMBIADO) }
    @Test fun F3_premio_con_total_igual_sin_items_conserva_carrito_y_copia() = runTest { cortesiaPremioSinPrueba(RespuestaCortesia.SIN_ITEMS) }
    @Test fun F3_premio_con_total_igual_motivo_cambiado_conserva_carrito_y_copia() = runTest { cortesiaPremioSinPrueba(RespuestaCortesia.MOTIVO_CAMBIADO) }

    @Test fun F3_online_canonica_conserva_la_politica_de_aceptacion() = runTest {
        CortesiaActiva().use { f ->
            assertEquals(ResultadoPagarDespues.Creada, f.vm.createPayLaterOrder("cli-1"))
            f.comprobarCaptura(f.enviados.single())
            assertTrue(f.queue.filas.value.isEmpty()); assertTrue(guardados.savedCarts.value.isEmpty())
            assertTrue(f.vm.cartState.value.isEmpty)
        }
    }

    @Test fun F3_replay_canonica_retira_solo_la_misma_llave() = runTest {
        CortesiaActiva().use { f ->
            f.sinConexion = true
            assertTrue(f.vm.createPayLaterOrder("cli-1") is ResultadoPagarDespues.Aviso)
            val original = f.queue.filas.value.single()
            f.comprobarCaptura(original.cuerpo)
            val foreign = original.copy(id = "pay-later:foreign", venueId = "venue-other")
            assertTrue(f.queue.guardar(foreign))
            f.sinConexion = false
            f.queue.drenar()
            assertEquals(2, f.enviados.size)
            assertEquals(original.cuerpo, f.enviados.last())
            assertEquals(listOf(foreign), f.queue.filas.value); assertTrue(guardados.savedCarts.value.isEmpty())
        }
    }

    @Test fun F3_premio_canonica_no_encola_y_retira_fuente_y_premio_confirmados() = runTest {
        CortesiaActiva(conPremio = true).use { f ->
            assertEquals(ResultadoPagarDespues.Creada, f.vm.createPayLaterOrder("cli-1"))
            f.comprobarCaptura(f.enviados.single())
            assertTrue(f.filasAlEnviar.isEmpty()); assertTrue(f.queue.filas.value.isEmpty()); assertTrue(disco.enDisco.isEmpty())
            assertTrue(guardados.savedCarts.value.isEmpty()); assertTrue(f.vm.cartState.value.isEmpty)
            assertNull(f.vm.cartState.value.pendingStampRewardId); assertNull(f.vm.selectedCustomer.value)
            assertNull(f.vm.avisoDelPremio.value)
        }
    }

    private suspend fun cortesiaTotalSinPrueba(total: Int?, replay: Boolean = false, premio: Boolean = false) {
        CortesiaActiva(conPremio = premio).use { f ->
            if (replay) {
                f.sinConexion = true
                assertTrue(f.vm.createPayLaterOrder("cli-1") is ResultadoPagarDespues.Aviso)
                f.sinConexion = false
            }
            f.totalCanonicoCents = total
            if (replay) {
                val original = f.queue.filas.value.single()
                f.queue.drenar()
                f.comprobarFuente(original)
            } else {
                val resultado = f.vm.createPayLaterOrder("cli-1")
                if (premio) {
                    assertEquals(ResultadoPagarDespues.Error("${CortesiaPersistida.AVISO} Folio: ord-1."), resultado)
                    assertEquals(f.carritoAlEnviar, f.vm.cartState.value)
                    assertEquals(listOf(requireNotNull(f.copiaAlEnviar)), guardados.savedCarts.value)
                    assertTrue(f.queue.filas.value.isEmpty()); assertTrue(disco.enDisco.isEmpty())
                } else {
                    f.comprobarFuente(f.filasAlEnviar.single())
                    assertTrue(resultado is ResultadoPagarDespues.Aviso)
                }
            }
        }
    }

    @Test fun F3_online_canonica_mayor_no_autovalida_el_total() = runTest { cortesiaTotalSinPrueba(2100) }
    @Test fun F3_online_canonica_sin_total_conserva_fuente() = runTest { cortesiaTotalSinPrueba(null) }
    @Test fun F3_replay_canonica_mayor_conserva_fuente() = runTest { cortesiaTotalSinPrueba(2100, replay = true) }
    @Test fun F3_replay_canonica_sin_total_conserva_fuente() = runTest { cortesiaTotalSinPrueba(null, replay = true) }
    @Test fun F3_premio_canonica_mayor_conserva_carrito() = runTest { cortesiaTotalSinPrueba(1600, premio = true) }
    @Test fun F3_premio_canonica_sin_total_conserva_carrito() = runTest { cortesiaTotalSinPrueba(null, premio = true) }

    @Test fun F3_online_canonica_menor_conserva_el_aviso_anterior() = runTest {
        CortesiaActiva().use { f ->
            f.totalCanonicoCents = 1900
            assertEquals(ResultadoPagarDespues.Aviso(pagarDespuesOtroImporte("Ana", 1900, 2000)), f.vm.createPayLaterOrder("cli-1"))
            assertTrue(f.queue.filas.value.isEmpty()); assertTrue(guardados.savedCarts.value.isEmpty())
        }
    }

    @Test fun F3_replay_canonica_menor_conserva_revision_de_importe() = runTest {
        CortesiaActiva().use { f ->
            f.sinConexion = true
            assertTrue(f.vm.createPayLaterOrder("cli-1") is ResultadoPagarDespues.Aviso)
            val original = f.queue.filas.value.single()
            f.sinConexion = false; f.totalCanonicoCents = 1900
            f.queue.drenar()
            val actual = f.queue.filas.value.single()
            assertEquals(original.cuerpo, actual.cuerpo); assertEquals(original.id, actual.id)
            assertEquals(PayLaterRow.Estado.REVISAR, actual.estado)
            assertEquals(1900, actual.totalRegistradoCents); assertNull(actual.motivo)
            assertEquals("Se registró por \$19.00, no por \$20.00", detalleDePagarDespues(actual))
        }
    }

    @Test fun F3_premio_canonica_menor_conserva_el_aviso_anterior_y_no_encola() = runTest {
        CortesiaActiva(conPremio = true).use { f ->
            f.totalCanonicoCents = 1400
            assertEquals(ResultadoPagarDespues.Aviso(pagarDespuesOtroImporte("Ana", 1400, 1500)), f.vm.createPayLaterOrder("cli-1"))
            assertTrue(f.queue.filas.value.isEmpty()); assertTrue(guardados.savedCarts.value.isEmpty())
            assertTrue(disco.enDisco.isEmpty()); assertTrue(f.vm.cartState.value.isEmpty)
        }
    }

    @Test fun F3_contexto_nuevo_no_cambia_el_esperado_ni_la_sucursal_de_la_fuente_capturada() = runTest {
        CortesiaActiva().use { f ->
            f.totalCanonicoCents = 2500 // Mayor que la captura original de 2000, aunque la venta nueva muestra 10000.
            f.antesDeContestar = {
                every { secureStorage.venueId } returns "venue-otra"
                f.queue.alCambiarLaSesion()
                f.vm.addProduct(cafe)
            }
            assertTrue(f.vm.createPayLaterOrder("cli-1") is ResultadoPagarDespues.Aviso)
            val original = f.filasAlEnviar.single(); val actual = f.queue.filas.value.single()
            assertEquals(original.cuerpo, actual.cuerpo); assertEquals(original.id, actual.id)
            assertEquals("venue-1", actual.venueId); assertEquals(2000, actual.totalEsperadoCents)
            assertEquals(PayLaterRow.Estado.REVISAR, actual.estado)
            assertEquals(0, f.queue.porRevisar.first())
            assertEquals(10000, f.vm.cartState.value.totalCents)
        }
    }

    @Test fun current_PAY_LATER_preserves_captured_type_actor_and_identical_replay_body() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setOrderType("TAKEOUT")
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers {
            enviados += secondArg<String>()
            assertEquals("venue-1", firstArg<String>())
            every { secureStorage.venueId } returns "venue-2"
            every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-2"
            vm.setOrderType("DELIVERY")
            throw java.io.IOException("sin red")
        }
        assertTrue(vm.createPayLaterOrder("cli-1") is ResultadoPagarDespues.Aviso)
        val source = fila.filas.value.single()
        assertEquals("venue-1", source.venueId); assertEquals("staff-1", source.staffId)
        val online = JSONObject(enviados.single())
        assertEquals(source.id, online.getString("externalId"))
        assertEquals("staff-1", online.getString("staffId"))
        assertEquals("cli-1", online.getString("customerId"))
        assertEquals("PAY_LATER", online.getString("paymentMethod"))
        every { secureStorage.venueId } returns "venue-1"
        fila.alCambiarLaSesion()
        responde(201, creada(100.0))
        fila.drenar()
        assertEquals(2, enviados.size)
        assertEquals(source.cuerpo, enviados.last())
        assertEquals("staff-1", JSONObject(enviados.last()).getString("staffId"))
        assertEquals(source.id, JSONObject(enviados.last()).getString("externalId"))
        assertTrue(fila.filas.value.isEmpty())
        assertEquals("TAKEOUT", online.getString("orderType"))
        assertEquals("TAKEOUT", JSONObject(enviados.last()).getString("orderType"))
    }

    @Test fun current_PAY_LATER_reward_preserves_the_type_captured_before_the_response() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setOrderType("DELIVERY")
        assertTrue(vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Descuento", "FIXED_AMOUNT", 30.0)))
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers {
            enviados += secondArg<String>()
            every { secureStorage.selectedStaffIdForCurrentVenue } returns "staff-2"
            vm.setOrderType("TAKEOUT")
            OrderRepository.RespuestaCruda(201, "application/json", null,
                """{"success":true,"order":{"id":"ord-1","total":70.0,"stampReward":{"applied":true,"discountAmount":30.0}}}""")
        }
        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))
        assertTrue(fila.filas.value.isEmpty()); assertTrue(disco.enDisco.isEmpty())
        val captured = JSONObject(enviados.single())
        assertEquals("PAY_LATER", captured.getString("paymentMethod"))
        assertEquals("staff-1", captured.getString("staffId"))
        assertEquals("rw1", captured.getString("stampRewardId"))
        assertEquals("DELIVERY", captured.getString("orderType"))
    }

    // ── Tarjetas de regalo 1b sobre el «Pagar después» nuevo (unión con develop, 28-oct) ──

    /** Una venta de tarjeta que espera recuperar su entrega frena guardar, vaciar y diferir (1b, R4 del cobro con saldo). */
    private fun entregaDeTarjetaSinConfirmar() {
        val solicitud = com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta(tipo = "GIFT_CARD_REDEEM", llave = "entrega",
            venueId = "venue-1", creadaEn = 1, cuerpo = "", nuevaCuenta = true, porRecuperar = true, foto = "{}")
        val raw = com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.reservarEntrega(
            com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.agregar(null, solicitud), "entrega")
        assertNotNull(raw)
        every { secureStorage.giftCardRequestsJson } returns raw
    }

    @Test
    fun `tarjetas - con una entrega de tarjeta sin confirmar, Pagar despues no manda ni saca la venta del carrito`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        entregaDeTarjetaSinConfirmar()
        responde(201, creada(100.0))
        val antes = vm.cartState.value

        val resultado = vm.createPayLaterOrder("cli-1")

        assertEquals(ResultadoPagarDespues.Error(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.NO_SE_PUDO_RECUPERAR), resultado)
        assertTrue(enviados.isEmpty())
        assertTrue(disco.guardado.isEmpty())
        assertEquals(antes, vm.cartState.value)
    }

    @Test
    fun `tarjetas - con premio y sin respuesta, la venta que se queda en el carrito queda marcada desde antes de mandarse`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Café gratis", "FIXED_AMOUNT", 30.0))
        var marcadaAlMandar: String? = null
        coEvery { ordenes.enviarPagarDespues(any(), any()) } answers {
            marcadaAlMandar = vm.cartState.value.creacionIncierta
            throw java.net.SocketTimeoutException("sin respuesta")
        }

        assertTrue(vm.createPayLaterOrder("cli-1") is ResultadoPagarDespues.Error)

        val llave = vm.cartState.value.llavePagarDespues
        assertNotNull(llave)
        assertEquals("se marca ANTES de mandar", llave, marcadaAlMandar)
        assertEquals("sin saber si se creó, el saldo de tarjeta no se ofrece para esta venta", llave, vm.cartState.value.creacionIncierta)
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
    }

    @Test
    fun `tarjetas - con premio y rechazo definitivo, la marca se limpia`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Café gratis", "FIXED_AMOUNT", 30.0))
        responde(404, """{"message":"Cliente no encontrado"}""")

        assertEquals(ResultadoPagarDespues.Error("Cliente no encontrado"), vm.createPayLaterOrder("cli-1"))

        assertEquals(1, enviados.size)
        assertNull(vm.cartState.value.creacionIncierta)
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
    }

    @Test
    fun `D3 con premio, el 404 en JSON de un intermediario no limpia la marca - no se sabe si la cuenta se creo`() = runTest {
        // hz:77672fb6:D3: sin el X-Correlation-ID del SERVIDOR, el 404 lo contestó un proxy: igual que sin respuesta.
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Café gratis", "FIXED_AMOUNT", 30.0))
        coEvery { ordenes.enviarPagarDespues(any(), any()) } answers {
            enviados += secondArg<String>()
            OrderRepository.RespuestaCruda(404, "application/json", null, """{"message":"Not Found"}""", correlationId = null)
        }

        assertEquals(ResultadoPagarDespues.Error(PAGAR_DESPUES_PREMIO_SIN_RED), vm.createPayLaterOrder("cli-1"))

        val llave = vm.cartState.value.llavePagarDespues
        assertNotNull("la venta conserva su llave", llave)
        assertEquals("sin saber si se creó, el saldo de tarjeta no se ofrece para esta venta", llave, vm.cartState.value.creacionIncierta)
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
    }

    @Test
    fun `tarjetas - sin premio la venta sale del carrito antes de mandarse y el carrito no queda marcado`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        sinRed()

        vm.createPayLaterOrder("cli-1")

        assertTrue(vm.cartState.value.isEmpty)
        assertNull(vm.cartState.value.creacionIncierta)
    }

    @Test
    fun `D5 la venta con cupon nunca entra a la fila, y sin red se queda en el carrito con su cupon`() = runTest {
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.applyOrderDiscount(com.avoqado.pos.pos.data.model.Discount(id = "coupon_c", name = "Diez (DESC10)", value = 10.0, couponCode = "DESC10"))
        val respuesta = CompletableDeferred<OrderRepository.RespuestaCruda>()
        coEvery { ordenes.enviarPagarDespues(any(), any()) } coAnswers { enviados += secondArg<String>(); respuesta.await() }

        val resultado = async { vm.createPayLaterOrder("cli-1") }
        runCurrent()
        assertTrue("ni siquiera mientras se manda", disco.guardado.isEmpty())
        respuesta.completeExceptionally(java.io.IOException("sin red"))

        assertEquals(ResultadoPagarDespues.Error(PAGAR_DESPUES_CUPON_SIN_RED), resultado.await())
        assertTrue(disco.guardado.isEmpty())
        assertTrue("el cuerpo lleva el cupón", enviados.single().contains("\"couponCode\":\"DESC10\""))
        assertEquals(listOf("Café"), vm.cartState.value.items.map { it.name })
        assertEquals("DESC10", vm.cartState.value.couponCode)
    }

    // ── hz:f0195707:D2: el código de quien recomendó viaja con la cuenta ─────────────────────────

    private fun validaReferidos() {
        coEvery { validarReferido(any(), any(), any()) } returns
            Result.success(com.avoqado.pos.referrals.domain.model.ValidationResult.Valid("Beto", 15, "c-beto"))
    }

    private fun CartViewModel.conCodigo(codigo: String) { onReferralCodeChange(codigo); validateReferralCode() }

    private fun codigoEn(cuerpo: String) = JSONObject(cuerpo).optString("referralCode")

    @Test
    fun `D2 Pagar despues manda el codigo del referido, en linea y en la fila sin red`() = runTest {
        validaReferidos()
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.conCodigo("BETO-2026")
        sinRed()

        vm.createPayLaterOrder("cli-1")

        val guardada = fila.filas.value.single()
        assertEquals("BETO-2026", codigoEn(enviados.single()))
        assertEquals("BETO-2026", codigoEn(guardada.cuerpo))
        for (cuerpo in listOf(enviados.single(), guardada.cuerpo)) {
            assertEquals("cli-1", JSONObject(cuerpo).getString("customerId"))
            assertEquals("staff-1", JSONObject(cuerpo).getString("staffId"))
        }
        assertNull("la venta siguiente nace sin él", vm.cartState.value.referido)
    }

    /** Error ya quemado en la terminal: es la MISMA venta con el código nuevo; con otra llave quedaban dos cuentas por cobrar. */
    @Test
    fun `D2 respuesta perdida y otro codigo - la misma llave con el codigo nuevo`() = runTest {
        validaReferidos()
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.conCodigo("BETO-2026")
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Un café gratis", "FREE_PRODUCT", null))
        sinRed()
        vm.createPayLaterOrder("cli-1")
        assertFalse("con premio la venta se queda en el carrito", vm.cartState.value.isEmpty)

        vm.clearReferral()
        vm.conCodigo("CARO-2026")
        vm.createPayLaterOrder("cli-1")

        assertEquals(listOf("BETO-2026", "CARO-2026"), enviados.map(::codigoEn))
        assertEquals(1, enviados.map { JSONObject(it).getString("externalId") }.toSet().size)
    }

    /** Codex r1 #3: el SERVIDOR ya guardó el de antes; sin decirle que se quitó, quien recomendó sumaba sin que tocara. */
    @Test
    fun `D2 respuesta perdida y codigo quitado - la misma llave le dice al SERVIDOR que ya no hay referido`() = runTest {
        validaReferidos()
        val vm = createViewModel()
        ventaDeAna(vm)
        vm.conCodigo("BETO-2026")
        vm.setPendingStampReward(com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Un café gratis", "FREE_PRODUCT", null))
        sinRed()
        vm.createPayLaterOrder("cli-1")

        vm.clearReferral()
        vm.createPayLaterOrder("cli-1")

        val segunda = JSONObject(enviados.last())
        assertTrue("viaja vacío, no se omite", segunda.has("referralCode"))
        assertEquals("", segunda.getString("referralCode"))
        assertEquals(1, enviados.map { JSONObject(it).getString("externalId") }.toSet().size)
    }

    /** El descuento del referido no vuelve sin validarse en vivo; su código tampoco. */
    @Test
    fun `D2 un carrito guardado y restaurado vuelve sin el codigo ni su descuento`() = runTest {
        validaReferidos()
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.conCodigo("BETO-2026")
        assertTrue(vm.saveCurrentCart("Ana"))
        vm.restoreSavedCart(guardados.savedCarts.value.single())
        responde(201, creada(100.0))

        assertNull(vm.cartState.value.referido)
        assertNull(vm.cartState.value.orderDiscount)
        vm.createPayLaterOrder("cli-1")
        assertFalse(JSONObject(enviados.single()).has("referralCode"))
    }

    @Test
    fun `D2 un rechazo devuelve la venta al carrito con su referido`() = runTest {
        validaReferidos()
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.conCodigo("BETO-2026")
        responde(409, """{"message":"Algo cambió"}""")

        vm.createPayLaterOrder("cli-1")

        assertEquals("BETO-2026", vm.cartState.value.referido?.codigo)
        assertTrue(vm.referralValidation.value is com.avoqado.pos.referrals.presentation.ReferralCaptureUiState.Valid)
    }

    /** Codex r2 #6: «Pagar después» con el código todavía validándose y un rechazo: nadie terminaría ese «Validando». */
    @Test
    fun `D2 un rechazo mientras se validaba devuelve la tarjeta lista para validar otra vez`() = runTest {
        coEvery { validarReferido(any(), any(), any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        val vm = createViewModel()
        vm.addProduct(cafe)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.conCodigo("BETO-2026")
        assertEquals(com.avoqado.pos.referrals.presentation.ReferralCaptureUiState.Validating, vm.referralValidation.value)
        responde(409, """{"message":"Algo cambió"}""")

        vm.createPayLaterOrder("cli-1")

        assertEquals("BETO-2026", vm.referralCode.value)
        assertEquals(com.avoqado.pos.referrals.presentation.ReferralCaptureUiState.Idle, vm.referralValidation.value)
    }

    /** 🔴 DINERO (Codex r3 y r4): el SERVIDOR sí creó la cuenta de Ana y su respuesta se perdió; con Bea contesta la de Ana. */
    @Test
    fun `D14 tras perder la respuesta la cuenta de Ana no se da por enviada a nombre de Bea`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount("Compostura", 10_000)
        vm.setSelectedCustomer("cli-1", "Ana")
        vm.applyOrderDiscount(com.avoqado.pos.pos.data.model.Discount(id = "coupon_c", name = "Diez (DESC10)", value = 10.0, couponCode = "DESC10"))
        sinRed()
        assertEquals(ResultadoPagarDespues.Error(PAGAR_DESPUES_CUPON_SIN_RED), vm.createPayLaterOrder("cli-1"))

        responde(201, """{"success":true,"order":{"id":"ord-1","orderNumber":"ORD-7","total":90.0,"otherCustomer":{"name":"Ana","orderNumber":"ORD-7"}}}""")
        vm.setSelectedCustomer("cli-2", "Bea")
        assertEquals(ResultadoPagarDespues.Error(com.avoqado.pos.payment.data.cuentaDeOtroCliente(com.avoqado.pos.payment.data.model.DeOtroCliente("Ana", "ORD-7"))), vm.createPayLaterOrder("cli-2"))
        assertEquals("la venta sigue en el carrito", 9_000, vm.cartState.value.totalCents)

        responde(201, """{"success":true,"order":{"id":"ord-1","orderNumber":"ORD-7","total":90.0}}""")
        vm.setSelectedCustomer("cli-1", "Ana")
        assertEquals(ResultadoPagarDespues.Creada, vm.createPayLaterOrder("cli-1"))
        assertTrue(vm.cartState.value.isEmpty)
    }

    /** Sin cupón va por la fila: tampoco dice «enviada», y su fila queda por revisar con el motivo. */
    @Test
    fun `D14 por la fila la cuenta que ya era de Ana queda por revisar`() = runTest {
        val vm = createViewModel()
        vm.addCustomAmount("Compostura", 10_000)
        vm.setSelectedCustomer("cli-2", "Bea")
        responde(201, """{"success":true,"order":{"id":"ord-1","orderNumber":"ORD-7","total":100.0,"otherCustomer":{"name":"Ana","orderNumber":"ORD-7"}}}""")
        val aviso = com.avoqado.pos.payment.data.cuentaDeOtroCliente(com.avoqado.pos.payment.data.model.DeOtroCliente("Ana", "ORD-7"))
        assertEquals(ResultadoPagarDespues.Aviso(aviso), vm.createPayLaterOrder("cli-2"))
        assertEquals(PayLaterRow.Estado.REVISAR to aviso, fila.filas.value.single().let { it.estado to it.motivo })
    }
}
