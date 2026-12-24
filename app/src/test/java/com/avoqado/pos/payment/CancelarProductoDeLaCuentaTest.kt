package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.giftcards.data.CobrosLocalesDeLaCuenta
import com.avoqado.pos.payment.presentation.CancelarProductoViewModel
import com.avoqado.pos.payment.presentation.TextosDeCancelarProducto
import com.avoqado.pos.payment.presentation.loQueSaleEnPapelAlAgregar
import com.avoqado.pos.payment.presentation.porQueNoSeCancela
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.RenglonGuardado
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.VoidItemRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import com.avoqado.pos.orders.data.model.OrderDetail as Pedido
import com.avoqado.pos.orders.data.model.OrderDetailItem as RenglonDelPedido

/**
 * hz:97e5caff:D4 · «Cancelar producto» en la cuenta que nació al llegar una cita. La regla: sale un renglón exacto y sólo si la cuenta sigue
 * como la CAJERA la vio; tras todo lo que no sea «sí» se vuelve a leer la cuenta y se dice lo que consta, nunca lo que se supone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CancelarProductoDeLaCuentaTest {
    private val reloj = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(reloj)

    private val shampoo = RenglonDelPedido(id = "i-2", productName = "Shampoo", quantity = 2, total = 500.0, sePuedeCancelar = true)
    private val pedido = Pedido(id = "o1", version = 4, aceptaProductos = true, items = listOf(RenglonDelPedido(id = "i-1", productName = "Corte"), shampoo))
    private val corte = OrderDetailItem(id = "i-1", productName = "Corte", total = 350.0)
    private val leido = OrderDetailItem(id = "i-2", productName = "Shampoo", total = 500.0)
    private fun leida(version: Int = 4, items: List<OrderDetailItem> = listOf(corte, leido), debeCents: Int = 85_000, estado: String = "PENDING", pago: String = "PENDING") =
        OrderDetail(id = "o1", status = estado, paymentStatus = pago, version = version, items = items, preBillBalance = PreBillBalance(debeCents, 0, debeCents))
    private fun http(codigo: Int, cuerpo: String) = HttpException(Response.error<Any>(codigo, cuerpo.toResponseBody()))

    private val sesion = MutableStateFlow(1L)
    private var sucursal: String? = "v1"
    private val permisos = mutableSetOf("orders:void")
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } answers { sucursal }
        every { generacionDeSesion } returns sesion
        every { generacion } answers { sesion.value }
        every { venuePermissions } answers { permisos.toList() }
    }
    private val planes = mockk<PlanManager>(relaxed = true) { every { hasFeature("TABLE_SERVICE") } returns true }
    private val repo = mockk<TableServiceRepository>()
    /** Un cobro de esta caja que el SERVIDOR todavía no conoce; null = no se pudo leer. */
    private var cobroSinSubir: Boolean? = false
    private val cobrosLocales = mockk<CobrosLocalesDeLaCuenta> {
        coEvery { hayPendiente("v1", "o1") } answers { cobroSinSubir ?: throw IOException("disco") }
    }
    private fun vm() = CancelarProductoViewModel(repo, storage, planes, mockk(relaxed = true), cobrosLocales)
    private fun contesta(respuesta: suspend () -> Result<Int?>) = coEvery { repo.voidItem("v1", "o1", "i-2", "Error de entrada", 4) } coAnswers { respuesta() }
    private fun alReleer(cuenta: OrderDetail?) = coEvery { repo.cuentaEnSegundoPlano("v1", "o1") } returns cuenta
    private fun CancelarProductoViewModel.mandar() = apply { abrir(pedido, shampoo); cancelar("Error de entrada") }

    // MARK: - Cuándo se deja tocar

    @Test fun `en gris dice por que`() {
        assertNull(porQueNoSeCancela(enLinea = true, conAbono = false, faltaPlan = null))
        assertEquals("Sin conexión: para cancelar un producto necesitas internet", porQueNoSeCancela(enLinea = false, conAbono = true, faltaPlan = null))
        assertEquals(TextosDeCancelarProducto.CON_ABONO, porQueNoSeCancela(enLinea = true, conAbono = true, faltaPlan = null))
        assertEquals("Incluido en el Plan Pro", porQueNoSeCancela(enLinea = false, conAbono = true, faltaPlan = "Incluido en el Plan Pro"))
    }

    @Test fun `el anticipo en linea no lo frena, un abono de la caja si, solo o junto al anticipo`() {
        fun con(pagado: Int, enLinea: Int?) = vm().porQueNo(pedido.copy(pagadoEnLineaCents = enLinea, preBillBalance = PreBillBalance(85_000, pagado, 85_000 - pagado)), enLinea = true)
        assertNull(con(0, null))
        assertNull("sólo el anticipo", con(20_000, 20_000))
        assertEquals(TextosDeCancelarProducto.CON_ABONO, con(10_000, 0))
        assertEquals(TextosDeCancelarProducto.CON_ABONO, con(30_000, 20_000))
        assertNull("un SERVIDOR que no manda el saldo decide él", vm().porQueNo(pedido, enLinea = true))
    }

    @Test fun `sin el permiso no se pone en gris - el PIN del gerente se pide al mandarlo`() {
        permisos.clear()
        assertNull(vm().porQueNo(pedido, enLinea = true))
    }

    // MARK: - Lo que viaja y lo que llega

    @Test fun `el SERVIDOR dice cual se puede cancelar, y uno anterior no ofrece ninguno`() {
        val json = Json { ignoreUnknownKeys = true }
        val cuenta = json.decodeFromString<Pedido>("""{"id":"o1","version":7,"items":[{"id":"a","sePuedeCancelar":true},{"id":"b","sePuedeCancelar":false},{"id":"c"}]}""")
        assertEquals(7, cuenta.version)
        assertEquals(listOf(true, false, null), cuenta.items!!.map { it.sePuedeCancelar })
    }

    @Test fun `la version solo viaja si se manda - la de Mesas sale como hoy`() {
        val json = Json { encodeDefaults = true } // el de Retrofit (NetworkModule), que también escribe los nulos
        assertEquals("""{"reason":"Error de entrada"}""", json.encodeToString(VoidItemRequest.serializer(), VoidItemRequest("Error de entrada")))
        assertEquals("""{"reason":"Error de entrada","expectedVersion":4}""", json.encodeToString(VoidItemRequest.serializer(), VoidItemRequest("Error de entrada", 4)))
    }

    // MARK: - El envío

    @Test fun `manda ese renglon con la version que vio la CAJERA, y al confirmarse cierra y lo dice`() = runTest(reloj) {
        contesta { Result.success(5) }
        val m = vm()
        m.abrir(pedido, shampoo)
        assertEquals("si son dos, lo dice", "2 × Shampoo", m.estado.value!!.nombre)
        m.cancelar("Error de entrada"); advanceUntilIdle()
        coVerify(exactly = 1) { repo.voidItem("v1", "o1", "i-2", "Error de entrada", 4) }
        assertNull(m.estado.value)
        assertEquals("o1", m.cancelado.value)
        coVerify(exactly = 0) { repo.cuentaEnSegundoPlano(any(), any()) }
    }

    @Test fun `D14 con un cobro de esta caja sin subir, o sin poder leerlo, no sale - y al subir sí`() = runTest(reloj) {
        contesta { Result.success(5) }
        for (pendiente in listOf(true, null)) {
            cobroSinSubir = pendiente
            val m = vm().mandar(); advanceUntilIdle()
            assertEquals("Esta cuenta tiene un cobro de esta caja sin subir o por revisar: cancela el producto cuando se resuelva.", m.estado.value!!.aviso)
            assertFalse("se puede volver a tocar", m.estado.value!!.run { enviando || terminado })
            assertNull(m.cancelado.value)
            coVerify(exactly = 0) { repo.voidItem(any(), any(), any(), any(), any()) }
            if (pendiente == null) {
                cobroSinSubir = false
                m.cancelar("Error de entrada"); advanceUntilIdle()
                assertEquals("o1", m.cancelado.value)
            }
        }
    }

    @Test fun `ya cancelado, la ventana espera a que la cuenta se vea al dia antes de decirlo - a lo mas 5 s`() = runTest(reloj) {
        contesta { Result.success(5) }
        val m = vm().mandar(); runCurrent()
        assertTrue("sigue en «Cancelando…»", m.estado.value!!.run { enviando && hecho })
        assertNull("con la cuenta vieja a la vista no se dice nada", m.cancelado.value)
        m.cerrar(); m.abrir(pedido, shampoo)
        assertTrue(m.estado.value!!.hecho)
        m.cuentaAlDia()
        assertNull(m.estado.value)
        assertEquals("o1", m.cancelado.value)

        val sinReleer = vm().mandar(); advanceTimeBy(4_999); runCurrent()
        assertNull(sinReleer.cancelado.value)
        advanceUntilIdle()
        assertEquals("sin poder releer, se dice de todos modos", "o1", sinReleer.cancelado.value)
        assertNull(sinReleer.estado.value)
    }

    @Test fun `P1 un segundo toque no manda otro, y mientras viaja no se cierra`() = runTest(reloj) {
        val respuesta = CompletableDeferred<Result<Int?>>()
        contesta { respuesta.await() }
        val m = vm().mandar(); runCurrent()
        assertTrue(m.estado.value!!.enviando)
        m.cancelar("Error de entrada"); m.cerrar(); m.abrir(pedido, shampoo); runCurrent()
        assertTrue(m.estado.value!!.enviando)
        respuesta.complete(Result.success(5)); advanceUntilIdle()
        coVerify(exactly = 1) { repo.voidItem(any(), any(), any(), any(), any()) }
        assertEquals("o1", m.cancelado.value)
    }

    @Test fun `P1 se perdio la respuesta y el producto ya no esta - dice solo lo que consta, y ya no se toca`() = runTest(reloj) {
        contesta { Result.failure(IOException("se cortó")) }
        alReleer(leida(version = 5, items = listOf(corte)))
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals("Ese producto ya no está en la cuenta.", m.estado.value!!.aviso)
        assertTrue(m.estado.value!!.terminado)
        assertNull("no presume que fue ésta", m.cancelado.value)
        m.cancelar("Error de entrada"); advanceUntilIdle()
        coVerify(exactly = 1) { repo.voidItem(any(), any(), any(), any(), any()) }
        m.cerrar()
        assertNull(m.estado.value)
    }

    @Test fun `P1 otra caja ya lo habia quitado - el 404 se dice igual`() = runTest(reloj) {
        contesta { Result.failure(http(404, """{"message":"Ese producto ya no está en la cuenta. Vuelve a abrirla."}""")) }
        alReleer(leida(version = 5, items = listOf(corte)))
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals(TextosDeCancelarProducto.YA_NO_ESTA, m.estado.value!!.aviso)
    }

    @Test fun `P1 en duda - lo dice, y el siguiente toque manda lo mismo`() = runTest(reloj) {
        var veces = 0
        contesta { if (veces++ == 0) Result.failure(IOException("se cortó")) else Result.success(5) }
        alReleer(leida())
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals("No sabemos si se canceló. Tócalo otra vez: no se quita dos veces.", m.estado.value!!.aviso)
        assertFalse(m.estado.value!!.terminado)
        m.cancelar("Error de entrada"); advanceUntilIdle()
        coVerify(exactly = 2) { repo.voidItem("v1", "o1", "i-2", "Error de entrada", 4) }
        assertEquals("o1", m.cancelado.value)
    }

    @Test fun `sin WiFi la peticion no salio - dice Sin conexion, y si ya habia duda la conserva`() = runTest(reloj) {
        var veces = 0
        contesta { Result.failure(if (veces++ == 1) IOException("se cortó") else java.net.UnknownHostException("sin red")) }
        alReleer(null)
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals("Sin conexión: para cancelar un producto necesitas internet", m.estado.value!!.aviso)
        assertFalse(m.estado.value!!.terminado)
        m.cancelar("Error de entrada"); advanceUntilIdle()
        assertEquals(TextosDeCancelarProducto.EN_DUDA, m.estado.value!!.aviso)
        m.cancelar("Error de entrada"); advanceUntilIdle()
        assertEquals("la de antes sí pudo llegar", TextosDeCancelarProducto.EN_DUDA, m.estado.value!!.aviso)
    }

    @Test fun `en duda, un no al segundo toque solo cuenta si se pudo leer la cuenta`() = runTest(reloj) {
        var veces = 0
        contesta { Result.failure(if (veces++ == 0) IOException("se cortó") else http(403, "{}")) }
        alReleer(null)
        val m = vm().mandar(); advanceUntilIdle()
        m.cancelar("Error de entrada"); advanceUntilIdle()
        assertEquals("el primero pudo entrar", TextosDeCancelarProducto.EN_DUDA, m.estado.value!!.aviso)
        alReleer(leida())
        m.cancelar("Error de entrada"); advanceUntilIdle()
        assertTrue("sigue en la cuenta: ya consta que no", m.estado.value!!.aviso != TextosDeCancelarProducto.EN_DUDA)
    }

    @Test fun `P1 el SERVIDOR colgado - a los 15 s se deja de esperar, y sin poder releer sigue en duda`() = runTest(reloj) {
        contesta { awaitCancellation() }
        coEvery { repo.cuentaEnSegundoPlano("v1", "o1") } coAnswers { awaitCancellation() }
        val m = vm().mandar(); advanceTimeBy(14_999); runCurrent()
        assertTrue(m.estado.value!!.enviando)
        advanceUntilIdle()
        assertEquals(20_000L, testScheduler.currentTime)
        assertEquals(TextosDeCancelarProducto.EN_DUDA, m.estado.value!!.aviso)
    }

    @Test fun `P1 sin el permiso, el gerente tiene su tiempo para teclear el PIN`() = runTest(reloj) {
        permisos.clear()
        contesta { delay(90_000); Result.success(5) }
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals("o1", m.cancelado.value)
    }

    @Test fun `P1 la cuenta cambio - no se quita nada, dice como quedo y hay que volver a verla`() = runTest(reloj) {
        contesta { Result.failure(http(409, """{"message":"Order was modified by another request","code":"VERSION_CONFLICT"}""")) }
        alReleer(leida(version = 6, debeCents = 95_000))
        val m = vm().mandar(); advanceUntilIdle()
        assertEquals("Esta cuenta cambió: ahora dice $950.00. Cierra esta ventana y revísala antes de cancelar.", m.estado.value!!.aviso)
        assertTrue(m.estado.value!!.terminado)
        coVerify(exactly = 1) { repo.voidItem(any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 otra caja la cobro o la cancelo mientras se elegia el motivo`() = runTest(reloj) {
        contesta { Result.failure(http(400, """{"message":"Esta cuenta ya está pagada"}""")) }
        for ((cuenta, texto) in listOf(leida(5, estado = "COMPLETED", pago = "PAID") to TextosDeCancelarProducto.YA_SE_COBRO,
            leida(5, estado = "CANCELLED") to TextosDeCancelarProducto.SE_CANCELO, leida(5, estado = "DELETED") to TextosDeCancelarProducto.SE_CANCELO)) {
            alReleer(cuenta)
            val m = vm().mandar(); advanceUntilIdle()
            assertEquals(texto, m.estado.value!!.aviso)
            assertTrue(m.estado.value!!.terminado)
        }
    }

    @Test fun `el no del SERVIDOR se dice con su motivo, y se puede volver a intentar`() = runTest(reloj) {
        alReleer(leida())
        val casos = listOf(
            http(400, """{"message":"Primero devuelve el pago","code":"CUENTA_CON_ABONO"}""") to "Primero devuelve el pago",
            http(409, """{"message":"x","code":"ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE"}""") to "Hay un cobro con tarjeta en curso para esta cuenta: cancélalo o espera a que termine.",
            http(403, """{"message":"Permission 'orders:void' required"}""") to "No tienes permiso para hacer esto. Pídele a un administrador que te active «cancelar productos».",
            http(422, "<html>") to TextosDeCancelarProducto.NO_SE_PUDO,
        )
        for ((error, texto) in casos) {
            contesta { Result.failure(error) }
            val m = vm().mandar(); advanceUntilIdle()
            assertEquals(texto, m.estado.value!!.aviso)
            assertFalse(m.estado.value!!.terminado)
        }
    }

    @Test fun `un 5xx o un 408 no dicen si se cancelo`() = runTest(reloj) {
        alReleer(leida())
        for (codigo in listOf(408, 425, 429, 500, 502, 503, 504)) {
            contesta { Result.failure(http(codigo, """{"message":"Internal"}""")) }
            val m = vm().mandar(); advanceUntilIdle()
            assertEquals("$codigo", TextosDeCancelarProducto.EN_DUDA, m.estado.value!!.aviso)
        }
    }

    @Test fun `P1 cambia la persona o la sucursal - se cierra, no manda nada y a la nueva no se le dice nada`() = runTest(reloj) {
        val respuesta = CompletableDeferred<Result<Int?>>()
        contesta { respuesta.await() }
        val m = vm(); m.abrir(pedido, shampoo); runCurrent()
        sesion.value = 2L; runCurrent()
        assertNull(m.estado.value)
        m.cancelar("Error de entrada"); runCurrent()
        coVerify(exactly = 0) { repo.voidItem(any(), any(), any(), any(), any()) }
        // Y con uno en camino.
        m.mandar(); runCurrent()
        sesion.value = 3L; runCurrent()
        respuesta.complete(Result.success(5)); advanceUntilIdle()
        assertNull(m.estado.value)
        assertNull(m.cancelado.value)
    }

    // MARK: - «Agregar productos» que se recuperó leyendo la cuenta (mapa 17b)

    @Test fun `lo que otra caja cancelo antes de releer ya no sale en papel`() {
        fun renglon(id: String) = RoutableItem(orderItemId = id, productId = id, categoryId = null, productName = id, quantity = 1, externalId = id)
        val items = listOf("taco", "agua").map(::renglon)
        val enLaCuenta = listOf(RenglonGuardado("taco", "2026-12-22T18:00:00Z"))
        assertEquals(listOf("taco"), loQueSaleEnPapelAlAgregar(items, enLaCuenta, releida = true).map { it.orderItemId })
        assertEquals("la respuesta de un SERVIDOR que no lo dice sigue saliendo completa", items, loQueSaleEnPapelAlAgregar(items, enLaCuenta))
    }
}
