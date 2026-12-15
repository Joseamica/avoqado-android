package com.avoqado.pos.orders.data.model

import com.avoqado.pos.orders.presentation.renglonesDelAnticipo
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.ExchangeLinks
import com.avoqado.pos.transactions.presentation.exchange.ExchangeEntry
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:bdaccc8f:D2: la cuenta de una cita con anticipo explica por qué cobra menos que su total, y «Ventas» no ofrece devolverlo. */
class AnticipoPagadoEnLineaTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val cuenta = OrderDetail(id = "o", total = 800.0, paymentStatus = "PARTIAL", pagadoEnLineaCents = 20000,
        preBillBalance = PreBillBalance(orderTotalCents = 80000, totalPaidCents = 20000, remainingBalanceCents = 60000, tipAmountCents = 0))

    @Test fun `la cuenta dice lo pagado en linea y lo que falta`() {
        assertEquals(listOf("Pagado en línea" to "-$200.00", "Por pagar" to "$600.00"), renglonesDelAnticipo(cuenta))
    }

    @Test fun `ya cobrada solo dice lo pagado en linea`() {
        assertEquals(listOf("Pagado en línea" to "-$200.00"), renglonesDelAnticipo(cuenta.copy(paymentStatus = "PAID",
            preBillBalance = cuenta.preBillBalance!!.copy(totalPaidCents = 80000, remainingBalanceCents = 0))))
    }

    @Test fun `sin anticipo, deshecha la llegada o con un servidor viejo queda como siempre`() {
        for (c in listOf(null, 0)) assertEquals(emptyList<Pair<String, String>>(), renglonesDelAnticipo(cuenta.copy(pagadoEnLineaCents = c)))
    }

    @Test fun `el SERVIDOR lo manda como pagadoEnLineaCents`() {
        assertEquals(20000, json.decodeFromString<OrderDetail>("""{"id":"o","pagadoEnLineaCents":20000}""").pagadoEnLineaCents)
        assertNull(json.decodeFromString<OrderDetail>("""{"id":"o"}""").pagadoEnLineaCents)
    }

    @Test fun `Ventas lo llama Pagado en linea`() {
        assertEquals("Pagado en línea", json.decodeFromString<Transaction>("""{"id":"p","method":"OTHER","esPagadoEnLinea":true}""").methodDescription)
        for (extra in listOf("", ",\"esPagadoEnLinea\":false", ",\"esPagadoEnLinea\":null")) {
            assertEquals("Otro", json.decodeFromString<Transaction>("""{"id":"p","method":"OTHER"$extra}""").methodDescription)
        }
    }

    @Test fun `el motivo del SERVIDOR apaga reembolso y cambio, tambien sin red`() {
        val venta = Transaction(id = "p", amount = 200.0, exchangeable = false, notExchangeableReason = "NOT_PAID",
            payoutOptions = emptyList(), exchange = ExchangeLinks(0, emptyList()), refundBlockedReason = "Se devuelve desde la reservación.")
        assertEquals("Se devuelve desde la reservación.", venta.motivoSinReembolso)
        for (red in listOf(true, false)) {
            assertEquals("Se devuelve desde la reservación.", ExchangeEntry.decide(venta, true, red, true, false).blockedReason)
        }
    }

    @Test fun `el reverso de deshacer la llegada y una venta normal no llevan motivo`() {
        assertNull(Transaction(id = "r", amount = -200.0, refundBlockedReason = "Se devuelve desde la reservación.").motivoSinReembolso)
        assertNull(Transaction(id = "v", amount = 200.0).motivoSinReembolso)
    }
}
