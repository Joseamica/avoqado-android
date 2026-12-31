package com.avoqado.pos.payment.data

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.OrderItemRequest
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.buildOrderItemRequests
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** El cuerpo de la venta con un descuento automático (hz:3d4be3d8:D3): en línea y en la fila sin red es el MISMO armador. */
class OrderRepositoryAutomaticoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val auto = AutomaticoDelRenglon("regla-1", "Hora feliz", 15.0, "firma-1", "2026-12-29T00:30:00Z")
    private val limonada = CartItem(
        id = "l1", type = CartItemType.ProductItem("p1"), name = "Limonada", unitPrice = 10_000, automatico = auto,
        catalogAt = "2026-12-29T00:00:00.000Z",
    )
    private val enElCable = Json.parseToJsonElement("""{"firma":"firma-1","addedAt":"2026-12-29T00:30:00Z"}""")

    private fun venta(vararg items: OrderItemRequest, totalVisto: Int? = null) = CreateOrderRequest(
        items = items.toList(), subtotal = 10_000, total = 8_500, paymentMethod = "CASH", stampRewardExpectedTotal = totalVisto,
    )

    private fun renglon(cuerpo: String): JsonObject = Json.parseToJsonElement(cuerpo).jsonObject["items"]!!.jsonArray.single().jsonObject

    private fun delCarrito(item: CartItem) = buildOrderItemRequests(listOf(item)).single()

    @Test
    fun `P1 en linea viaja en el renglon`() {
        assertEquals(enElCable, renglon(OrderRepository.buildCreateOrderPayload(venta(delCarrito(limonada)), "staff-1"))["autoDiscount"])
    }

    /** Lo que queda escrito en la fila sin red: `PaymentSyncService` reenvía este texto tal cual, también tras reiniciar o actualizar la app. */
    private suspend fun enLaFila(item: CartItem, clienta: String? = null): String {
        val storage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }
        val fila = slot<PendingPaymentEntity>()
        val dao = mockk<PendingPaymentDao>(relaxed = true) {
            coEvery { getPendingCount() } returns flowOf(0)
            coEvery { getFailedCount() } returns flowOf(0)
            coEvery { insert(capture(fila)) } returns Unit
        }

        CashPaymentRepository(storage, dao).queueCashPayment(venta(delCarrito(item)), "staff-1", 10_000, 1_500, null, customerId = clienta)
        return fila.captured.orderRequestJson!!
    }

    @Test
    fun `P1 la fila sin red guarda ya escrito lo que va a mandar`() = runTest {
        assertEquals(enElCable, renglon(enLaFila(limonada))["autoDiscount"])
    }

    /** hz:2eb4740a:D14: el importe nunca viaja; el SERVIDOR lo calcula con la regla que firmó. */
    @Test
    fun `P1 un monto viaja como un porcentaje, en linea y en la fila, sin decir cuanto es`() = runTest {
        val corte = limonada.copy(unitPrice = 5_000, quantity = 3, automatico = auto.copy(porcentaje = 0.0, montoCents = 1_000))
        listOf(OrderRepository.buildCreateOrderPayload(venta(delCarrito(corte)), "staff-1"), enLaFila(corte)).forEach { cuerpo ->
            assertEquals(enElCable, renglon(cuerpo)["autoDiscount"])
            assertFalse(cuerpo, "montoCents" in cuerpo)
        }
    }

    /** hz:2eb4740a:D14: con eso el SERVIDOR decide otra vez si cambia la clienta. La fila lo guarda escrito: nunca es la hora de subirlo. */
    @Test
    fun `P1 cuando se agrego y los que se le quitaron viajan en el renglon, en linea y en la fila, lleve o no descuento`() = runTest {
        val deLupita = limonada.copy(agregadoEn = "2026-12-29T00:20:00Z", automaticosQuitados = setOf("regla-9"))
        val quitado = deLupita.copy(automaticoQuitado = true)
        val deCortesia = deLupita.copy(isCortesia = true, cortesiaReason = "Demora")
        listOf(
            Triple(deLupita, enElCable, """["regla-9"]"""),
            Triple(quitado, null, """["regla-9","regla-1"]"""),
            Triple(deCortesia, null, """["regla-9"]"""),
            Triple(deLupita.copy(automatico = null, automaticosQuitados = emptySet()), null, null),
        ).forEach { (item, automatico, quitados) ->
            val enLinea = OrderRepository.buildCreateOrderPayload(venta(delCarrito(item)), "staff-1", customerId = "c-lupita")
            val fila = enLaFila(item, clienta = "c-lupita")
            listOf(enLinea, fila).forEach { cuerpo ->
                val r = renglon(cuerpo)
                assertEquals("\"2026-12-29T00:20:00Z\"", r["addedAt"].toString())
                assertEquals(quitados, r["removedAutoDiscounts"]?.toString())
                assertEquals(automatico, r["autoDiscount"])
                assertEquals("\"c-lupita\"", Json.parseToJsonElement(cuerpo).jsonObject["customerId"].toString())
            }
        }
    }

    @Test
    fun `P1 con cortesia, otro descuento o precio a mano no se escribe aunque el renglon lo traiga`() {
        val conAuto = delCarrito(limonada)
        listOf(
            conAuto.copy(isCortesia = true, cortesiaReason = "Cumpleaños"),
            conAuto.copy(discountId = "d1"),
            conAuto.copy(adjustedUnitPrice = 9_000),
        ).forEach { assertNull(renglon(OrderRepository.buildCreateOrderPayload(venta(it), "staff-1"))["autoDiscount"]) }
    }

    @Test
    fun `sin automatico el cuerpo queda byte a byte como antes, en linea y en la fila`() {
        val sin = venta(delCarrito(limonada.copy(automatico = null)))
        val renglon = """{"productId":"p1","quantity":1,"displayedUnitPrice":10000,"catalogAt":"2026-12-29T00:00:00.000Z","externalId":"l1"}"""
        val comun = """"staffId":"staff-1","orderType":"TAKEOUT","source":"AVOQADO_ANDROID","externalId":"venta-1","subtotal":10000,"tip":0,"total":8500,"paymentMethod":"CASH""""

        assertEquals("""{"items":[$renglon],$comun}""", OrderRepository.buildCreateOrderPayload(sin, "staff-1", externalId = "venta-1"))
        assertEquals(
            """{"items":[$renglon],$comun,"isOfflineReplay":true,"createdAtLocal":5}""",
            OrderRepository.buildCreateOrderPayload(sin, "staff-1", externalId = "venta-1", isOfflineReplay = true, createdAtLocal = 5),
        )
    }

    @Test
    fun `P1 con premio de sellos el renglon que vio el cliente y su automatico viajan juntos`() {
        // El SERVIDOR compara `displayedLineTotal` con su propia rebaja: sin `autoDiscount` contestaría 409 `ORDER_TOTAL_CHANGED`.
        val r = renglon(
            OrderRepository.buildCreateOrderPayload(venta(delCarrito(limonada), totalVisto = 8_500), "staff-1", stampRewardId = "premio-1"),
        )
        assertEquals("8500", r["displayedLineTotal"].toString())
        assertEquals(enElCable, r["autoDiscount"])
    }

    @Test
    fun `una firma que el SERVIDOR no reconoce es un no con su texto, y no se guarda para despues`() = runBlocking {
        val texto = "Un descuento de esta venta no se pudo comprobar. Quítalo y vuelve a cobrar."
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(
                MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setHeader("X-Correlation-ID", "c")
                    .setBody("""{"code":"AUTO_DISCOUNT_INVALIDO","message":"$texto"}"""),
            )
            val storage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1"; every { accessToken } returns "token" }
            val repository = OrderRepository(storage, OkHttpClient()).apply { baseUrl = server.url("/api/v1").toString().trimEnd('/') }

            val e = repository.createOrder(venta(delCarrito(limonada)), "staff-1").exceptionOrNull() as OrderRepository.ServerException

            assertEquals(texto, e.message)
            assertEquals("AUTO_DISCOUNT_INVALIDO", e.codigo)
            assertTrue("el siguiente «Cobrar» estrena llave", e.rechazoDeLaApi)
            assertFalse(OrderRepository.isQueueableError(e) || OrderRepository.isQueueableHttpCode(e.code))
            assertEquals(enElCable, renglon(server.takeRequest().body.readUtf8())["autoDiscount"])
        } finally { server.shutdown() }
    }
}
