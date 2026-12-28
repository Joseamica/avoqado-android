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

    private val porAbrir = TerminalCard("tarjeta", "OPEN", 50000, 5000, fits = true, last4 = "4242")
    private val devuelta = porAbrir.copy(state = "RETURNED", refundPaymentId = "r1", returnedAt = "2026-12-25T20:05:00.000Z")

    @Test fun `P1 con algo ya reembolsado en la terminal nunca se manda la devolucion de siempre`() {
        // Cabe entero en el cobro abierto: sin las partes, la caja sacaria tambien lo que ya regreso la terminal.
        val vista = RefundPreview(coveredCents = 50000, parts = listOf(efectivo))
        assertEquals(listOf(efectivo), vista.partesPorConfirmar("abierto", true))
    }

    @Test fun `P1 lo que ya reembolso la terminal se contesta antes de confirmar, aunque lo demas alcance`() {
        fun falta(tarjetas: List<TerminalCard>, partes: Boolean, si: Boolean? = null, porVolver: Boolean = false) =
            faltaPorLaTerminal(tarjetas, partes, { si }, porVolver)
        assertTrue(falta(listOf(devuelta), true)!!.startsWith("Contesta si"))
        assertNull(falta(listOf(devuelta), true, si = true))
        assertNull(falta(listOf(devuelta), true, si = false))
        assertNull("lo que no cabe solo se avisa", falta(listOf(devuelta.copy(fits = false)), true))
        assertEquals("Abre el reembolso de la tarjeta en la terminal.", falta(listOf(porAbrir), false))
        assertNull(falta(listOf(porAbrir), true))
        assertTrue("abierta desde aqui, no se confirma otra cosa mientras", falta(listOf(porAbrir), true, porVolver = true)!!.startsWith("Falta que confirmen"))
        assertNull(falta(emptyList(), false))
        assertTrue("aunque el SERVIDOR ya no la liste", falta(emptyList(), true, porVolver = true)!!.startsWith("Falta que confirmen"))
    }

    @Test fun `P1 solo un no del SERVIDOR que mira la llave prueba que no quedo nada escrito`() {
        fun definitivo(estado: Int, code: String? = null, suyo: Boolean = true) =
            com.avoqado.pos.transactions.data.RefundApiException(estado, "no", code, suyo).esDefinitivo
        assertTrue(definitivo(409, "REFUND_SPLIT_CHANGED"))
        assertTrue(definitivo(400))
        listOf(401, 403, 408, 429, 500, 503).forEach { assertTrue("$it", !definitivo(it)) }
        assertTrue("la llave ya es de otro reembolso", !definitivo(409, "IDEMPOTENCY_KEY_REUSED"))
        // Salen del candado de la venta, antes de mirar la llave: el envío anterior pudo quedar hecho.
        listOf("REFUND_AUTHORITY_UNAVAILABLE", "REFUND_AUTHORITY_CHANGED", "ORDER_LOCK_SCOPE_TOO_LARGE").forEach { assertTrue(it, !definitivo(409, it)) }
        assertTrue("un proxy no prueba nada", !definitivo(409, "REFUND_SPLIT_CHANGED", suyo = false))
    }

    @Test fun `P1 sin permiso solo cuenta si lo dijo el SERVIDOR y fue lo unico que salio`() {
        fun sinPermiso(estado: Int, suyo: Boolean = true, trasOtro: Boolean = false) =
            com.avoqado.pos.transactions.data.RefundApiException(estado, "no", null, suyo, trasOtro).sinPermiso
        listOf(401, 403).forEach { assertTrue("$it", sinPermiso(it)) }
        listOf(400, 408, 409, 429, 500, 503).forEach { assertTrue("$it", !sinPermiso(it)) }
        assertTrue("un proxy no prueba nada", !sinPermiso(403, suyo = false))
        assertTrue("el anterior pudo entrar", !sinPermiso(403, trasOtro = true))
    }

    @Test fun `toda la venta devuelta se dice y no se confunde con elegir un producto`() {
        assertTrue(faltaPorElReparto(Reparto.Listo(RefundPreview(reason = "ALL_RETURNED")), true) { "aviso" }!!.startsWith("Ya se reembolsó toda la venta"))
    }

    @Test fun `la tarjeta se nombra con sus digitos y su hora, y sin ellos no inventa`() {
        assertEquals("$550.00", porAbrir.importe)
        assertEquals("la tarjeta •••• 4242", porAbrir.tarjeta)
        assertEquals("la tarjeta", porAbrir.copy(last4 = null).tarjeta)
        assertEquals("Hoy a las 2:05 p. m.", devuelta.cuandoFue(java.time.LocalDate.of(2026, 12, 25)))
        assertEquals("El 25 de diciembre a las 2:05 p. m.", devuelta.cuandoFue(java.time.LocalDate.of(2026, 12, 26)))
        assertEquals("", porAbrir.cuandoFue())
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

    @Test fun `lo que cubrio la terminal viaja en la pregunta y al confirmar, y sin nada no viaja`() = conServidor { server, repo ->
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"totalCents":30000,"coveredCents":50000,"tipAvailableCents":0,"tipDefault":false,
            "terminalCards":[{"paymentId":"tarjeta","state":"RETURNED","saleCents":50000,"tipCents":5000,"fits":true,"covered":true,
            "refundPaymentId":"r1","returnedAt":"2026-12-25T20:05:00.000Z","last4":"4242"}],
            "parts":[{"paymentId":"abierto","saleCents":30000,"tipCents":0,"method":"CASH","label":null,"refundToGiftCardBalance":false}]}}"""))
        val vista = (repo.previewRefund("abierto", PedidoDeReparto(articulos, aSaldo = false, covers = listOf("r1"))) as Reparto.Listo).vista
        assertEquals(listOf(devuelta), vista.terminalCards)
        assertEquals(50000, vista.coveredCents)
        assertTrue(server.takeRequest().body.readUtf8().contains(""""covers":["r1"]"""))
        val hecho = """{"success":true,"data":{"refundId":"r","amount":300.0,"remainingRefundable":0.0,"status":"COMPLETED"}}"""
        repeat(2) { server.enqueue(MockResponse().setResponseCode(201).setBody(hecho)) }
        repo.issueAssociatedRefund("abierto", "OTHER", items = articulos, parts = listOf(efectivo.paraEnvio(false)), covers = listOf("r1"))
        assertTrue(server.takeRequest().body.readUtf8().contains(""""covers":["r1"]"""))
        repo.issueAssociatedRefund("abierto", "OTHER", items = articulos, parts = listOf(efectivo.paraEnvio(false)), covers = emptyList())
        assertFalse(server.takeRequest().body.readUtf8().contains("covers"))
    }

    @Test fun `al terminar se dice con que se devolvio, con cuanto por cada medio si salio de varios`() {
        assertEquals("$310.00 · Efectivo. Sale de la caja.\n$500.00 · Transferencia. Tú le haces la transferencia.",
            conQueSeDevuelve(listOf(efectivo, transferencia), true, null, "CASH", null))
        assertEquals("Efectivo. Sale de la caja.", conQueSeDevuelve(listOf(efectivo), true, null, "CREDIT_CARD", null))
        assertEquals("Transferencia", conQueSeDevuelve(null, true, "BANK_TRANSFER", "OTHER", "Vales"))
        assertEquals("Vales", conQueSeDevuelve(null, true, null, "OTHER", "Vales"))
        assertEquals("Efectivo", conQueSeDevuelve(null, true, null, "CASH", null))
        assertNull(conQueSeDevuelve(null, true, DEVOLVER_CON_SALDO, "CASH", null))
        // Codex r8 #7: un vale que el negocio cuenta como efectivo sale de la gaveta. Un SERVIDOR anterior no lo dice y queda como siempre.
        val vale = RefundPreviewPart("v", 5000, method = "OTHER", label = "Vales", fromDrawer = true)
        assertEquals("Vales. Sale de la caja.", conQueSeDevuelve(listOf(vale), true, null, "CASH", null))
        assertFalse(hayPartePorFuera(listOf(vale), aSaldo = false))
        assertEquals("Vales. Devuélveselo tú por ese mismo medio.", conQueSeDevuelve(listOf(vale.copy(fromDrawer = null)), true, null, "CASH", null))
        assertEquals("Uber Eats\nLo devuelve Uber Eats, no tú.", conQueSeDevuelve(null, true, null, "OTHER", "Uber Eats", "Lo devuelve Uber Eats, no tú."))
    }

    /** Codex r7 #1: decía el importe con la propina que la cajera acababa de quitar. */
    @Test fun `P1 lo que se dice que se entrega es lo que se mando, con o sin la propina`() {
        val partes = listOf(efectivo, transferencia.copy(tipCents = 2500))
        for (conPropina in listOf(true, false)) {
            val dicho = Regex("""\$([\d.]+)""").findAll(conQueSeDevuelve(partes, conPropina, null, "CASH", null)!!).sumOf { (it.groupValues[1].toDouble() * 100).toInt() }
            assertEquals("propina: $conPropina", partes.map { it.paraEnvio(conPropina) }.sumOf { it.saleCents + it.tipCents }, dicho)
        }
    }

    /** Codex r7 #4: escogido «Saldo a favor», no se decía que una parte regresó a su tarjeta de regalo. */
    @Test fun `P1 a saldo a favor con una tarjeta de regalo en la cuenta se dicen las dos cosas`() {
        val deRegalo = RefundPreviewPart("r", 20000, method = "OTHER", label = "Tarjeta de regalo", refundToGiftCardBalance = true)
        assertEquals("$310.00 · Efectivo. Queda como saldo a favor.\n$200.00 · Tarjeta de regalo. Regresa a su tarjeta de regalo.",
            conQueSeDevuelve(listOf(efectivo, deRegalo), true, DEVOLVER_CON_SALDO, "CASH", null))
        assertFalse("nada lo entrega una persona", hayPartePorFuera(listOf(efectivo, transferencia, deRegalo), aSaldo = true))
        assertFalse(hayPartePorFuera(listOf(efectivo, deRegalo), aSaldo = false))
        assertTrue("la transferencia la hace el negocio", hayPartePorFuera(listOf(efectivo, transferencia), aSaldo = false))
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
