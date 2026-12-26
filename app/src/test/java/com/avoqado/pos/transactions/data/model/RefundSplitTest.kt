package com.avoqado.pos.transactions.data.model

import com.avoqado.pos.transactions.data.RefundRepository
import com.avoqado.pos.transactions.data.RefundApiException
import com.avoqado.pos.transactions.data.AssociatedRefundItem
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:801a9cf9:D2: un producto de $800 pagado $300 + $500 se devuelve en una sola devolución repartida. */
class RefundSplitTest {
    private val efectivo = RefundPreviewPart("abierto", 30000, 1000, "CASH")
    private val transferencia = RefundPreviewPart("otro", 50000, 0, "BANK_TRANSFER")

    @Test fun `todo del cobro abierto es la devolucion de siempre y lo demas se confirma por partes`() {
        assertNull(RefundPreview(parts = listOf(efectivo)).partesPorConfirmar("abierto", false))
        assertNull(RefundPreview(parts = null).partesPorConfirmar("abierto", false))
        assertNull(RefundPreview(parts = emptyList()).partesPorConfirmar("abierto", false))
        assertEquals(listOf(efectivo, transferencia), RefundPreview(parts = listOf(efectivo, transferencia)).partesPorConfirmar("abierto", false))
        assertEquals("una sola parte, pero de OTRO cobro", listOf(transferencia), RefundPreview(parts = listOf(transferencia)).partesPorConfirmar("abierto", false))
        assertNull("cabe aquí y el reparto no cuenta este cobro", RefundPreview(parts = listOf(transferencia)).partesPorConfirmar("abierto", true))
        assertEquals("su servicio en % se pagó en otro", 2, RefundPreview(parts = listOf(efectivo, transferencia)).partesPorConfirmar("abierto", true)?.size)
    }

    @Test fun `si todo salio de otros cobros se dice de cuales, y si salio tambien del abierto no`() {
        assertEquals("Reembolso emitido. Salió de otro cobro de esta cuenta: Transferencia.", avisoSiSalioDeOtro(listOf(transferencia), "abierto"))
        assertNull(avisoSiSalioDeOtro(listOf(efectivo, transferencia), "abierto"))
        assertNull(avisoSiSalioDeOtro(null, "abierto"))
    }

    @Test fun `sin la casilla la propina de cada parte viaja en cero`() {
        assertEquals(RefundPart("abierto", 30000, 1000), efectivo.paraEnvio(true))
        assertEquals(RefundPart("abierto", 30000, 0), efectivo.paraEnvio(false))
    }

    @Test fun `mientras calcula no se confirma, y lo que cabe nunca se queda sin salida`() {
        val aviso = { "aviso" }
        assertTrue(faltaPorElReparto(null, true, aviso)!!.startsWith("Calculando"))
        assertTrue(faltaPorElReparto(null, false, aviso)!!.startsWith("Calculando"))
        assertNull(faltaPorElReparto(Reparto.Fallo(null), true, aviso))
        assertNull(faltaPorElReparto(Reparto.Fallo("no"), true, aviso))
        assertNull(faltaPorElReparto(Reparto.Listo(RefundPreview(reason = "NEEDS_TERMINAL")), true, aviso))
    }

    @Test fun `lo que no cabe dice por que`() {
        val aviso = { "aviso" }
        assertNull(faltaPorElReparto(Reparto.Listo(RefundPreview(parts = listOf(efectivo, transferencia))), false, aviso))
        assertEquals("aviso", faltaPorElReparto(Reparto.Listo(RefundPreview(reason = "NEEDS_TERMINAL")), false, aviso))
        assertEquals("Ya se devolvió", faltaPorElReparto(Reparto.Fallo("Ya se devolvió"), false, aviso))
        assertTrue(faltaPorElReparto(Reparto.Fallo(null), false, aviso)!!.contains("Se intenta otra vez solo"))
        val noAlcanza = Reparto.Listo(RefundPreview(totalCents = 80000, reason = "NOT_ENOUGH", missingCents = 10000))
        assertTrue(faltaPorElReparto(noAlcanza, false, aviso)!!.startsWith("Lo elegido suma $800.00 y así sólo se pueden devolver $700.00 de esta cuenta."))
    }

    @Test fun `cada parte dice quien entrega el dinero`() {
        assertEquals("Sale de la caja.", leyendaDeLaParte(efectivo, false))
        assertEquals("Tú le haces la transferencia.", leyendaDeLaParte(transferencia, false))
        assertEquals("Queda como saldo a favor.", leyendaDeLaParte(efectivo, true))
        val deRegalo = RefundPreviewPart("r", 100, method = "OTHER", label = "Tarjeta de regalo", refundToGiftCardBalance = true)
        assertEquals("la tarjeta de regalo regresa a su tarjeta aunque lo demás vaya a saldo", "Regresa a su tarjeta de regalo.", leyendaDeLaParte(deRegalo, true))
        assertEquals("Tarjeta de regalo", deRegalo.nombre)
        assertEquals("Efectivo", efectivo.nombre)
        // Un vale o una tarjeta de otra terminal: aquí sólo se registra.
        assertEquals("Devuélveselo tú por ese mismo medio.", leyendaDeLaParte(RefundPreviewPart("v", 100, method = "CREDIT_CARD"), false))
    }

