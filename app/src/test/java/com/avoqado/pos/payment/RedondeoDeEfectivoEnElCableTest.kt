package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.payment.data.CanalDelCobro
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.ResultadoDeEfectivoPorLlave
import com.avoqado.pos.pos.data.model.avisoDeCambioDePrecio
import com.avoqado.pos.sync.data.SalesNoticeSnapshot
import com.avoqado.pos.sync.presentation.lineaDeRedondeo
import com.avoqado.pos.sync.presentation.salesNoticeResultWarnings
import com.avoqado.pos.sync.presentation.salesNoticeServerMoney
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test

/**
 * Redondeo de efectivo (Task 9): el ajuste `r` viaja en el cable (`/fast`, `/pay`, la cola), y TODA comprobación de lo registrado
 * compara por separado la venta exacta y lo retenido (`amount + tip + terceros + r`) contra la fila final; el gerente ve los dos `r`.
 */
class RedondeoDeEfectivoEnElCableTest {

    private val captura = CapturaDelCobro(
        venueId = "v1", key = "k1", orderId = "o1", amountCents = 3992, tipCents = 0, splitType = "FULLPAYMENT", method = "CASH",
        cashTenderedCents = 5000, changeCents = 1000,
    )

    private fun pago(amount: Int = 3992, retained: Int? = 4000, rounding: Int? = 8) =
        """{"success":true,"payment":{"paymentId":"pay-1","orderId":"o1","status":"COMPLETED","amount":$amount,"tipAmount":0,""" +
            """"method":"CASH","splitType":"FULLPAYMENT"${retained?.let { ",\"cashRetainedCents\":$it" } ?: ""}""" +
            """${rounding?.let { ",\"cashRoundingCents\":$it" } ?: ""}}}"""

    private fun evaluar(body: String, firmado: Int, c: CapturaDelCobro = captura, importeFinal: Int? = null) = ConciliacionDelCobro.evaluar(
        ConciliacionDelCobro.guardarCaptura(c), "v1", "k1", CanalDelCobro.ORDER, body, redondeoFirmadoCents = firmado, importeFinalCents = importeFinal,
    )

    // MARK: - El cuerpo de /fast y el reenvío de la cola

    @Test
    fun `fast con ajuste lleva los dos campos y sin ajuste el cuerpo queda como hoy`() {
        val hoy = OrderRepository.buildFastPaymentPayload("v1", 3992, 0, "FULLPAYMENT", "s1", "k1")
        val conCero = OrderRepository.buildFastPaymentPayload("v1", 3992, 0, "FULLPAYMENT", "s1", "k1", cashRoundingCents = 0, cashRoundingMode = "UP")
        assertEquals(hoy, conCero)
        val con = Json.parseToJsonElement(
            OrderRepository.buildFastPaymentPayload("v1", 3992, 0, "FULLPAYMENT", "s1", "k1", cashRoundingCents = 8, cashRoundingMode = "UP"),
        ).jsonObject
        assertEquals(8, con["cashRoundingCents"]!!.jsonPrimitive.int)
        assertEquals("UP", con["cashRoundingMode"]!!.jsonPrimitive.content)
        assertEquals(3992, con["amount"]!!.jsonPrimitive.int)
    }

