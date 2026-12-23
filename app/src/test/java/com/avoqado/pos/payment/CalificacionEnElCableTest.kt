package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * hz:e37ffebf:D4: la calificación del cliente viaja en los cuerpos del cobro en efectivo (`/fast`, `/pay` y el reenvío de la cola). Va
 * como TEXTO: el esquema de `/fast` rechaza un número (400) y se perdería el registro del cobro. Sin calificación el cuerpo es el de antes.
 */
class CalificacionEnElCableTest {

    private fun fast(rating: Int?) = OrderRepository.buildFastPaymentPayload("v1", 3992, 0, "FULLPAYMENT", "s1", "k1", rating = rating)

    private fun reenvio(rating: Int?, esCobroDeOrden: Boolean) = Json.parseToJsonElement(
        PaymentSyncService.buildReplayBody(
            PendingPaymentEntity(id = "k1", venueId = "v1", staffId = "s1", amountCents = 3992, tipCents = 0, method = "CASH",
                paymentType = if (esCobroDeOrden) "ORDER" else "FAST", orderId = "o1".takeIf { esCobroDeOrden }, rating = rating),
            "v1", esCobroDeOrden,
        ),
    ).jsonObject

    @Test
    fun `fast manda las estrellas como texto`() {
        assertEquals(JsonPrimitive("4"), Json.parseToJsonElement(fast(4)).jsonObject["reviewRating"])
    }

    @Test
    fun `sin calificacion o fuera de 1 a 5 el cuerpo de fast queda igual`() {
        val sin = OrderRepository.buildFastPaymentPayload("v1", 3992, 0, "FULLPAYMENT", "s1", "k1")
        for (rating in listOf(null, 0, 6, -1)) assertEquals("rating=$rating", sin, fast(rating))
    }

    @Test
    fun `pay manda las estrellas como texto y sin ellas no lleva el campo`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.venueId } returns "v1"
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
            }.build()
            val repo = OrderRepository(storage, client)
            repeat(2) { server.enqueue(MockResponse().setBody("""{"success":true,"payment":{"id":"pay-1"}}""")) }
            repo.recordCashPayment("o1", amount = 3992, staffId = "s1", idempotencyKey = "k1", rating = 5)
            repo.recordCashPayment("o1", amount = 3992, staffId = "s1", idempotencyKey = "k2")
            assertEquals(JsonPrimitive("5"), Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["reviewRating"])
            assertFalse(Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject.containsKey("reviewRating"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `la cola manda las estrellas guardadas en la fila, a pay y a fast`() {
        for (esCobroDeOrden in listOf(true, false)) {
            assertEquals(JsonPrimitive("4"), reenvio(4, esCobroDeOrden)["reviewRating"])
            assertFalse(reenvio(null, esCobroDeOrden).containsKey("reviewRating"))
        }
    }
}
