package com.avoqado.pos.transactions

import com.avoqado.pos.transactions.data.RefundRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.transactions.data.model.RefundPreviewPart
import com.avoqado.pos.transactions.data.model.saleDeLaCaja
import com.avoqado.pos.transactions.presentation.BorradorDelReembolso
import com.avoqado.pos.transactions.presentation.llaveDelReembolso
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:79185340:D3: un reembolso por importe (o 1 de varias piezas) se registraba dos o tres veces si se perdía la respuesta: OkHttp
 * lo reenviaba solo y la cajera podía volver a tocar. Con la misma llave, el SERVIDOR devuelve el reembolso que ya existe.
 */
class LlaveDelReembolsoTest {
    @Test fun `el mismo reembolso vuelve a salir con la misma llave`() {
        val primera = llaveDelReembolso(null, "pago|$50") { "llave-1-abcdef" }
        val otraVez = llaveDelReembolso(primera, "pago|$50") { "llave-2-abcdef" }
        assertEquals("llave-1-abcdef", primera.second)
        assertEquals(primera, otraVez)
    }

    @Test fun `si la cajera cambia el importe es otro reembolso y lleva otra llave`() {
        val primera = llaveDelReembolso(null, "pago|$50") { "llave-1-abcdef" }
        val otra = llaveDelReembolso(primera, "pago|$40") { "llave-2-abcdef" }
        assertEquals("llave-2-abcdef", otra.second)
        assertNotEquals(primera.second, otra.second)
    }

    @Test fun `la llave de fabrica la acepta el servidor`() {
        val (_, llave) = llaveDelReembolso(null, "x")
        assertTrue(llave, Regex("^[A-Za-z0-9_-]{8,64}$").matches(llave))
    }

    @Test fun `el reembolso comun manda la llave en el cuerpo`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val repo = RefundRepository(mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue" }, OkHttpClient())
            repo.baseUrl = server.url("/api/v1").toString().trimEnd('/')
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"success":true,"data":{"refundId":"r","amount":50.0,"remainingRefundable":130.0,"status":"COMPLETED"}}"""))
            repo.issueAssociatedRefund("payment", "RETURNED_GOODS", amountCents = 5000, refundMethod = "CASH", idempotencyKey = "llave-1-abcdef")
            assertTrue(server.takeRequest().body.readUtf8().contains(""""idempotencyKey":"llave-1-abcdef""""))
        } finally { server.shutdown() }
    }

    // MARK: - hz:d412f812:D4

    @Test fun `la caja viaja solo cuando se dice`() {
        val repo = RefundRepository(mockk(relaxed = true), OkHttpClient())
        assertTrue(!repo.cuerpoDeReembolso("RETURNED_GOODS", amountCents = 5000).contains("cajaDelCobro"))
        assertTrue(repo.cuerpoDeReembolso("RETURNED_GOODS", amountCents = 5000, cajaDelCobro = "NINGUNA").contains(""""cajaDelCobro":"NINGUNA""""))
    }

    @Test fun `solo lo que sale en billetes de la caja pregunta por ella`() {
        fun sale(escogido: String?, original: String?, quien: String? = null, partes: List<RefundPreviewPart>? = null, regalo: Boolean = false) =
            saleDeLaCaja(partes, escogido, original, quien, regalo)
        val efectivo = RefundPreviewPart(paymentId = "a", method = "CASH", saleCents = 1, tipCents = 0)
        val tarjeta = RefundPreviewPart(paymentId = "b", method = "CREDIT_CARD", saleCents = 1, tipCents = 0)
        assertTrue("como se pagó", sale(null, "CASH"))
        assertTrue("una tarjeta devuelta en efectivo", sale("CASH", "CREDIT_CARD"))
        assertTrue("un vale que cuenta como efectivo", sale(null, "OTHER", quien = "CASH_DRAWER"))
        assertTrue("repartida: basta una parte", sale(null, "CREDIT_CARD", partes = listOf(tarjeta, efectivo)))
        assertTrue("transferencia", !sale("BANK_TRANSFER", "CASH"))
        assertTrue("saldo a favor", !sale("STORE_CREDIT", "CASH", partes = listOf(efectivo)))
        assertTrue("a su tarjeta de regalo", !sale(null, "CASH", regalo = true))
        val regalo = RefundPreviewPart(paymentId = "c", method = "GIFT_CARD", saleCents = 1, tipCents = 0, refundToGiftCardBalance = true)
        assertTrue("P1 repartida y abierta desde su cobro con tarjeta de regalo", sale(null, "GIFT_CARD", partes = listOf(regalo, efectivo), regalo = true))
        assertTrue("sólo la tarjeta de regalo", !sale(null, "GIFT_CARD", partes = listOf(regalo), regalo = true))
        assertTrue("tarjeta", !sale(null, "CREDIT_CARD"))
        assertTrue("repartida sin efectivo", !sale(null, "CASH", partes = listOf(tarjeta)))
    }

    @Test fun `la llave sobrevive a girar la tableta 10 minutos despues del ultimo envio aunque la hoja lleve mas abierta`() {
        val pago = "pago-d3-gira"
        BorradorDelReembolso.reanudar(pago, ahora = 0)
        BorradorDelReembolso.estado<Pair<String, String>?>(pago, "llave") { null }.value = "firma" to "llave-1-abcdef"
        BorradorDelReembolso.tocar(pago, ahora = 15 * 60_000L)   // envía a los 15 min de abrir la hoja
        assertTrue(BorradorDelReembolso.reanudar(pago, ahora = 20 * 60_000L))   // gira 5 min después
        assertEquals("llave-1-abcdef", BorradorDelReembolso.estado<Pair<String, String>?>(pago, "llave") { null }.value?.second)
        BorradorDelReembolso.olvidar(pago)
    }

    @Test fun `con la hoja abierta una hora la llave sobrevive a girar porque cuenta desde que la hoja dejo de verse`() {
        val pago = "pago-d3-hora"
        BorradorDelReembolso.reanudar(pago, ahora = 0)
        BorradorDelReembolso.estado<Pair<String, String>?>(pago, "llave") { null }.value = "firma" to "llave-1-abcdef"
        BorradorDelReembolso.tocar(pago, ahora = 60_000L)            // envía al minuto
        BorradorDelReembolso.tocar(pago, ahora = 60 * 60_000L)       // la hoja se desmonta al girar, una hora después
        assertTrue(BorradorDelReembolso.reanudar(pago, ahora = 60 * 60_000L + 300))
        assertEquals("llave-1-abcdef", BorradorDelReembolso.estado<Pair<String, String>?>(pago, "llave") { null }.value?.second)
        BorradorDelReembolso.olvidar(pago)
    }

    @Test fun `un borrador abandonado con llave caduca 10 minutos despues del ultimo envio`() {
        val pago = "pago-d3-caduca"
        BorradorDelReembolso.reanudar(pago, ahora = 0)
        BorradorDelReembolso.estado<Pair<String, String>?>(pago, "llave") { null }.value = "firma" to "llave-1-abcdef"
        BorradorDelReembolso.tocar(pago, ahora = 60_000L)
        assertEquals(false, BorradorDelReembolso.reanudar(pago, ahora = 60_000L + BorradorDelReembolso.VIGENCIA_MS + 1))
        assertEquals(null, BorradorDelReembolso.estado<Pair<String, String>?>(pago, "llave") { null }.value)
        BorradorDelReembolso.olvidar(pago)
    }
}
