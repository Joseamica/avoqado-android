package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.payment.presentation.AgregarProductosViewModel
import com.avoqado.pos.payment.presentation.DesenlaceDelEnvio
import com.avoqado.pos.payment.presentation.TextosDeAgregar
import com.avoqado.pos.payment.presentation.desenlaceDelEnvio
import com.avoqado.pos.payment.presentation.loQueSaleEnPapelAlAgregar
import com.avoqado.pos.payment.presentation.motivoDelNo
import com.avoqado.pos.payment.presentation.porQueNoSeAgrega
import com.avoqado.pos.payment.presentation.seCobraDesdeLaCuenta
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.CambioDePrecio
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.ProductOverride
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.tables.data.AddOrderItemRequest
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.UpdatedOrder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import com.avoqado.pos.orders.data.model.OrderPaymentInfo as PagoDelPedido

/**
 * hz:nube0000:na59c6c6 · «Agregar productos» a la cuenta que nació al llegar una cita. La regla: lo agregado sólo entra si la cuenta sigue
 * como la CAJERA la vio; la app nunca reenvía sola con otra versión, y tras todo lo que no sea «sí» vuelve a leer la cuenta y busca su llave.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AgregarProductosACuentaTest {
    private val reloj = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(reloj)

    private val corte = OrderDetailItem(id = "i-corte", productId = "p-corte", productName = "Corte", unitPrice = 350.0, total = 350.0,
        externalId = "reserva:r1:0")
    private fun cuenta(version: Int = 3, debeCents: Int = 35_000, items: List<OrderDetailItem> = listOf(corte), estado: String = "PENDING",
        pago: String = "PENDING", acepta: Boolean? = true) = OrderDetail(id = "o1", orderNumber = "RES-00000001", status = estado, paymentStatus = pago,
        version = version, items = items, esDeMesa = false, aceptaProductos = acepta,
        preBillBalance = PreBillBalance(orderTotalCents = debeCents, totalPaidCents = 0, remainingBalanceCents = debeCents))
    private fun conLlave(llave: String) = listOf(corte, OrderDetailItem(id = "i-2", productName = "Shampoo", externalId = "sync:$llave:0"))
    private fun http(codigo: Int, cuerpo: String) = HttpException(Response.error<Any>(codigo, cuerpo.toResponseBody()))
    private val chocoDeVersion = http(409, """{"message":"Order was modified by another request","code":"VERSION_CONFLICT"}""")

    // MARK: - ¿Entró o no?

    @Test fun `entro si la cuenta trae mi llave, aunque otra caja ya la haya cobrado`() {
        val pagada = cuenta(version = 6, items = conLlave("k1"), estado = "COMPLETED", pago = "PAID")
        assertEquals(DesenlaceDelEnvio.Agregado, desenlaceDelEnvio(cuenta(), "k1", motivo = null, leida = pagada))
        assertEquals(DesenlaceDelEnvio.Agregado, desenlaceDelEnvio(cuenta(), "k1", motivo = "Algo", leida = cuenta(items = conLlave("k1"))))
    }

    @Test fun `la llave de otro envio no cuenta como mia`() {
        assertEquals(DesenlaceDelEnvio.EnDuda, desenlaceDelEnvio(cuenta(), "k1", null, cuenta(items = conLlave("k12"))))
    }

    @Test fun `otra caja la cobro o la cancelo antes de que entrara`() {
        assertEquals(DesenlaceDelEnvio.No(TextosDeAgregar.YA_SE_COBRO),
            desenlaceDelEnvio(cuenta(), "k1", null, cuenta(version = 5, estado = "COMPLETED", pago = "PAID")))
        for (estado in listOf("CANCELLED", "DELETED")) assertEquals(DesenlaceDelEnvio.No(TextosDeAgregar.SE_CANCELO),
            desenlaceDelEnvio(cuenta(), "k1", null, cuenta(version = 5, estado = estado)))
    }

    @Test fun `otra caja la movio, tambien si la respuesta se perdio`() {
        assertEquals(DesenlaceDelEnvio.Cambio, desenlaceDelEnvio(cuenta(version = 3), "k1", null, cuenta(version = 4)))
    }

    @Test fun `sin respuesta y sin cambios no se sabe`() {
        assertEquals(DesenlaceDelEnvio.EnDuda, desenlaceDelEnvio(cuenta(), "k1", null, cuenta()))
    }

    @Test fun `el no del SERVIDOR se dice con su motivo, y sin poder releer tambien`() {
        assertEquals(DesenlaceDelEnvio.No("Falta el producto"), desenlaceDelEnvio(cuenta(), "k1", "Falta el producto", cuenta()))
        assertEquals(DesenlaceDelEnvio.No("Falta el producto"), desenlaceDelEnvio(cuenta(), "k1", "Falta el producto", leida = null))
        assertEquals(DesenlaceDelEnvio.EnDuda, desenlaceDelEnvio(cuenta(), "k1", null, leida = null))
    }

    @Test fun `solo un rechazo de verdad es un no`() {
        assertEquals("Ese producto ya no existe", motivoDelNo(http(400, """{"message":"Ese producto ya no existe"}""")))
        assertEquals("La cuenta está en un cobro", motivoDelNo(http(409, """{"message":"La cuenta está en un cobro","code":"OTRO"}""")))
        assertTrue(motivoDelNo(http(403, """{"message":"Permission 'orders:create' required"}"""))!!.startsWith("No tienes permiso"))
        assertEquals("sin poder releer tampoco sale en inglés", TextosDeAgregar.YA_SE_COBRO,
            motivoDelNo(http(400, """{"message":"Cannot add items to a paid order"}""")))
        assertEquals(TextosDeAgregar.NO_SE_PUDO, motivoDelNo(http(404, """{"message":"Order not found"}""")))
        assertNull("otra caja movió la cuenta: se decide leyéndola", motivoDelNo(chocoDeVersion))
        for (codigo in listOf(408, 425, 429, 500, 502, 503, 504)) assertNull("$codigo no dice si entró", motivoDelNo(http(codigo, "{}")))
        assertNull(motivoDelNo(IOException("sin red")))
    }

    // MARK: - Cuándo sale el botón y por qué está en gris

    @Test fun `en gris dice por que, y a quien pedirselo`() {
        assertNull(porQueNoSeAgrega(enLinea = true, permiso = true, faltaPlan = null))
        assertEquals("Sin conexión: para agregar productos necesitas internet", porQueNoSeAgrega(enLinea = false, permiso = true, faltaPlan = null))
        assertEquals("No tienes permiso para agregar productos. Pídeselo a tu gerente.", porQueNoSeAgrega(enLinea = true, permiso = false, faltaPlan = null))
        assertEquals("Incluido en el Plan Pro", porQueNoSeAgrega(enLinea = false, permiso = false, faltaPlan = "Incluido en el Plan Pro"))
    }

    private val conAbono = Pedido(id = "o1", payments = listOf(PagoDelPedido(id = "pago-1", status = "COMPLETED")))

    @Test fun `Cobrar tambien cobra el resto de esa cuenta con un abono, y solo de esa`() {
        assertFalse("como hoy: una venta partida sigue en la otra caja", seCobraDesdeLaCuenta(conAbono, porTerminar = false, enLinea = true))
        val deCita = conAbono.copy(aceptaProductos = true)
        assertTrue(seCobraDesdeLaCuenta(deCita, porTerminar = false, enLinea = true))
        assertFalse("sin red manda la copia", seCobraDesdeLaCuenta(deCita, porTerminar = false, enLinea = false))
        assertTrue("sin abonos, como siempre", seCobraDesdeLaCuenta(Pedido(id = "o1"), porTerminar = false, enLinea = true))
    }

    // MARK: - Cocina: cada producto se prepara una vez

    private fun estacion(id: String, pantalla: Boolean = false, impresora: String? = "imp") =
        StationInfo(id = id, name = id, printerId = impresora, hasKitchenDisplay = pantalla)
    private fun renglon(id: String) = RoutableItem(orderItemId = id, productId = id, categoryId = null, productName = id, quantity = 1)

    @Test fun `en papel solo lo de estaciones sin pantalla, lo demas aparece al cobrar`() {
        val config = PrintConfig(
            stations = listOf(estacion("cocina"), estacion("barra", pantalla = true, impresora = null), estacion("postres", pantalla = true)),
            productOverrides = listOf(ProductOverride("taco", "cocina"), ProductOverride("agua", "barra"), ProductOverride("flan", "postres")),
        )
        val items = listOf("taco", "agua", "flan", "suelto").map(::renglon)
        assertEquals(listOf("taco"), loQueSaleEnPapelAlAgregar(items, config).map { it.orderItemId })
    }

    @Test fun `sin pantallas en el negocio, lo que no tiene estacion tambien sale en papel`() {
        val config = PrintConfig(stations = listOf(estacion("cocina")), productOverrides = listOf(ProductOverride("taco", "cocina")))
        val items = listOf("taco", "suelto").map(::renglon)
        assertEquals(items, loQueSaleEnPapelAlAgregar(items, config))
        assertEquals("sin estaciones, la impresora de cocina", items, loQueSaleEnPapelAlAgregar(items, PrintConfig()))
    }

    // MARK: - El selector

    private var sesion = MutableStateFlow(1L)
    private var sucursal: String? = "v1"
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } answers { sucursal }
        every { generacionDeSesion } returns sesion
        every { generacion } answers { sesion.value }
    }
    private val repo = mockk<TableServiceRepository>()
    private val catalogo = mockk<ProductsRepository>(relaxed = true) {
        every { products } returns MutableStateFlow(emptyList())
        every { categories } returns MutableStateFlow(emptyList())
        every { isLoading } returns MutableStateFlow(false)
        every { error } returns MutableStateFlow(null)
    }
    private var configDeCocina = PrintConfig()
    private val impresion = mockk<PrintConfigRepository>(relaxed = true) { coEvery { savedConfig("v1") } answers { configDeCocina } }
    private val comandas = mockk<ComandaDispatcher>(relaxed = true)
    private val libreta = mockk<ComandasPendientesStore>(relaxed = true)
    private fun vm() = AgregarProductosViewModel(repo, catalogo, storage, mockk(relaxed = true), impresion, comandas, libreta, mockk(relaxed = true))

    private val shampoo = Product(id = "p-shampoo", name = "Shampoo", priceValue = 250.0, categoryId = "c-1", catalogAt = "2026-12-22T10:00:00Z")
    private val enviados = mutableListOf<Pair<List<AddOrderItemRequest>, Int>>()
    private fun llaveDe(n: Int) = enviados[n].first.first().externalId!!.split(":")[1]
    private fun contesta(vararg respuestas: suspend () -> Result<UpdatedOrder>) {
        val cola = ArrayDeque(respuestas.toList())
        coEvery { repo.addRound("v1", "o1", any(), any()) } coAnswers {
            enviados += thirdArg<List<AddOrderItemRequest>>() to arg<Int>(3)
            cola.removeFirst()()
        }
    }
    private fun alReleer(leida: () -> OrderDetail?) = coEvery { repo.cuentaEnSegundoPlano("v1", "o1") } answers { leida() }
    private fun AgregarProductosViewModel.conShampoo() = apply { abrir(cuenta()); tocar(shampoo) }

    @Test fun `el mismo producto suma en su renglon, y con otro precio o con opciones va aparte`() = runTest(reloj) {
        val m = vm().conShampoo()
        m.tocar(shampoo)
        assertEquals(listOf(2), m.estado.value.lineas.map { it.quantity })
        m.tocar(shampoo.copy(priceValue = 270.0))
        m.agregarConOpciones(shampoo, 3, listOf(SelectedModifier("g", "Tamaño", "m", "Grande", 5_000)), "Para regalo")
        assertEquals(listOf(2, 1, 3), m.estado.value.lineas.map { it.quantity })
        assertEquals(50_000 + 27_000 + 90_000, m.estado.value.totalCents)
        val primero = m.estado.value.lineas.first().id
        m.cambiarCantidad(primero, 5)
        assertEquals(5, m.estado.value.lineas.first().quantity)
        m.cambiarCantidad(primero, 0)
        assertEquals(listOf(1, 3), m.estado.value.lineas.map { it.quantity })
    }

    @Test fun `un producto agotado entra y lo dice`() = runTest(reloj) {
        val m = vm(); m.abrir(cuenta())
        m.tocar(shampoo.copy(trackInventory = true, availableQuantity = 0))
        assertEquals(1, m.estado.value.lineas.size)
        assertTrue(m.estado.value.aviso!!.contains("Shampoo"))
    }

    @Test fun `manda la version que vio la CAJERA con una llave, y al confirmarse cierra e imprime una vez`() = runTest(reloj) {
        contesta({ Result.success(UpdatedOrder("o1", version = 4)) })
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        val (items, version) = enviados.single()
        assertEquals(3, version)
        assertEquals(listOf("p-shampoo"), items.map { it.productId })
        assertEquals("el precio que se vio", 25_000, items.single().displayedUnitPrice)
        assertTrue(items.single().externalId!!.matches(Regex("sync:[^:]+:0")))
        assertNull("se cierra", m.estado.value.cuenta)
        assertEquals("o1", m.agregado.value?.orderId)
        assertNull(m.agregado.value?.cambioDePrecio)
        verify(exactly = 1) {
            comandas.despacharEnFondo("v1", "RES-00000001", match { p -> p.single().lines.map { it.productName } == listOf("Shampoo") &&
                p.single().omitirSinComanda && p.single().configCongelada == configDeCocina }, "o1", any(), any(), any(), any())
        }
    }

    @Test fun `P1 un segundo toque no manda otro, y nada se suma ni se quita mientras viaja`() = runTest(reloj) {
        val respuesta = CompletableDeferred<Result<UpdatedOrder>>()
        contesta({ respuesta.await() })
        val m = vm().conShampoo()
        m.agregar(); runCurrent()
        assertTrue(m.estado.value.enviando)
        val antes = m.estado.value
        m.agregar(); m.tocar(shampoo); m.agregarConOpciones(shampoo, 1, emptyList(), null); m.cambiarCantidad(antes.lineas.single().id, 0); m.cerrar()
        runCurrent()
        assertEquals(antes, m.estado.value)
        respuesta.complete(Result.success(UpdatedOrder("o1", 4))); advanceUntilIdle()
        assertEquals(1, enviados.size)
    }

    @Test fun `P1 se perdio la respuesta y si entro - lo encuentra por su llave y sale su comanda`() = runTest(reloj) {
        contesta({ Result.failure(IOException("se cortó")) })
        alReleer { cuenta(version = 4, debeCents = 60_000, items = conLlave(llaveDe(0))) }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        assertNull(m.estado.value.cuenta)
        assertEquals("o1", m.agregado.value?.orderId)
        verify(exactly = 1) { comandas.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 en duda, el siguiente toque lleva la misma llave y la misma version`() = runTest(reloj) {
        contesta({ Result.failure(IOException("se cortó")) }, { Result.success(UpdatedOrder("o1", 4)) })
        alReleer { cuenta() }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        assertEquals("No sabemos si se agregó. Toca «Agregar» otra vez: no se duplica.", m.estado.value.aviso)
        assertFalse(m.estado.value.enviando)
        verify(exactly = 0) { comandas.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
        m.agregar(); advanceUntilIdle()
        assertEquals(llaveDe(0), llaveDe(1))
        assertEquals(listOf(3, 3), enviados.map { it.second })
        assertEquals("o1", m.agregado.value?.orderId)
    }

    @Test fun `P1 el SERVIDOR colgado - a los 15 s se deja de esperar y no dice que no se agrego`() = runTest(reloj) {
        contesta({ awaitCancellation() })
        coEvery { repo.cuentaEnSegundoPlano("v1", "o1") } coAnswers { awaitCancellation() }
        val m = vm().conShampoo()
        m.agregar(); advanceTimeBy(14_999); runCurrent()
        assertTrue(m.estado.value.enviando)
        advanceUntilIdle()
        assertEquals(20_000L, testScheduler.currentTime)
        assertEquals(TextosDeAgregar.EN_DUDA, m.estado.value.aviso)
    }

    @Test fun `P1 otra caja la cambio - no entra, ve como quedo, y hasta su siguiente toque va con esa version`() = runTest(reloj) {
        contesta({ Result.failure(chocoDeVersion) }, { Result.success(UpdatedOrder("o1", 5)) })
        val deOtraCaja = cuenta(version = 4, debeCents = 60_000, items = conLlave("de-otra-caja"))
        alReleer { deOtraCaja }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        assertEquals("nunca se reenvía solo", 1, enviados.size)
        assertEquals(deOtraCaja, m.estado.value.cuenta)
        assertEquals("Esta cuenta cambió: ahora dice $600.00. Revísala antes de agregar.", m.estado.value.aviso)
        m.agregar(); advanceUntilIdle()
        assertEquals(listOf(3, 4), enviados.map { it.second })
        assertEquals(llaveDe(0), llaveDe(1))
    }

    @Test fun `P1 en duda no se toca lo elegido - si el envio de antes entro y otra caja la cobro, no se pide cobrarlo otra vez`() = runTest(reloj) {
        contesta({ Result.failure(IOException("se cortó")) }, { Result.failure(chocoDeVersion) })
        alReleer { cuenta() }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        val enDuda = m.estado.value
        val renglon = enDuda.lineas.single().id
        m.ponerNota(renglon, null); m.cambiarCantidad(renglon, 2); m.cambiarCantidad(renglon, 0); m.tocar(shampoo)
        m.agregarConOpciones(shampoo, 1, emptyList(), "sin prisa")
        assertEquals("otra selección sería otro envío, y el de antes ya no se reconocería", enDuda, m.estado.value)
        // El primero sí llegó y la otra caja cobró los $600.
        alReleer { cuenta(version = 5, items = conLlave(llaveDe(0)), estado = "COMPLETED", pago = "PAID", acepta = false) }
        m.agregar(); advanceUntilIdle()
        assertEquals(llaveDe(0), llaveDe(1))
        assertEquals("o1", m.agregado.value?.orderId)
        assertNull("nunca «cóbralo en una venta nueva»", m.estado.value.cuenta)
        verify(exactly = 1) { comandas.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `P1 un no al segundo toque sin poder leer la cuenta no aclara el primero - sigue en duda`() = runTest(reloj) {
        contesta({ Result.failure(IOException("se cortó")) }, { Result.failure(http(403, "<html>portal</html>")) }, { Result.failure(chocoDeVersion) })
        alReleer { null }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        m.agregar(); advanceUntilIdle()
        assertEquals(TextosDeAgregar.EN_DUDA, m.estado.value.aviso)
        assertTrue(m.estado.value.congelado)
        m.ponerNota(m.estado.value.lineas.single().id, null)
        // El primero sí había entrado y la otra caja cobró los $600.
        alReleer { cuenta(version = 5, items = conLlave(llaveDe(0)), estado = "COMPLETED", pago = "PAID", acepta = false) }
        m.agregar(); advanceUntilIdle()
        assertEquals(llaveDe(0), llaveDe(2))
        assertEquals("o1", m.agregado.value?.orderId)
    }

    @Test fun `en duda, ni leyendo la cuenta igual se da por no entrado - el primero puede seguir en camino`() {
        assertEquals(DesenlaceDelEnvio.EnDuda, desenlaceDelEnvio(cuenta(), "k1", "Un no", cuenta(), habiaDuda = true))
        assertEquals(DesenlaceDelEnvio.Cambio, desenlaceDelEnvio(cuenta(), "k1", "Un no", cuenta(version = 4), habiaDuda = true))
    }

    @Test fun `en duda se puede salir`() = runTest(reloj) {
        contesta({ Result.failure(IOException()) })
        alReleer { cuenta() }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        m.cerrar()
        assertNull(m.estado.value.cuenta)
    }

    @Test fun `P1 tras un no, se cambia lo elegido y lleva otra llave`() = runTest(reloj) {
        contesta({ Result.failure(http(400, """{"message":"Ese producto ya no existe"}""")) }, { Result.success(UpdatedOrder("o1", 4)) })
        alReleer { cuenta() }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        assertEquals("Ese producto ya no existe", m.estado.value.aviso)
        m.tocar(shampoo)
        assertNull("el aviso era de lo de antes", m.estado.value.aviso)
        m.agregar(); advanceUntilIdle()
        assertNotEquals(llaveDe(0), llaveDe(1))
    }

    @Test fun `otra caja la cobro - lo dice y ya no deja agregar`() = runTest(reloj) {
        contesta({ Result.failure(http(400, """{"message":"Cannot add items to a paid order"}""")) })
        alReleer { cuenta(version = 4, estado = "COMPLETED", pago = "PAID", acepta = false) }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        assertEquals("Esta cuenta ya se cobró. No se agregó: cóbralo en una venta nueva.", m.estado.value.aviso)
        assertFalse(m.estado.value.puedeAgregar)
        m.agregar(); advanceUntilIdle()
        assertEquals(1, enviados.size)
    }

    @Test fun `el precio cambio al guardar - se dice`() = runTest(reloj) {
        contesta({ Result.success(UpdatedOrder("o1", 4, priceChanges = listOf(
            CambioDePrecio(productId = "p-shampoo", productName = "Shampoo", displayedUnitPriceCents = 25_000, unitPriceCents = 27_000)))) })
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        assertTrue(m.agregado.value!!.cambioDePrecio!!.contains("Shampoo"))
    }

    @Test fun `P1 cambia la persona o la sucursal con el selector abierto - se cierra sin mandar nada`() = runTest(reloj) {
        contesta()
        val m = vm(); runCurrent()
        m.conShampoo()
        sesion.value = 2L; runCurrent()
        assertNull(m.estado.value.cuenta)
        m.conShampoo()
        sesion.value = 3L            // cambió y la pantalla todavía no se entera
        m.agregar(); advanceUntilIdle()
        assertEquals(0, enviados.size)
        assertNull(m.estado.value.cuenta)
    }

    @Test fun `P1 cambia la persona con el envio en camino - la comanda sale y el selector no revive`() = runTest(reloj) {
        val respuesta = CompletableDeferred<Result<UpdatedOrder>>()
        contesta({ respuesta.await() })
        val m = vm(); runCurrent()
        m.conShampoo(); m.agregar(); runCurrent()
        sesion.value = 2L; runCurrent()
        assertNull(m.estado.value.cuenta)
        respuesta.complete(Result.success(UpdatedOrder("o1", 4))); advanceUntilIdle()
        verify(exactly = 1) { comandas.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertNull(m.estado.value.cuenta)
        assertNull("no se le dice a otra persona", m.agregado.value)
    }

    @Test fun `todo va a pantallas - no sale papel`() = runTest(reloj) {
        configDeCocina = PrintConfig(stations = listOf(estacion("barra", pantalla = true)), productOverrides = listOf(ProductOverride("p-shampoo", "barra")))
        contesta({ Result.success(UpdatedOrder("o1", 4)) })
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        verify(exactly = 0) { comandas.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
        assertEquals("o1", m.agregado.value?.orderId)
    }

    private fun barra(pantalla: Boolean) =
        PrintConfig(stations = listOf(estacion("barra", pantalla)), productOverrides = listOf(ProductOverride("p-shampoo", "barra")))

    @Test fun `P1 el DUENO prende la pantalla con el envio en camino - sale en papel, la pantalla no ensena lo de antes`() = runTest(reloj) {
        configDeCocina = barra(pantalla = false)
        contesta({ configDeCocina = barra(pantalla = true); Result.success(UpdatedOrder("o1", 4)) })
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        verify(exactly = 1) {
            comandas.despacharEnFondo("v1", any(), match { it.single().configCongelada == barra(pantalla = false) }, "o1", any(), any(), any(), any())
        }
    }

    @Test fun `P1 la prende mientras no se sabe si entro - el siguiente toque decide con lo de cuando salio`() = runTest(reloj) {
        configDeCocina = barra(pantalla = false)
        contesta({ Result.failure(IOException()) }, { Result.failure(chocoDeVersion) })
        alReleer { cuenta() }
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        configDeCocina = barra(pantalla = true)
        alReleer { cuenta(version = 4, items = conLlave(llaveDe(0))) }
        m.agregar(); advanceUntilIdle()
        verify(exactly = 1) { comandas.despacharEnFondo("v1", any(), any(), "o1", any(), any(), any(), any()) }
    }

    @Test fun `P1 el DUENO apago la pantalla y la caja no lo sabe - lo dice el SERVIDOR y sale en papel`() = runTest(reloj) {
        configDeCocina = barra(pantalla = true)
        contesta({ Result.success(UpdatedOrder("o1", 4, estacionesConPantalla = emptyList())) })
        vm().conShampoo().agregar(); advanceUntilIdle()
        verify(exactly = 1) {
            comandas.despacharEnFondo("v1", any(), match { it.single().configCongelada == barra(pantalla = false) }, "o1", any(), any(), any(), any())
        }
    }

    @Test fun `la prendio y la caja no lo sabe - no sale en papel, aparece al cobrar`() = runTest(reloj) {
        configDeCocina = barra(pantalla = false)
        contesta({ Result.success(UpdatedOrder("o1", 4, estacionesConPantalla = listOf("barra"))) })
        vm().conShampoo().agregar(); advanceUntilIdle()
        verify(exactly = 0) { comandas.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `al abrir se ponen al dia las estaciones`() = runTest(reloj) {
        vm().abrir(cuenta()); advanceUntilIdle()
        coVerify(exactly = 1) { impresion.refreshConTope("v1", any()) }
    }

    @Test fun `la hoja que nadie puede reimprimir se avisa, y sin cocina no se dice nada`() = runTest(reloj) {
        contesta({ Result.success(UpdatedOrder("o1", 4)) })
        val m = vm().conShampoo()
        m.agregar(); advanceUntilIdle()
        val alCambiar = mutableListOf<(EstadoDeComanda) -> Unit>()
        verify { comandas.despacharEnFondo(any(), any(), any(), any(), any(), any(), any(), capture(alCambiar)) }
        val sinTrabajo = EstadoDeComanda.NoSalio(listOf("Cocina"), "sin impresora", "RES-00000001")
        alCambiar.single()(sinTrabajo.copy(sinImpresoraDeCocina = true))
        verify(exactly = 0) { libreta.avisarSinTrabajo(any(), any(), any()) }
        alCambiar.single()(sinTrabajo)
        verify(exactly = 1) { libreta.avisarSinTrabajo(sinTrabajo, "v1", any()) }
        coVerify(exactly = 0) { repo.cuentaEnSegundoPlano(any(), any()) }
    }
}
