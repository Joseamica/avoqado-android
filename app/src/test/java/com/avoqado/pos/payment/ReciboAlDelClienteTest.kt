package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.payment.data.OrderRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** hz:e255fb63:D1: quien cobra no ve el correo ni el teléfono del cliente; manda su ficha y el SERVIDOR los resuelve. */
class ReciboAlDelClienteTest {

    private lateinit var server: MockWebServer
    private lateinit var ventas: OrderRepository
    private val storage = mockk<SecureStorage>(relaxed = true)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        every { storage.venueId } returns "venue-1"
        every { storage.accessToken } returns "token"
        ventas = OrderRepository(storage, OkHttpClient())
        ventas.baseUrl = server.url("/api/v1").toString().trimEnd('/')
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `P1 el recibo al del cliente manda su ficha y nunca un correo o telefono vacio`() = runBlocking {
        repeat(3) { server.enqueue(MockResponse().setBody("""{"success":true}""")) }

        ventas.sendReceiptEmail("pago", null, recipientCustomerId = "ana").getOrThrow()
        ventas.sendReceiptWhatsApp("pago", null, recipientCustomerId = "ana").getOrThrow()
        ventas.sendReceiptEmail("pago", "x@correo.mx").getOrThrow()

        fun cuerpo(ruta: String) = server.takeRequest().let {
            assertTrue(it.path!!.endsWith(ruta))
            Json.parseToJsonElement(it.body.readUtf8()).jsonObject.mapValues { v -> v.value.toString().trim('"') }
        }
        assertEquals(mapOf("recipientCustomerId" to "ana", "paymentId" to "pago"), cuerpo("/receipts/send-email"))
        assertEquals(mapOf("recipientCustomerId" to "ana", "paymentId" to "pago"), cuerpo("/receipts/send-whatsapp"))
        assertEquals(mapOf("email" to "x@correo.mx", "paymentId" to "pago"), cuerpo("/receipts/send-email"))
    }

    @Test
    fun `el SERVIDOR explica por que no pudo mandarlo al del cliente`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"message":"Este cliente no tiene correo guardado."}"""))
        assertEquals(
            "Este cliente no tiene correo guardado.",
            ventas.sendReceiptEmail("pago", null, recipientCustomerId = "ana").exceptionOrNull()?.message,
        )
    }
}
