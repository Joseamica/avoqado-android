package com.avoqado.pos.orders.data.model

import com.avoqado.pos.orders.presentation.importePagadoEnLinea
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
    private val cuenta = OrderDetail(id = "o", total = 800.0, pagadoEnLineaCents = 20000)

    @Test fun `la cuenta dice lo pagado en linea, abierta o ya cobrada`() {
        assertEquals("-$200.00", importePagadoEnLinea(cuenta))
        assertEquals("-$200.00", importePagadoEnLinea(cuenta.copy(paymentStatus = "PAID")))
    }

    @Test fun `sin anticipo, deshecha la llegada o con un servidor viejo queda como siempre`() {
        for (c in listOf(null, 0)) assertNull(importePagadoEnLinea(cuenta.copy(pagadoEnLineaCents = c)))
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

    // hz:801a9cf9:D5: la tarjeta de un pedido en línea se reembolsa desde el panel, pero un pedido que aceptó el equipo sí se cambia.
    @Test fun `la tarjeta de un pedido en linea apaga el reembolso y no el cambio`() {
        val venta = json.decodeFromString<Transaction>("""{"id":"p","amount":200.0,"remainingRefundable":200.0,"refundReturnedBy":"ONLINE_ORDERS"}""")
            .copy(exchangeable = true, payoutOptions = emptyList(), exchange = ExchangeLinks(0, emptyList()))
        assertEquals("Se pagó con tarjeta en línea: se reembolsa desde el panel, en Historial de ventas.", venta.motivoDelReembolsoApagado)
        assertNull(ExchangeEntry.decide(venta, true, true, true, false).blockedReason)
        for (quien in listOf(null, "DELIVERY_APP", "CASH_DRAWER", "OTRO_NUEVO")) assertNull(venta.copy(refundReturnedBy = quien).motivoDelReembolsoApagado)
        assertNull(venta.copy(amount = -200.0).motivoDelReembolsoApagado)
        assertNull("ya reembolsada desde el panel: no la manda otra vez", venta.copy(remainingRefundable = 0.0).motivoDelReembolsoApagado)
        assertEquals("Se devuelve desde la reservación.", venta.copy(refundBlockedReason = "Se devuelve desde la reservación.").motivoDelReembolsoApagado)
    }

    @Test fun `el reverso de deshacer la llegada y una venta normal no llevan motivo`() {
        assertNull(Transaction(id = "r", amount = -200.0, refundBlockedReason = "Se devuelve desde la reservación.").motivoSinReembolso)
        assertNull(Transaction(id = "v", amount = 200.0).motivoSinReembolso)
    }
}
