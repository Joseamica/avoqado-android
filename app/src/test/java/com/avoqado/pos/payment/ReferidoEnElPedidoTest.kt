package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.loyalty.data.huellaDelCombo
import com.avoqado.pos.payment.Q16PrecioCapturadoTest.Companion.VENUE
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.pedidoDelAlta
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.REFERRAL_DISCOUNT_SOURCE
import com.avoqado.pos.referrals.domain.model.ReferidoDeLaVenta
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:f0195707:D2: el código de quien recomendó viaja DENTRO de la venta (`referralCode`), en línea y en la cola sin red. Antes era una
 * segunda llamada después de cobrar: sin red, con la respuesta perdida o con la app muerta, quien recomendó nunca sumaba.
 */
class ReferidoEnElPedidoTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val tope: org.junit.rules.Timeout = org.junit.rules.Timeout.builder()
        .withTimeout(90, java.util.concurrent.TimeUnit.SECONDS).withLookingForStuckThread(true).build()

    private val producto = CartItem(id = "l1", type = CartItemType.ProductItem("prod-1"), name = "Corte", unitPrice = 10000)
    private val importe = CartItem(id = "l2", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = 10000)
    private val quince = Discount(id = "referral_x", name = "Referido por Ana", value = 15.0, source = REFERRAL_DISCOUNT_SOURCE)

    private fun venta(linea: CartItem = producto, codigo: String? = "ANA-2026", descuento: Discount? = quince) = CartState(
        items = listOf(linea), orderDiscount = descuento, selectedStaffId = "staff-A",
        referido = codigo?.let { ReferidoDeLaVenta(it, "Ana", 15) },
    )

    private fun CartState.pedido(creaOrden: Boolean = false) =
        pedidoDelAlta(totalCents = totalCents, paymentMethod = "CASH", splitType = "FULLPAYMENT", descuentoDeCuentaCreaOrden = creaOrden)

    private fun cuerpo(pedido: CreateOrderRequest) =
        OrderRepository.buildCreateOrderPayload(pedido, staffId = "staff-A", customerId = "cli-1", externalId = "venta-1")

    private fun congelado(fila: Map<String, Any?>) = JSONObject(JSONObject(fila["original"] as String).getString("orderRequest"))

    @Test fun `el cuerpo de la venta lleva el codigo junto a la clienta y a quien vendio`() {
        val c = JSONObject(cuerpo(venta().pedido()))
        assertEquals("ANA-2026", c.optString("referralCode"))
        assertEquals("cli-1", c.getString("customerId"))
        assertEquals("staff-A", c.getString("staffId"))
        assertEquals("el descuento sigue siendo el de la cuenta", 1500, c.getInt("discount"))
    }

    @Test fun `sin referido el cuerpo es byte por byte el de antes`() {
        val sin = cuerpo(venta(codigo = null).pedido())
        assertFalse(JSONObject(sin).has("referralCode"))
        assertEquals("el código es lo único que se agrega", sin, cuerpo(venta().pedido()).replace(""""referralCode":"ANA-2026",""", ""))
    }

    /** Error ya quemado en la terminal: con otra llave quedaban dos cuentas por cobrar. */
    @Test fun `respuesta perdida y codigo cambiado - la misma llave con el codigo nuevo`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.venueId } returns "venue-A"
            every { storage.accessToken } returns "token-QA"
            val repository = OrderRepository(storage, OkHttpClient()).apply { baseUrl = server.url("/api/v1").toString().trimEnd('/') }
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"success":true,"data":{"id":"orden-1","orderNumber":"ORD-7","total":85}}"""))

            assertTrue(repository.createOrder(venta().pedido(), "staff-A", customerId = "cli-1", externalId = "venta-1").isFailure)
            assertTrue(repository.createOrder(venta(codigo = "BETO-2026").pedido(), "staff-A", customerId = "cli-1", externalId = "venta-1").isSuccess)

            val (primera, segunda) = List(2) { JSONObject(server.takeRequest().body.readUtf8()) }
            assertEquals("ANA-2026", primera.optString("referralCode"))
            assertEquals("BETO-2026", segunda.optString("referralCode"))
            assertEquals("venta-1", primera.getString("externalId"))
            assertEquals("venta-1", segunda.getString("externalId"))
        } finally { server.shutdown() }
    }

    @Test fun `sin red la cola guarda la venta con su codigo`() = runBlocking {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            f.realWriters()
            CashPaymentRepository(f.storage, f.dao).queueCashPayment(venta().pedido(), "staff-A", 10000, 1500, null,
                orderExternalId = "venta-1", customerId = "cli-1", idempotencyKey = "cobro-1", venueId = VENUE)
            val c = congelado(f.row("cobro-1"))
            assertEquals("ANA-2026", c.optString("referralCode"))
            assertEquals("cli-1", c.getString("customerId"))
            assertEquals("staff-A", c.getString("staffId"))
        }
    }

    @Test fun `si la app muere al cobrar, el codigo ya estaba en el aparato antes de tocar la red`() = runBlocking {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            f.realWriters()
            CashPaymentRepository(f.storage, f.dao).reservarCobro(venta().pedido(), "staff-A", 10000, 1500, null,
                orderExternalId = "venta-1", customerId = "cli-1", idempotencyKey = "cobro-1", venueId = VENUE)
            assertEquals("ANA-2026", congelado(f.row("cobro-1")).optString("referralCode"))
            assertEquals(0, f.server.requestCount)
        }
    }

    @Test fun `al volver la red la venta de la cola sube con su codigo, una sola vez`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = ServidorFalso(); f.server.dispatcher = falso
            CashPaymentRepository(f.storage, f.dao).queueCashPayment(venta().pedido(), "staff-A", null, null, null,
                orderExternalId = "venta-1", customerId = "cli-1", idempotencyKey = "cobro-1", venueId = VENUE)
            f.service.usarContextoDeSincronizacion(Dispatchers.Unconfined); f.service.start(); f.service.esperarSincronizacionActualQ16()
            f.reopen(); repeat(3) { f.service.syncNow(); f.service.esperarSincronizacionActualQ16() }

            assertEquals("SYNCED", f.row("cobro-1")["syncStatus"])
            assertEquals(listOf("orders", "pay"), falso.peticiones.map { it.first })
            assertEquals("ANA-2026", falso.de("orders").single().optString("referralCode"))
        }
    }

    /** Lo que dejó en disco la versión anterior no conoce el campo: se lee y sube igual que antes. */
    @Test fun `una venta guardada por la version anterior, sin el campo, sigue subiendo`() = runTest {
        val viejo = Json { ignoreUnknownKeys = true }.decodeFromString(CreateOrderRequest.serializer(),
            """{"items":[{"productId":"prod-1","name":"Corte","quantity":1,"unitPrice":10000}],"subtotal":10000,"total":10000,"paymentMethod":"CASH"}""")
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = ServidorFalso(); f.server.dispatcher = falso
            CashPaymentRepository(f.storage, f.dao).queueCashPayment(viejo, "staff-A", null, null, null,
                orderExternalId = "venta-vieja", customerId = "cli-1", idempotencyKey = "cobro-viejo", venueId = VENUE)
            f.service.usarContextoDeSincronizacion(Dispatchers.Unconfined); f.service.start(); f.service.esperarSincronizacionActualQ16()
            f.reopen(); repeat(3) { f.service.syncNow(); f.service.esperarSincronizacionActualQ16() }

            assertEquals("SYNCED", f.row("cobro-viejo")["syncStatus"])
            assertFalse(falso.de("orders").single().has("referralCode"))
        }
    }

    @Test fun `el codigo sobrevive al pedido guardado como texto`() {
        val ida = Json.encodeToString(venta().pedido())
        assertEquals("ANA-2026", Json.decodeFromString(CreateOrderRequest.serializer(), ida).referralCode)
    }

    /** Con tarjeta en la terminal la venta nace antes; en efectivo el código va en el cobro rápido. */
    @Test fun `una venta de puros importes con referido lleva orden solo si quien arma el pedido lo dice`() {
        assertTrue("con 15 %", OrderRepository.aceptaCrearOrden(venta(importe).pedido(creaOrden = true)))
        assertTrue("programa en 0 %", OrderRepository.aceptaCrearOrden(venta(importe, descuento = null).pedido(creaOrden = true)))
        assertFalse("sin permiso sigue como hoy", OrderRepository.aceptaCrearOrden(venta(importe).pedido()))
        assertFalse("sin referido ni descuento, cobro rapido", OrderRepository.aceptaCrearOrden(
            venta(importe, codigo = null, descuento = null).pedido(creaOrden = true)))
    }

    private fun cobroRapido(codigo: String?) = OrderRepository.buildFastPaymentPayload(venueId = "venue-A", amount = 8500, tip = 0,
        splitType = "FULLPAYMENT", staffId = "staff-A", idempotencyKey = "cobro-1", customerId = "cli-1", referralCode = codigo)

    @Test fun `el cobro rapido lleva el codigo, y sin referido es byte por byte el de antes`() {
        assertEquals("ANA-2026", JSONObject(cobroRapido("ANA-2026")).optString("referralCode"))
        assertFalse(JSONObject(cobroRapido(null)).has("referralCode"))
        assertEquals(cobroRapido(null), cobroRapido("ANA-2026").replace(""","referralCode":"ANA-2026"""", ""))
    }

    /** Codex r1 #1: sin red sigue siendo un cobro rápido (`payments:create`): perder «Crear órdenes» no deja el efectivo sin subir. */
    @Test fun `puros importes sin red - la cola sube el cobro rapido con su codigo, sin crear orden`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = ServidorFalso(); f.server.dispatcher = falso
            CashPaymentRepository(f.storage, f.dao).queueCashPayment(venta(importe).pedido(), "staff-A", null, null, null,
                orderExternalId = "venta-1", customerId = "cli-1", idempotencyKey = "cobro-1", venueId = VENUE)
            assertEquals("FAST", f.row("cobro-1")["paymentType"])
            f.service.usarContextoDeSincronizacion(Dispatchers.Unconfined); f.service.start(); f.service.esperarSincronizacionActualQ16()
            f.reopen(); repeat(3) { f.service.syncNow(); f.service.esperarSincronizacionActualQ16() }

            assertEquals("SYNCED", f.row("cobro-1")["syncStatus"])
            assertEquals(listOf("fast"), falso.peticiones.map { it.first })
            val cuerpo = falso.de("fast").single()
            assertEquals("ANA-2026", cuerpo.optString("referralCode"))
            assertEquals("cli-1", cuerpo.getString("customerId"))
            assertEquals("staff-A", cuerpo.getString("staffId"))
        }
    }

    @Test fun `el cobro de una orden no repite el codigo - ya viajo al crearla`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = ServidorFalso(); f.server.dispatcher = falso
            CashPaymentRepository(f.storage, f.dao).queueCashPayment(venta().pedido(), "staff-A", null, null, null,
                orderExternalId = "venta-1", customerId = "cli-1", idempotencyKey = "cobro-1", venueId = VENUE)
            f.service.usarContextoDeSincronizacion(Dispatchers.Unconfined); f.service.start(); f.service.esperarSincronizacionActualQ16()
            f.reopen(); repeat(3) { f.service.syncNow(); f.service.esperarSincronizacionActualQ16() }
            assertFalse(falso.de("pay").single().has("referralCode"))
        }
    }

    /** La única huella del contenido de la venta: cambiar quién recomendó no invalida la cotización del combo. */
    @Test fun `el codigo no entra en la huella de la venta`() {
        val conPremio = venta().copy(pendingStampReward = PremioPorAplicar("rw1", "Combo", "COMBO", null))
        assertEquals(huellaDelCombo(conPremio), huellaDelCombo(conPremio.copy(referido = ReferidoDeLaVenta("BETO-2026", "Beto", 15))))
    }
}