    private fun conServidor(prueba: suspend (MockWebServer, RefundRepository) -> Unit) = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val repo = RefundRepository(mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue" },
                OkHttpClient.Builder().retryOnConnectionFailure(false).build())
            repo.baseUrl = server.url("/api/v1").toString().trimEnd('/')
            prueba(server, repo)
        } finally { server.shutdown() }
    }

    private val articulos = listOf(AssociatedRefundItem("i1", 1))

    @Test fun `la vista previa pregunta con propina y lee el reparto`() = conServidor { server, repo ->
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"totalCents":81000,"parts":[
            {"paymentId":"abierto","saleCents":30000,"tipCents":1000,"method":"CASH","label":null,"refundToGiftCardBalance":false},
            {"paymentId":"otro","saleCents":50000,"tipCents":0,"method":"OTHER","label":"Vale","refundToGiftCardBalance":false}],
            "tipAvailableCents":1000,"tipDefault":true,"campoNuevo":1}}"""))
        val vista = repo.previewRefund("abierto", PedidoDeReparto(articulos, aSaldo = false)) as Reparto.Listo
        assertEquals(listOf(30000, 50000), vista.vista.parts!!.map { it.saleCents })
        assertEquals("Vale", vista.vista.parts!![1].nombre)
        assertTrue(vista.vista.tipDefault)
        val peticion = server.takeRequest()
        assertEquals("/api/v1/mobile/venues/venue/payments/abierto/refund/preview", peticion.path)
        assertEquals("""{"items":[{"orderItemId":"i1","quantity":1}],"includeTip":true}""", peticion.body.readUtf8())
    }

    @Test fun `a saldo a favor lo dice, y sin reparto trae la razon`() = conServidor { server, repo ->
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"totalCents":80000,"parts":null,"reason":"NOT_ENOUGH","missingCents":5,"tipAvailableCents":0,"tipDefault":false}}"""))
        val vista = repo.previewRefund("abierto", PedidoDeReparto(articulos, aSaldo = true)) as Reparto.Listo
        assertNull(vista.vista.parts)
        assertEquals("NOT_ENOUGH", vista.vista.reason)
        assertTrue(server.takeRequest().body.readUtf8().contains(""""refundMethod":"STORE_CREDIT""""))
    }

    @Test fun `el rechazo del servidor es definitivo, y un 500 o la red se reintentan`() = conServidor { server, repo ->
        val pedido = PedidoDeReparto(articulos, aSaldo = false)
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"success":false,"message":"Ese producto ya se devolvió"}"""))
        assertEquals(Reparto.Fallo("Ese producto ya se devolvió"), repo.previewRefund("p", pedido))
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"message":"interno"}"""))
        assertEquals(Reparto.Fallo(null), repo.previewRefund("p", pedido))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(Reparto.Fallo(null), repo.previewRefund("p", pedido))
        server.enqueue(MockResponse().setBody("<html>"))
        assertEquals(Reparto.Fallo(null), repo.previewRefund("p", pedido))
    }

    @Test fun `el servidor colgado se rinde a los 8 segundos`() = conServidor { server, repo ->
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val inicio = System.nanoTime()
        assertEquals(Reparto.Fallo(null), repo.previewRefund("p", PedidoDeReparto(articulos, aSaldo = false)))
        assertTrue((System.nanoTime() - inicio) / 1_000_000 in 6_000..12_000)
    }

    @Test fun `al confirmar viajan las partes, y sin partes el cuerpo es el de siempre`() = conServidor { server, repo ->
        val hecho = """{"success":true,"data":{"refundId":"r","amount":800.0,"remainingRefundable":0.0,"status":"COMPLETED","refunds":[]}}"""
        repeat(2) { server.enqueue(MockResponse().setResponseCode(201).setBody(hecho)) }
        val r = repo.issueAssociatedRefund("abierto", "RETURNED_GOODS", items = articulos, idempotencyKey = "llave-1-abcdef",
            parts = listOf(efectivo.paraEnvio(false), transferencia.paraEnvio(false)))
        assertEquals(800.0, r.getOrThrow().amount, 0.0)
        assertTrue(server.takeRequest().body.readUtf8().contains(
            """"parts":[{"paymentId":"abierto","saleCents":30000,"tipCents":0},{"paymentId":"otro","saleCents":50000,"tipCents":0}]"""))
        repo.issueAssociatedRefund("abierto", "RETURNED_GOODS", items = articulos, idempotencyKey = "llave-1-abcdef")
        assertFalse(server.takeRequest().body.readUtf8().contains("parts"))
    }

    @Test fun `el 409 de que cambio el reparto se ensena con las palabras del servidor`() = conServidor { server, repo ->
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"success":false,"code":"REFUND_SPLIT_CHANGED","message":"Lo que queda por devolver cambió. Revisa las cantidades y confirma otra vez."}"""))
        val e = repo.issueAssociatedRefund("abierto", "OTHER", items = articulos, parts = listOf(efectivo.paraEnvio(false))).exceptionOrNull() as RefundApiException
        assertEquals("REFUND_SPLIT_CHANGED", e.code)
        assertTrue(com.avoqado.pos.transactions.presentation.formatRefundError(e, null).startsWith("Lo que queda por devolver cambió"))
    }
}
