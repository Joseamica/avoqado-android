package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.areatickets.data.AreaTicket
import com.avoqado.pos.areatickets.data.AreaTicketArea
import com.avoqado.pos.areatickets.data.AreaTicketCheckout
import com.avoqado.pos.areatickets.data.AreaTicketCheckoutTotals
import com.avoqado.pos.areatickets.data.AreaTicketEnvelope
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.areatickets.data.AreaTicketRepository
import com.avoqado.pos.areatickets.data.AreaTicketSession
import com.avoqado.pos.areatickets.data.CAMBIO_DE_VALES_SIN_CONFIRMAR
import com.avoqado.pos.areatickets.data.CheckoutData
import com.avoqado.pos.areatickets.data.PiezasDelRenglonRequest
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.DiscountsRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.SavedCart
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

/**
 * hz:310453f8:D2 (founder, 22-dic): en la caja se quita un solo producto de un vale, o se le bajan piezas, sin que se vaya el vale
 * completo. El SERVIDOR de estas pruebas guarda el vale de verdad: cada llamada cambia lo que contesta la siguiente.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QuitarDelValeTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val api = mockk<ApiService>()
    private val session = AreaTicketSession(secureStorage)
    private val vales = AreaTicketRepository(api = api, secureStorage = secureStorage, session = session, payloadCache = mockk(relaxed = true))
    private val productsRepository = mockk<ProductsRepository>(relaxed = true)
    private val discountsRepository = mockk<DiscountsRepository>(relaxed = true)
    private val savedCartsRepository = mockk<SavedCartsRepository>(relaxed = true)
    private val authRepository = mockk<AuthRepository>(relaxed = true)
    private val staffRepository = mockk<StaffRepository>(relaxed = true)

    private val jamon = Renglon("jamon", "Jamón", piezas = 1, emitidas = 1, pieza = null, total = 16_900)
    private val bolillo = Renglon("bolillo", "Bolillo", piezas = 10, emitidas = 10, pieza = 700)
    private val queso = Renglon("queso", "Queso", piezas = 1, emitidas = 1, pieza = 5_000)
    private val servidor = Servidor(mutableMapOf("v1" to listOf(jamon, bolillo, queso)))

    @Before
    fun setup() {
        every { productsRepository.products } returns MutableStateFlow<List<Product>>(emptyList())
        every { productsRepository.categories } returns MutableStateFlow<List<ProductCategory>>(emptyList())
        every { productsRepository.isLoading } returns MutableStateFlow(false)
        every { savedCartsRepository.savedCarts } returns MutableStateFlow<List<SavedCart>>(emptyList())
        every { discountsRepository.discounts } returns MutableStateFlow<List<Discount>>(emptyList())
        every { authRepository.venueSwitched } returns MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { secureStorage.venueId } returns VENUE
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
        coEvery { api.setAreaTicketLineQuantity(VENUE, "S", any(), any(), any()) } coAnswers {
            servidor.piezas(arg(2), arg(3), arg<PiezasDelRenglonRequest>(4).quantity)
        }
        coEvery { api.removeAreaTicketFromCheckout(VENUE, "S", any(), any()) } coAnswers { servidor.quitar(arg(2)) }
    }

    // MARK: - lo normal

    @Test
    fun `quitar un producto deja los demas del vale en la cuenta, con su importe`() = runTest {
        val vm = caja()
        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        advanceUntilIdle()

        assertEquals(listOf("Bolillo" to 7_000, "Queso" to 5_000), vm.cuenta())
        assertEquals("Quitaste Jamón", vm.deshacerVales.value?.texto)
        assertFalse(vm.hayConsultasDeCodigo)
        assertNull(vm.avisoDeVales.value)
    }

    @Test
    fun `bajar piezas deja las que dijo la cajera, y Deshacer las regresa`() = runTest {
        val vm = caja()
        vm.cambiarVales(listOf(vm.renglon("Bolillo").quedarCon(8)))
        advanceUntilIdle()
        assertEquals(5_600, vm.cuenta().toMap()["Bolillo"])
        assertEquals(8, vm.renglon("Bolillo").piezas)
        assertEquals(10, vm.renglon("Bolillo").emitidas)
        assertEquals("Dejaste 8 de Bolillo", vm.deshacerVales.value?.texto)
        assertTrue(vm.cartState.value.items.first { it.name == "Bolillo" }.subtitle!!.endsWith(" · Cantidad 8"))

        vm.deshacerCambioDeVales()
        advanceUntilIdle()
        assertEquals(7_000, vm.cuenta().toMap()["Bolillo"])
        assertNull("Deshacer no ofrece otro Deshacer", vm.deshacerVales.value)
    }

    @Test
    fun `mientras contesta el SERVIDOR el cobro espera y el doble toque no manda otro`() = runTest {
        val vm = caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } coAnswers {
            respuesta.await(); servidor.piezas(arg(2), arg(3), 0)
        }
        var terminados = 0
        val quitar = { vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)), alTerminar = { terminados++ }) }
        quitar(); quitar()
        runCurrent()

        assertNull("el doble toque no regaña", vm.avisoDeVales.value)
        assertTrue(vm.cambiandoVales.value)
        assertTrue("el cobro no se abre", vm.hayConsultasDeCodigo)
        assertEquals("el segundo toque no espera nada", 1, terminados)

        respuesta.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.cambiandoVales.value)
        assertEquals(2, terminados)
        coVerify(exactly = 1) { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) }
    }

    /** Auditoría r1 N1: «Cancelar productos» se cerraba como si todo se hubiera quitado. */
    @Test
    fun `otro cambio mientras contesta el SERVIDOR no se hace y lo dice`() = runTest {
        val vm = caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } coAnswers {
            respuesta.await(); servidor.piezas(arg(2), arg(3), 0)
        }
        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        runCurrent()
        vm.quitarMarcados(setOf(vm.renglon("Queso").itemId))
        assertEquals(CAMBIO_DE_VALES_EN_CURSO, vm.avisoDeVales.value)

        respuesta.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("Bolillo" to 7_000, "Queso" to 5_000), vm.cuenta())
        coVerify(exactly = 1) { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `quitar lo ultimo del vale lo saca de la venta, y Deshacer lo pide otra vez por su codigo`() = runTest {
        servidor.vales["v1"] = listOf(queso)
        val vm = caja()
        servidor.escaneable(api, "v1")
        vm.cambiarVales(listOf(vm.renglon("Queso").quedarCon(0)))
        advanceUntilIdle()
        assertTrue(vm.cartState.value.isEmpty)
        assertEquals("Quitaste Queso", vm.deshacerVales.value?.texto)

        vm.deshacerCambioDeVales()
        advanceUntilIdle()
        assertEquals(listOf("Queso" to 5_000), vm.cuenta())
    }

    @Test
    fun `el vale completo se quita despues de haber quitado uno, y Deshacer trae lo que le quedaba`() = runTest {
        val vm = caja()
        servidor.escaneable(api, "v1")
        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        advanceUntilIdle()
        vm.quitarPorElCajero(vm.renglon("Queso").itemId)
        advanceUntilIdle()
        assertTrue(vm.cartState.value.isEmpty)
        assertEquals("Quitaste el vale ${codigo("v1")} (2 productos)", vm.deshacerVales.value?.texto)

        vm.deshacerCambioDeVales()
        advanceUntilIdle()
        assertEquals(listOf("Bolillo" to 7_000, "Queso" to 5_000), vm.cuenta())
    }

    // MARK: - «Cancelar productos»

    @Test
    fun `Cancelar productos quita solo lo marcado, de dos vales y uno suelto`() = runTest {
        servidor.vales["v2"] = listOf(Renglon("concha", "Concha", 1, 1, 1_200), Renglon("dona", "Dona", 1, 1, 1_500))
        val vm = caja()
        vm.addCustomAmount(name = "Bolsa", amountCents = 200)
        val suelto = vm.cartState.value.items.single { !it.locked }.id

        vm.quitarMarcados(setOf(suelto, vm.renglon("Jamón").itemId, vm.renglon("Concha").itemId, vm.renglon("Dona").itemId))
        advanceUntilIdle()

        assertEquals(listOf("Bolillo" to 7_000, "Queso" to 5_000), vm.cuenta())
        // Los suyos: «Bolsa» también se quitó, pero «Deshacer» sólo regresa lo de los vales.
        assertEquals("Quitaste 3 productos de vales", vm.deshacerVales.value?.texto)
        // Los dos del segundo vale: una sola llamada, por el vale completo.
        coVerify(exactly = 1) { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { api.removeAreaTicketFromCheckout(any(), any(), "v2", any()) }
    }

    @Test
    fun `si se cae la red a la mitad se detiene, dice cuales siguen y Deshacer regresa solo lo que si se quito`() = runTest {
        val vm = caja()
        coEvery { api.setAreaTicketLineQuantity(VENUE, "S", "v1", "bolillo", any()) } throws IOException("sin red")

        vm.quitarMarcados(setOf(vm.renglon("Jamón").itemId, vm.renglon("Bolillo").itemId))
        advanceUntilIdle()

        assertEquals(listOf("Bolillo" to 7_000, "Queso" to 5_000), vm.cuenta())
        assertEquals("$CAMBIO_DE_VALES_SIN_CONFIRMAR Siguen en la cuenta: Bolillo.", vm.avisoDeVales.value)
        assertEquals("Quitaste Jamón", vm.deshacerVales.value?.texto)
    }

    // MARK: - lo que lee la cajera cuando no se pudo

    @Test
    fun `sin red el producto sigue en la cuenta y lo dice, tambien al quitar el vale completo`() = runTest {
        val vm = caja()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } throws IOException("sin red")
        coEvery { api.removeAreaTicketFromCheckout(any(), any(), any(), any()) } throws IOException("sin red")

        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        advanceUntilIdle()
        assertEquals(CAMBIO_DE_VALES_SIN_CONFIRMAR, vm.avisoDeVales.value)

        vm.consumeAvisoDeVales()
        vm.quitarPorElCajero(vm.renglon("Jamón").itemId)
        advanceUntilIdle()
        assertEquals(CAMBIO_DE_VALES_SIN_CONFIRMAR, vm.avisoDeVales.value)
        assertEquals(3, vm.cuenta().size)
        assertNull(vm.deshacerVales.value)
        assertFalse(vm.hayConsultasDeCodigo)
    }

    @Test
    fun `sin red al Deshacer, la franja se queda para intentarlo otra vez`() = runTest {
        val vm = caja()
        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        advanceUntilIdle()
        servidor.sinRed = true
        vm.deshacerCambioDeVales()
        advanceUntilIdle()
        assertEquals(CAMBIO_DE_VALES_SIN_CONFIRMAR, vm.avisoDeVales.value)
        assertEquals("Quitaste Jamón", vm.deshacerVales.value?.texto)

        servidor.sinRed = false
        vm.deshacerCambioDeVales()
        advanceUntilIdle()
        assertEquals(3, vm.cuenta().size)
    }

    @Test
    fun `el cobro ya habia empezado y no tiene pagos - se suelta y pide volver a escanear`() = runTest {
        val vm = caja()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } throws rechazo("CHECKOUT_SESSION_FROZEN")
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } coAnswers { ok(servidor.venta().copy(status = "CANCELLED")) }

        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        advanceUntilIdle()

        assertEquals(COBRO_DE_VALES_SOLTADO, vm.avisoDeVales.value)
        assertTrue(vm.cartState.value.isEmpty)
        assertNull(session.current())
    }

    // MARK: - hz:afea9bc6:D2 (Codex r4 #1): un cobro que no se pudo soltar al salir no recibe dinero otra vez

    private fun cuentaArmada() = session.updateIf("S", VENUE, servidor.venta().copy(status = "MATERIALIZED",
        order = com.avoqado.pos.areatickets.data.AreaTicketCheckoutOrder(id = "o", orderNumber = "1", paymentStatus = "PENDING", status = "PENDING", paidAmount = "0.00", remainingBalance = "289.00", total = "289.00")))

    @Test
    fun `cobrar o dividir con la cuenta que armo otro cobro la suelta antes de abrirlo`() = runTest {
        val vm = caja()
        assertFalse("sin armar, el cobro abre como siempre", vm.detenerCobroPorValesArmados())
        cuentaArmada()
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } coAnswers { ok(servidor.venta().copy(status = "CANCELLED")) }

        assertTrue(vm.detenerCobroPorValesArmados())
        advanceUntilIdle()

        assertEquals(COBRO_DE_VALES_SOLTADO, vm.avisoDeVales.value)
        assertTrue(vm.cartState.value.isEmpty)
        assertFalse(vm.hayConsultasDeCodigo)
        assertFalse("ya se puede cobrar lo demás", vm.detenerCobroPorValesArmados())
    }

    @Test
    fun `sin internet tampoco se abre el cobro y los vales siguen en la cuenta`() = runTest {
        val vm = caja()
        cuentaArmada()
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } throws IOException("sin red")

        assertTrue(vm.detenerCobroPorValesArmados())
        advanceUntilIdle()

        assertTrue(vm.avisoDeVales.value!!.contains("conexión"))
        assertEquals(3, vm.cuenta().size)
        assertTrue("sigue detenido", vm.detenerCobroPorValesArmados())
    }

    @Test
    fun `el cobro ya habia empezado y si tiene un pago - no se suelta y pide cobrar su saldo`() = runTest {
        val vm = caja()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } throws rechazo("CHECKOUT_SESSION_FROZEN")
        coEvery { api.cancelAreaTicketCheckout(VENUE, "S", any()) } throws rechazo("CHECKOUT_HAS_PAYMENT")
        coEvery { api.getAreaTicketCheckout(VENUE, "S") } coAnswers {
            ok(servidor.venta().copy(status = "PARTIALLY_PAID", order = com.avoqado.pos.areatickets.data.AreaTicketCheckoutOrder(id = "o", orderNumber = "1", paymentStatus = "PARTIAL", status = "PENDING", paidAmount = "100.00", remainingBalance = "189.00", total = "289.00")))
        }

        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        advanceUntilIdle()

        assertEquals(com.avoqado.pos.payment.presentation.VALES_CON_ABONO, vm.avisoDeVales.value)
        assertEquals("S", session.current()?.id)
        // La copia ya sabe del pago: el siguiente intento ni lo pide.
        vm.consumeAvisoDeVales()
        vm.cambiarVales(listOf(vm.renglon("Queso").quedarCon(0)))
        advanceUntilIdle()
        assertEquals(com.avoqado.pos.payment.presentation.VALES_CON_ABONO, vm.avisoDeVales.value)
        coVerify(exactly = 1) { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `la sesion vencio con la ventana abierta - los vales salen y pide volver a escanear`() = runTest {
        val vm = caja()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } throws rechazo("CHECKOUT_SESSION_STALE")
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "S", any()) } coAnswers { ok(servidor.venta().copy(status = "EXPIRED")) }

        vm.quitarMarcados(setOf(vm.renglon("Jamón").itemId, vm.renglon("Bolillo").itemId))
        advanceUntilIdle()

        assertTrue(vm.avisoDeVales.value!!.startsWith("El cobro de estos vales quedó abierto demasiado tiempo y venció."))
        assertFalse(vm.avisoDeVales.value!!.contains("Siguen"))
        assertTrue(vm.cartState.value.isEmpty)
    }

    @Test
    fun `el vale ya no esta en la venta - se relee y la cuenta dice lo mismo que el servidor`() = runTest {
        servidor.vales["v2"] = listOf(Renglon("concha", "Concha", 1, 1, 1_200))
        val vm = caja()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } throws
            rechazo("AREA_TICKET_NOT_IN_CHECKOUT", VALE_YA_NO_ESTA)
        coEvery { api.getAreaTicketCheckout(VENUE, "S") } coAnswers { servidor.quitar("v1") }

        vm.cambiarVales(listOf(vm.renglon("Bolillo").quedarCon(8)))
        advanceUntilIdle()

        assertEquals(VALE_YA_NO_ESTA, vm.avisoDeVales.value)
        assertEquals(listOf("Concha" to 1_200), vm.cuenta())
    }

    /** Auditoría r1 N2: se soltó sin que llegara la respuesta y otra caja ya lo escaneó. */
    @Test
    fun `el vale ya lo tiene otra caja - se relee, sale de la cuenta y lo dice`() = runTest {
        servidor.vales["v2"] = listOf(Renglon("concha", "Concha", 1, 1, 1_200))
        val vm = caja()
        coEvery { api.removeAreaTicketFromCheckout(any(), any(), any(), any()) } throws
            rechazo("AREA_TICKET_ALREADY_CLAIMED", "Ese vale no pertenece a esta sesión.")
        coEvery { api.getAreaTicketCheckout(VENUE, "S") } coAnswers { servidor.quitar("v1") }

        vm.quitarPorElCajero(vm.renglon("Queso").itemId)
        advanceUntilIdle()

        assertEquals(VALE_YA_NO_ESTA, vm.avisoDeVales.value)
        assertEquals(listOf("Concha" to 1_200), vm.cuenta())
    }

    /** Auditoría r1 N3: mientras se relee, un latido trae algo más nuevo; lo viejo no se pinta encima. */
    @Test
    fun `la relectura que llega tarde no pinta una copia mas vieja que la del aparato`() = runTest {
        servidor.vales["v2"] = listOf(Renglon("concha", "Concha", 1, 1, 1_200))
        val vm = caja()
        val vieja = servidor.venta()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } throws rechazo("AREA_TICKET_NOT_IN_CHECKOUT")
        coEvery { api.getAreaTicketCheckout(VENUE, "S") } coAnswers {
            session.update(VENUE, servidor.quitar("v1").data!!.checkout)
            ok(vieja)
        }

        vm.cambiarVales(listOf(vm.renglon("Bolillo").quedarCon(8)))
        advanceUntilIdle()

        assertEquals(listOf("Concha" to 1_200), vm.cuenta())
    }

    @Test
    fun `la respuesta que llega cuando ya es otra venta no cambia la nueva ni le ofrece Deshacer`() = runTest {
        val vm = caja()
        val respuesta = CompletableDeferred<Unit>()
        coEvery { api.setAreaTicketLineQuantity(any(), any(), any(), any(), any()) } coAnswers {
            respuesta.await(); servidor.piezas(arg(2), arg(3), 0)
        }
        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        runCurrent()
        session.clear()
        vm.clearCart()
        vm.addCustomAmount(name = "Café", amountCents = 3_000)
        respuesta.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("Café" to 3_000), vm.cuenta())
        assertNull(vm.deshacerVales.value)
        assertFalse(vm.hayConsultasDeCodigo)
    }

    @Test
    fun `Deshacer aguanta un latido que trae lo mismo y se va con el siguiente cambio de la cuenta`() = runTest {
        val vm = caja()
        vm.cambiarVales(listOf(vm.renglon("Jamón").quedarCon(0)))
        advanceUntilIdle()
        coEvery { api.heartbeatAreaTicketCheckout(VENUE, "S", any()) } coAnswers { ok(servidor.venta()) }
        vm.heartbeatAreaTicketSession()
        runCurrent()
        assertEquals("Quitaste Jamón", vm.deshacerVales.value?.texto)

        vm.addCustomAmount(name = "Bolsa", amountCents = 200)
        runCurrent()
        assertNull(vm.deshacerVales.value)
        vm.deshacerCambioDeVales()
        advanceUntilIdle()
        assertEquals("ya no regresa nada", 3, vm.cuenta().size)
    }

    // MARK: - qué ofrece la ventana

    @Test
    fun `lo que se puede hacer sale de lo que manda el SERVIDOR`() = runTest {
        val vm = caja()
        vm.renglon("Bolillo").let {
            assertEquals(3, it.productosDelVale); assertEquals(700, it.centavosPorPieza); assertTrue(it.seQuitaSolo); assertFalse(it.nadaQueElegir)
        }
        assertNull("por peso sólo se quita entero", vm.renglon("Jamón").centavosPorPieza)

        val viejo = vm.cartState.value.items.map { it.copy(piezasDelVale = null) }
        assertFalse("un SERVIDOR de antes sólo quita el vale completo", renglonDeVale(viejo, viejo[0].id)!!.seQuitaSolo)
        assertEquals(viejo[0].id, valeQueSeVaCompleto(viejo, setOf(viejo[0].id))?.itemId)
        assertNull(valeQueSeVaCompleto(viejo, viejo.map { it.id }.toSet()))
        assertNull(valeQueSeVaCompleto(vm.cartState.value.items, setOf(viejo[0].id)))
        assertEquals(listOf(quitarElVale(viejo, "v1")), cambiosAlQuitar(viejo, setOf(viejo[0].id)))
    }

    @Test
    fun `un vale de un producto y una pieza no pregunta nada`() {
        val solo = renglonDelVale(servidor.vale("v3", listOf(queso)), servidor.vale("v3", listOf(queso)).lines.single())
        assertTrue(renglonDeVale(listOf(solo), solo.id)!!.nadaQueElegir)
        val diez = renglonDelVale(servidor.vale("v3", listOf(bolillo)), servidor.vale("v3", listOf(bolillo)).lines.single())
        assertFalse(renglonDeVale(listOf(diez), diez.id)!!.nadaQueElegir)
        assertNull(renglonDeVale(listOf(solo), "otro"))
    }

    // MARK: - el SERVIDOR de estas pruebas

    private data class Renglon(val id: String, val nombre: String, val piezas: Int, val emitidas: Int, val pieza: Int?, val total: Int = piezas * (pieza ?: 0))

    private inner class Servidor(val vales: MutableMap<String, List<Renglon>>) {
        var version = 1
        var sinRed = false

        fun venta() = AreaTicketCheckout(
            id = "S", status = "OPEN", version = version, expiresAt = "2999-01-01T00:00:00Z", createdAt = "2026-12-22T10:00:00Z",
            tickets = vales.map { (id, renglones) -> vale(id, renglones) }, totals = AreaTicketCheckoutTotals("0.00", "0.00", "0.00"),
        )

        fun vale(id: String, renglones: List<Renglon>) = AreaTicket(
            id = id, code = codigo(id), status = "CLAIMED", fulfillmentArea = AreaTicketArea("area-1", "Cremería", "PICKUP"),
            subtotal = "0.00", total = "0.00", issuedAt = "2026-12-22T10:00:00Z",
            lines = renglones.map {
                AreaTicketLine(
                    id = it.id, clientLineId = "c-${it.id}", productNameSnapshot = it.nombre, quantity = "${it.piezas}.000",
                    unitPrice = "1.00", total = pesos(it.total), issuedQuantity = "${it.emitidas}.000", pieceTotal = it.pieza?.let(::pesos),
                )
            },
        )

        private val quitados = mutableMapOf<String, Renglon>()

        fun piezas(valeId: String, renglonId: String, cuantas: Int): AreaTicketEnvelope<CheckoutData> {
            if (sinRed) throw IOException("sin red")
            val suyos = vales.getValue(valeId)
            val actual = suyos.firstOrNull { it.id == renglonId } ?: quitados.getValue(renglonId)
            version++
            if (cuantas == 0) {
                if (suyos.size == 1) guardados[valeId] = vales.remove(valeId)!!
                else { quitados[renglonId] = actual; vales[valeId] = suyos.filter { it.id != renglonId } }
            } else {
                val nuevo = actual.copy(piezas = cuantas, total = actual.pieza?.let { it * cuantas } ?: actual.total)
                vales[valeId] = (suyos.filter { it.id != renglonId } + nuevo).sortedBy { listOf("jamon", "bolillo", "queso").indexOf(it.id) }
            }
            return ok(venta())
        }

        private val guardados = mutableMapOf<String, List<Renglon>>()

        fun quitar(valeId: String): AreaTicketEnvelope<CheckoutData> {
            version++
            guardados[valeId] = vales.remove(valeId)!!
            return ok(venta())
        }

        /** El vale soltado se puede volver a pedir con la pistola. */
        fun escaneable(api: ApiService, valeId: String) {
            coEvery { api.resolveAreaTicketScan(VENUE, any()) } returns AreaTicketEnvelope(
                success = true, data = com.avoqado.pos.areatickets.data.AreaTicketScanData(type = "AREA_TICKET", code = codigo(valeId)),
            )
            coEvery { api.getAreaTicketSettings(VENUE) } returns AreaTicketEnvelope(success = true, data = ajustes())
            coEvery { api.addAreaTicketToCheckout(VENUE, "S", any()) } coAnswers {
                version++
                vales[valeId] = guardados.getValue(valeId)
                ok(venta())
            }
        }
    }

    private fun caja(): CartViewModel {
        session.update(VENUE, servidor.venta())
        return CartViewModel(
            productsRepository = productsRepository,
            discountsRepository = discountsRepository,
            savedCartsRepository = savedCartsRepository,
            authRepository = authRepository,
            secureStorage = secureStorage,
            activeCartState = mockk(relaxed = true),
            orderRepository = mockk(relaxed = true),
            staffRepository = staffRepository,
            classCheckoutSeed = mockk<ClassCheckoutSeed>(relaxed = true).also { every { it.consume() } returns null },
            validateReferralUseCase = mockk(relaxed = true),
            planManager = PlanManager(secureStorage),
            tableSession = com.avoqado.pos.tables.data.TableSession(),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(),
            areaTicketRepository = vales,
            walletScanRepository = mockk(relaxed = true),
        ).also { it.traerValesDeLaSesion() }
    }

    private fun CartViewModel.cuenta() = cartState.value.items.map { it.name to it.totalPrice }
    private fun CartViewModel.renglon(nombre: String): RenglonDeVale =
        renglonDeVale(cartState.value.items, cartState.value.items.first { it.name == nombre }.id)!!

    private fun ajustes() = com.avoqado.pos.areatickets.data.AreaTicketSettingsData(
        venueId = VENUE,
        areaTickets = com.avoqado.pos.areatickets.data.AreaTicketModuleSettings(entitled = true, enabled = true),
        terminal = com.avoqado.pos.areatickets.data.AreaTicketTerminalCapabilities(id = "t1", name = "Caja"),
        scaleIntegration = com.avoqado.pos.areatickets.data.ScaleIntegrationSettings(entitled = false, enabled = false),
    )

    private fun rechazo(code: String, mensaje: String = "no") = HttpException(
        Response.error<Any>(409, """{"success":false,"error":{"code":"$code","message":"$mensaje"}}""".toResponseBody()),
    )

    private companion object {
        const val VENUE = "venue-1"
        fun codigo(valeId: String) = com.avoqado.pos.pos.data.buildAreaTicketCode(partition = 47, counter = valeId.last().digitToInt().toLong())
        fun pesos(centavos: Int) = "%d.%02d".format(centavos / 100, centavos % 100)
        fun ok(c: AreaTicketCheckout) = AreaTicketEnvelope(success = true, data = CheckoutData(c))
    }
}
