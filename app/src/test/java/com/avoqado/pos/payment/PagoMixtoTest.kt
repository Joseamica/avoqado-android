package com.avoqado.pos.payment

import com.avoqado.pos.payment.data.comoEstadoDeLaCuenta
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.payment.domain.RepartoDeParte
import com.avoqado.pos.payment.domain.repartirParte
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.PreBillBalance
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PagoMixtoTest {
    @Test fun `P1 efectivo menor que lo que falta lleva la propina completa`() {
        assertEquals(RepartoDeParte.Ok(30_000, 10_000, 0), repartirParte(40_000, 100_000, 10_000, true, true))
    }

    @Test fun `P1 un monto que no cubre la propina y parte de la cuenta avisa`() {
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), repartirParte(5_000, 100_000, 10_000, true, false))
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), repartirParte(10_000, 100_000, 10_000, true, false))
    }

    @Test fun `P1 vales con propina puesta avisan antes de registrar`() {
        assertEquals(RepartoDeParte.PropinaDebeIrEnEstePago(10_000), repartirParte(35_000, 25_000, 10_000, false, false))
    }

    @Test fun `P1 efectivo que cubre todo da cambio despues de incluir la propina`() {
        assertEquals(RepartoDeParte.Ok(100_000, 10_000, 10_000), repartirParte(120_000, 100_000, 10_000, true, true))
        assertEquals(RepartoDeParte.Ok(100_000, 0, 20_000), repartirParte(120_000, 100_000, 0, true, true))
    }

    @Test fun `P1 una forma que no da cambio no supera el saldo`() {
        assertEquals(RepartoDeParte.MasQueLoQueFalta, repartirParte(120_000, 100_000, 10_000, true, false))
        assertEquals(RepartoDeParte.MasQueLoQueFalta, repartirParte(100_001, 100_000, 0, false, false))
    }

    @Test fun `P1 tarjeta exacta con propina y vales exactos sin propina caben`() {
        assertEquals(RepartoDeParte.Ok(25_000, 10_000, 0), repartirParte(35_000, 25_000, 10_000, true, false))
        assertEquals(RepartoDeParte.Ok(25_000, 0, 0), repartirParte(25_000, 25_000, 0, false, false))
    }

    @Test fun `P2 no se reparte un monto cero o negativo`() {
        assertEquals(RepartoDeParte.MontoInvalido, repartirParte(0, 100_000, 0, true, true))
        assertEquals(RepartoDeParte.MontoInvalido, repartirParte(-1, 100_000, 0, true, true))
    }

    @Test fun `P1 la cuenta usa los totales y metodos reales del GET`() {
        val detalle = leerDetalle(
            """{"order":{"id":"orden-1","status":"PENDING","paymentStatus":"PARTIAL","total":1000,
                "preBillBalance":{"orderTotalCents":110000,"totalPaidCents":75000,"remainingBalanceCents":35000,"tipAmountCents":10000},
                "payments":[
                    {"id":"efectivo","method":"CASH","status":"COMPLETED","amount":300,"tipAmount":100},
                    {"id":"tarjeta","method":"DEBIT_CARD","status":"COMPLETED","amount":350,"tipAmount":0},
                    {"id":"declinado","method":"CREDIT_CARD","status":"FAILED","amount":5,"tipAmount":0},
                    {"id":"reembolso","method":"CASH","status":"COMPLETED","amount":-20,"tipAmount":0},
                    {"id":"cortesia","method":"CASH","status":"COMPLETED","amount":0,"tipAmount":0}
                ]}}""",
        )
        val cuenta = requireNotNull(detalle.comoEstadoDeLaCuenta())
        assertEquals(110_000, cuenta.totalCents)
        assertEquals(75_000, cuenta.pagadoCents)
        assertEquals(35_000, cuenta.faltaCents)
        assertEquals(10_000, cuenta.propinaPagadaCents)
        assertEquals(100_000, cuenta.baseDeLaCuentaCents)
        assertFalse(cuenta.pagada)
        assertEquals(listOf(
            PagoDeLaCuenta("efectivo", "Efectivo", 40_000, 10_000, esEfectivo = true),
            PagoDeLaCuenta("tarjeta", "Tarjeta", 35_000, 0),
        ), cuenta.pagos)
    }

    @Test fun `P1 los productos del GET siguen siendo los de toda la mesa tras un abono`() {
        val detalle = leerDetalle(
            """{"order":{"id":"orden-1","status":"PENDING","paymentStatus":"PARTIAL","total":110,
                "preBillBalance":{"orderTotalCents":11000,"totalPaidCents":4000,"remainingBalanceCents":7000,"tipAmountCents":1000},
                "items":[
                    {"id":"aguas","productName":"Agua","quantity":2,"unitPrice":35,"total":70,
                        "modifiers":[{"name":"Con limón"}],"notes":"Sin hielo"},
                    {"id":"cafe","productName":"Café","quantity":1,"unitPrice":30,"total":30},
                    {"id":"pan","productName":"Pan","quantity":1,"unitPrice":0,"total":0,"isCortesia":true}
                ],
                "payments":[{"id":"abono","method":"CASH","status":"COMPLETED","amount":30,"tipAmount":10}]}}""",
        )
        val antes = requireNotNull(detalle.copy(
            paymentStatus = "PENDING",
            preBillBalance = PreBillBalance(10_000, 0, 10_000),
            payments = emptyList(),
        ).comoEstadoDeLaCuenta())
        val despues = requireNotNull(detalle.comoEstadoDeLaCuenta())

        assertEquals(listOf(
            PaymentItem("Agua", 2, 3_500, 7_000, modifiers = listOf("Con limón"), note = "Sin hielo"),
            PaymentItem("Café", 1, 3_000, 3_000),
            PaymentItem("Pan", 1, 0, 0, isCortesia = true),
        ), antes.renglones)
        assertEquals(antes.renglones, despues.renglones)
        assertEquals(10_000, despues.baseDeLaCuentaCents)
        assertEquals(4_000, despues.pagos.single().montoCents)
        assertEquals(7_000, despues.faltaCents)
    }

    @Test fun `P1 solo el estado PAID cierra una lectura con un centavo pendiente`() {
        val detalle = leerDetalle(
            """{"order":{"id":"orden-1","status":"COMPLETED","paymentStatus":"PAID",
                "preBillBalance":{"orderTotalCents":10000,"totalPaidCents":9999,"remainingBalanceCents":1}}}""",
        )
        assertTrue(requireNotNull(detalle.comoEstadoDeLaCuenta()).pagada)
        assertFalse(requireNotNull(detalle.copy(paymentStatus = "PARTIAL").comoEstadoDeLaCuenta()).pagada)
    }

    @Test fun `P1 sin saldo confirmado no se adivina aunque venga el total de la orden`() {
        assertNull(OrderDetail(id = "orden-1", paymentStatus = "PENDING", total = 100.0).comoEstadoDeLaCuenta())
    }

    private fun leerDetalle(json: String): OrderDetail = requireNotNull(
        Json { ignoreUnknownKeys = true }.decodeFromString(OrderDetailResponse.serializer(), json).order,
    )
}
