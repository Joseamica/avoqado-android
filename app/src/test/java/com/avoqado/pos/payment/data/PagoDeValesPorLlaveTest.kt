package com.avoqado.pos.payment.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:f32fb920:D1 (opción A): la lectura `by-key` sólo cuenta como el pago de ESTA venta si es ése y sus importes cuadran. */
class PagoDeValesPorLlaveTest {
    private fun cuerpo(
        llave: String = "llave-1",
        orden: String = "orden-1",
        tipo: String = "REGULAR",
        tender: String = "null",
        importe: Int = 8000,
        propina: Int = 0,
        retenido: Int = 8000,
        extra: String = "",
    ) = """{"success":true,"data":{"idempotencyKey":"$llave","venueId":"suc-1","paymentId":"pago-1","orderId":"$orden",
        "orderExternalId":null,"type":"$tipo","status":"COMPLETED","method":"CASH","fundsFlow":"CASH_DRAWER","tenderTypeId":$tender,
        "tenderRevision":null,"amountCents":$importe,"tipCents":$propina,"cashRetainedCents":$retenido,"cashRoundingCents":0,
        "splitType":"FULLPAYMENT","remainingBalanceCents":0,"orderPaymentStatus":"PAID"$extra}}"""

    private fun leer(body: String) = ResultadoDeEfectivoPorLlave.pagoDeVales(body, "suc-1", "llave-1", "orden-1")

    @Test
    fun `el pago de esta venta se lee con lo que registro el SERVIDOR`() {
        val pago = leer(cuerpo())!!
        assertEquals("pago-1", pago.paymentId)
        assertEquals(8000, pago.recordedAmountCents)
        assertEquals(8000, pago.cashRetainedCents)
        assertEquals(0, pago.remainingBalanceCents)
        assertEquals("PAID", pago.orderPaymentStatus)
    }

    @Test
    fun `otra llave, otra orden, otro tipo o un tipo de pago del negocio no cuentan`() {
        assertNull(leer(cuerpo(llave = "otra")))
        assertNull(leer(cuerpo(orden = "otra")))
        assertNull(leer(cuerpo(tipo = "FAST")))
        assertNull(leer(cuerpo(tender = "\"t-1\"")))
        assertNull(leer(cuerpo(extra = ""","deliveryCashAllocation":{"saleCents":8000,"tipCents":0,"thirdPartyCents":100}""")))
    }

    @Test
    fun `importes que no cuadran o una respuesta sin pago no cuentan`() {
        assertNull(leer(cuerpo(retenido = 7900)))
        assertNull(leer("""{"success":true,"data":null}"""))
        assertNull(leer("<html>OK</html>"))
    }
}