    @Test
    fun `la cola manda el ajuste y el modo GUARDADOS en la fila, nunca el vigente`() {
        val fila = PendingPaymentEntity(
            id = "k1", venueId = "v1", staffId = "s1", amountCents = 3992, tipCents = 0, method = "CASH", paymentType = "FAST",
            cashRoundingCents = -42, cashRoundingMode = "DOWN",
        )
        val cuerpo = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(fila, "v1", esCobroDeOrden = false)).jsonObject
        assertEquals(-42, cuerpo["cashRoundingCents"]!!.jsonPrimitive.int)
        assertEquals("DOWN", cuerpo["cashRoundingMode"]!!.jsonPrimitive.content)
        val sinAjuste = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(fila.copy(cashRoundingCents = 0, cashRoundingMode = null), "v1", false)).jsonObject
        assertFalse(sinAjuste.containsKey("cashRoundingCents"))
        assertFalse(sinAjuste.containsKey("cashRoundingMode"))
    }

    @Test
    fun `el servidor lee el ajuste con signo de payment, data o la raiz`() {
        assertEquals(8, OrderRepository.extractCashRoundingCentsFromResponse(pago()))
        assertEquals(-42, OrderRepository.extractCashRoundingCentsFromResponse("""{"success":true,"data":{"cashRoundingCents":-42}}"""))
        assertNull(OrderRepository.extractCashRoundingCentsFromResponse(pago(rounding = null)))
    }

    // MARK: - ConciliacionDelCobro

    @Test
    fun `respuesta con el ajuste firmado y lo retenido cuadra y guarda los dos ajustes`() {
        val e = evaluar(pago(), firmado = 8)
        assertTrue(e.aplicado)
        assertNull(e.motivo)
        val r = Json.parseToJsonElement(e.resultadoJson!!).jsonObject
        assertEquals(8, r["cashRoundingCents"]!!.jsonPrimitive.int)
        assertEquals(8, r["cashRoundingFirmadoCents"]!!.jsonPrimitive.int)
        assertEquals(4000, r["cashRetainedCents"]!!.jsonPrimitive.int)
    }

    @Test
    fun `respuesta coherente pero con otro ajuste queda diferente aunque la venta exacta cuadre`() {
        val e = evaluar(pago(retained = 3992, rounding = 0), firmado = 8)
        assertTrue(e.aplicado)
        assertEquals(ConciliacionDelCobro.DIFERENCIA, e.motivo)
        assertTrue(e.camposDiferentes.containsAll(listOf("cashRoundingCents", "cashRetainedCents")))
        assertFalse("la venta exacta cuadra", "amountCents" in e.camposDiferentes)
        val r = Json.parseToJsonElement(e.resultadoJson!!).jsonObject
        assertEquals(0, r["cashRoundingCents"]!!.jsonPrimitive.int)
        assertEquals(8, r["cashRoundingFirmadoCents"]!!.jsonPrimitive.int)
    }

    @Test
    fun `ajuste negativo firmado y registrado cuadra`() {
        val c = captura.copy(amountCents = 3992)
        assertNull(evaluar(pago(retained = 3950, rounding = -42), firmado = -42, c = c).motivo)
    }

    @Test
    fun `un exito que no devuelve el ajuste mandado queda sin confirmar, no como cuadrado`() {
        val e = evaluar(pago(retained = null, rounding = null), firmado = 8)
        assertTrue("cashRoundingCents" in e.camposNoComprobados)
        assertFalse(Json.parseToJsonElement(e.resultadoJson!!).jsonObject.containsKey("cashRoundingCents"))
    }

    @Test
    fun `sin ajuste en ningun lado el resultado es el de hoy`() {
        val e = evaluar(pago(retained = 3992, rounding = null), firmado = 0)
        assertNull(e.motivo)
        assertFalse(e.resultadoJson!!.contains("cashRounding"))
    }

    @Test
    fun `tras corregir el precio la comprobacion compara contra la fila final`() {
        // La captura dice 3992 (lo que vio la cajera); la fila final, 3982 con r −32 (mismo escalón, «hacia abajo»).
        val e = evaluar(pago(amount = 3982, retained = 3950, rounding = -32), firmado = -32, importeFinal = 3982)
        assertNull(e.motivo)
        assertEquals("sin la fila final es diferencia", ConciliacionDelCobro.DIFERENCIA,
            evaluar(pago(amount = 3982, retained = 3950, rounding = -32), firmado = -32).motivo)
    }

    @Test
    fun `combo que bajo sin priceChanges - la primera respuesta del pay compara contra la fila final y no avisa`() = runBlocking {
        // Codex POS r3 #1: la cajera vio $39.92 (captura); el SERVIDOR armó el combo en $39.82 SIN `priceChanges`. «Hacia abajo» los dos
        // piden $39.50: la fila final dice 3982 con −32 y el SERVIDOR registra $39.50. Antes se esperaba 3992 − 32 = $39.60: aviso falso.
        val server = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(200).setBody(pago(amount = 3982, retained = 3950, rounding = -32)))
            start()
        }
        try {
            val client = OkHttpClient.Builder().addInterceptor { c ->
                c.proceed(c.request().newBuilder().url(server.url(c.request().url.encodedPath)).build())
            }.build()
            val storage = mockk<SecureStorage>(relaxed = true) { every { accessToken } returns "token-de-prueba" }
            val fila = PendingPaymentEntity(
                id = "k1", venueId = "v1", staffId = "s1", amountCents = 3982, tipCents = 0, method = "CASH", paymentType = "ORDER",
                orderId = "o1", syncStatus = "EN_VUELO", cashRoundingCents = -32, cashRoundingMode = "DOWN",
                q15CaptureJson = ConciliacionDelCobro.guardarCaptura(captura),
            )
            val resultados = mutableListOf<Pair<Boolean, String?>>()
            val dao = mockk<PendingPaymentDao>(relaxed = true) {
                coEvery { findForVenue("v1", "k1") } returns fila
                coEvery { registrarResultadoQ15("v1", "k1", any(), any(), any(), any()) } answers {
                    resultados += arg<Boolean>(2) to arg<String?>(3); 1
                }
            }

            val r = OrderRepository(storage, client, dao).recordCashPayment(
                "o1", 3982, "s1", idempotencyKey = "k1", capturedVenueId = "v1", cashRoundingCents = -32, cashRoundingMode = "DOWN",
            )

            assertTrue(r.exceptionOrNull()?.toString().orEmpty(), r.isSuccess)
            assertEquals("cobrado y cuadrado, sin aviso", listOf<Pair<Boolean, String?>>(true to null), resultados)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `el acuse de PAY_CASH compara el ajuste del intento`() {
        val c = captura.copy(orderId = null, localOrderId = "local-1")
        val acuse = """{"paymentId":"pay-1","orderId":"o1","amount":3992,"tipAmount":0,"method":"CASH","cashRoundingCents":-42,"cashRetainedCents":3950}"""
        val bien = ConciliacionDelCobro.evaluar(ConciliacionDelCobro.guardarCaptura(c), "v1", "k1", CanalDelCobro.ACK, acuse, redondeoFirmadoCents = -42)
        assertFalse("cashRoundingCents" in bien.camposDiferentes)
        val mal = ConciliacionDelCobro.evaluar(ConciliacionDelCobro.guardarCaptura(c), "v1", "k1", CanalDelCobro.ACK, acuse, redondeoFirmadoCents = 8)
        assertTrue("cashRoundingCents" in mal.camposDiferentes)
    }

    // MARK: - Consulta por llave (respuesta perdida)

    private val fila = PendingPaymentEntity(
        id = "k1", venueId = "v1", staffId = "s1", amountCents = 3992, tipCents = 0, method = "CASH", paymentType = "ORDER", orderId = "o1",
        cashRoundingCents = 8, cashRoundingMode = "UP",
    )

    private fun porLlave(amount: Int = 3992, retained: Int = 4000, rounding: String = ",\"cashRoundingCents\":8") =
        """{"success":true,"data":{"idempotencyKey":"k1","venueId":"v1","status":"COMPLETED","method":"CASH","type":"REGULAR",""" +
            """"paymentId":"pay-1","orderId":"o1","orderExternalId":null,"amountCents":$amount,"tipCents":0,"cashRetainedCents":$retained$rounding,""" +
            """"fundsFlow":"CASH_DRAWER","tenderTypeId":null,"tenderRevision":null,"remainingBalanceCents":0,"orderPaymentStatus":"PAID","splitType":"FULLPAYMENT"}}"""

    @Test
    fun `por llave se acepta lo retenido con el ajuste y el ajuste viaja a la comprobacion`() {
        val prueba = ResultadoDeEfectivoPorLlave.normalizar(fila, porLlave())
        assertNotNull(prueba)
        val p = Json.parseToJsonElement(prueba!!.respuesta).jsonObject["payment"]!!.jsonObject
        assertEquals(8, p["cashRoundingCents"]!!.jsonPrimitive.int)
        assertEquals(4000, p["cashRetainedCents"]!!.jsonPrimitive.int)
    }

    @Test
    fun `por llave el ajuste negativo se lee con signo`() {
        assertNotNull(ResultadoDeEfectivoPorLlave.normalizar(fila, porLlave(retained = 3950, rounding = ",\"cashRoundingCents\":-42")))
    }

    @Test
    fun `por llave lo retenido que no cuadra con venta mas ajuste no se acepta`() {
        assertNull(ResultadoDeEfectivoPorLlave.normalizar(fila, porLlave(retained = 3992)))
        assertNull("fuera de forma", ResultadoDeEfectivoPorLlave.normalizar(fila, porLlave(retained = 4092, rounding = ",\"cashRoundingCents\":100")))
        assertNotNull("servidor viejo sin el campo: como hoy", ResultadoDeEfectivoPorLlave.normalizar(fila, porLlave(retained = 3992, rounding = "")))
    }

    // MARK: - Lo que ve el gerente

    private fun aviso(result: String, origin: String = "PAYMENT", type: String = "ORDER", amount: Int = 3992, orderId: String? = "o1") = SalesNoticeSnapshot(
        venueId = "v1", origin = origin, id = "k1", createdAt = 1L, type = type, method = "CASH", amountCents = amount, tipCents = 0,
        tenderTypeId = null, tenderRevision = null, reference = "o1", orderId = orderId, state = "SYNCED",
        capture = ConciliacionDelCobro.guardarCaptura(captura), body = null, result = result, reason = ConciliacionDelCobro.DIFERENCIA,
        error = null, code = null, reviewedAt = null, reviewedBy = null, reviewRole = null, cashTenderedCents = 5000, changeCents = 1000,
        splitType = "FULLPAYMENT", customerId = null, failedGroup = 0, interruptedGroup = 0, q15Group = 1, rejectedGroup = 0,
        acknowledgedActor = null, acknowledgedAt = null,
    )

    @Test
    fun `el resultado real con los dos ajustes entra a Avisos de ventas y dice cobrado y registrado`() {
        val resultado = evaluar(pago(retained = 3992, rounding = 0), firmado = 8).resultadoJson!!
        val fila = aviso(resultado)
        assertTrue(fila.eligible())
        val lineas = salesNoticeResultWarnings(fila)
        assertTrue(lineas.toString(), "Redondeo: cobrado +\$0.08 · registrado \$0.00" in lineas)
        assertTrue(salesNoticeServerMoney(fila).endsWith("efectivo retenido: \$39.92"))
    }

    @Test
    fun `tras corregir el precio el aviso compara contra la fila final y sigue entrando`() {
        val resultado = evaluar(pago(amount = 3982, retained = 3950, rounding = 0), firmado = -32, importeFinal = 3982).resultadoJson!!
        assertTrue(aviso(resultado, amount = 3982).eligible())
        assertFalse("sin orden la fila sigue siendo la captura", aviso(resultado, amount = 3982, orderId = null).eligible())
    }

    @Test
    fun `la linea del redondeo con ajuste negativo y sin registrar`() {
        val o = Json.parseToJsonElement("""{"cashRoundingFirmadoCents":-42}""") as JsonObject
        assertEquals("Redondeo: cobrado −\$0.42 · registrado Sin confirmar", lineaDeRedondeo(o))
        assertNull(lineaDeRedondeo(Json.parseToJsonElement("""{"amountCents":1}""") as JsonObject))
    }

    // MARK: - El aviso del cambio, en los dos sentidos

    @Test
    fun `el aviso del cambio dice cuanto devolver de mas o cuanto dio de mas`() {
        assertEquals("Devuelve \$0.01 más de cambio.", avisoDeCambioDePrecio(emptyList(), cambioDeMasCents = 1))
        assertEquals("El cambio correcto es \$9.99: diste \$0.51 de más.", avisoDeCambioDePrecio(emptyList(), cambioDeMasCents = -51, cambioCorrectoCents = 999))
    }

    /** hz:14c40593:D4 (A10, H24): una transferencia EN VIVO sobre una cuenta que otra tablet acaba de juntar. */
    @Test
    fun `el pay en vivo que entro a otra cuenta no trae el saldo de la otra y dice donde quedo`() = runBlocking {
        fun cobrar(aparte: String) = MockWebServer().run {
            enqueue(MockResponse().setResponseCode(200).setBody(pago(retained = null, rounding = null)
                .replace(""""status":"COMPLETED"""", """"status":"COMPLETED","remainingBalanceCents":11880,"orderPaymentStatus":"PARTIAL"$aparte""")))
            start()
            try {
                val client = OkHttpClient.Builder().addInterceptor { c ->
                    c.proceed(c.request().newBuilder().url(url(c.request().url.encodedPath)).build())
                }.build()
                val storage = mockk<SecureStorage>(relaxed = true) { every { accessToken } returns "token-de-prueba" }
                runBlocking { OrderRepository(storage, client).recordCashPayment("o1", 3992, "s1", idempotencyKey = "k1", capturedVenueId = "v1") }.getOrThrow()
            } finally { shutdown() }
        }
        val aqui = cobrar("")
        assertEquals(Triple(11880, "PARTIAL", null), Triple(aqui.remainingBalanceCents, aqui.orderPaymentStatus, aqui.enOtraCuenta))
        val enOtra = cobrar(""","cuentaAparte":{"orderId":"o9","orderNumber":"1001"}""")
        assertEquals("pay-1", enOtra.paymentId)
        assertEquals(Triple(null, null, "El cobro quedó en la cuenta #1001. Ábrela desde el plano."),
            Triple(enOtra.remainingBalanceCents, enOtra.orderPaymentStatus, enOtra.enOtraCuenta))
    }
}
