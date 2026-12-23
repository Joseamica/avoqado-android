package com.avoqado.pos.transactions

import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.transactions.data.model.PayoutOption
import com.avoqado.pos.transactions.presentation.exchange.*
import org.junit.Assert.*
import org.junit.Test

class ExchangeSettlementTest {
    @Test fun `cash from noncash is disabled only without permission and override`() {
        val options = listOf(PayoutOption("CASH", 1000, 500, true))
        for (canRefund in listOf(false, true)) for (overrideEnabled in listOf(false, true)) for (amount in listOf(500L, 501L)) {
            val option = ExchangeSettlement.payoutOptions(options, amount, canRefund, overrideEnabled).single()
            val blocked = amount == 501L && !canRefund && !overrideEnabled
            assertEquals(if (blocked) TextosCambio.EFECTIVO_SIN_PERMISO else null, option.disabledReason)
            assertEquals(amount == 501L && !canRefund && overrideEnabled, option.requiresPin)
            assertEquals(if (amount == 501L) true else null, option.cashFromNonCash)
        }
    }
    @Test fun `collect offers cash and card when the business has no payment types`() {
        assertEquals(listOf("CASH", "CARD_TERMINAL"), ExchangeSettlement.collectOptions().map { it.method })
    }
    @Test fun `D2 collect also offers the business payment types like Cobrar, without the business cash`() {
        fun tender(id: String, name: String, base: String, section: String, order: Int) =
            TenderTypeOption(id, 3, name, true, base, true, section, order)
        val options = ExchangeSettlement.collectOptions(listOf(
            tender("t-transfer", "Transferencia", "BANK_TRANSFER", "MORE", 3),
            tender("t-cash", "Efectivo", "CASH", "PRIMARY", 0),
            tender("t-debit", "Tarjeta de débito", "DEBIT_CARD", "PRIMARY", 2),
            tender("t-credit", "Tarjeta de crédito", "CREDIT_CARD", "PRIMARY", 1),
        ))
        assertEquals(listOf(TextosCambio.EFECTIVO, TextosCambio.TARJETA, "Tarjeta de crédito", "Tarjeta de débito", "Transferencia"),
            options.map { it.label })
        assertEquals(listOf("CASH", "CARD_TERMINAL", "TENDER", "TENDER", "TENDER"), options.map { it.method })
        assertEquals(listOf(null, null, "t-credit", "t-debit", "t-transfer"), options.map { it.tenderTypeId })
        assertEquals(listOf(null, null, 3, 3, 3), options.map { it.tenderRevision })
        assertEquals(listOf(false, false, true, true, false), options.map { it.askAvoqadoTerminal })
    }
    @Test fun `D2 the receipt names the business payment type`() {
        val result = com.avoqado.pos.transactions.data.ExchangeResult("e", "COMPLETED", "o", "ORD-1", "n", "ORD-2", 100, 300, 200,
            com.avoqado.pos.transactions.data.ExchangeResultSettlement("COLLECT", "TENDER", 200),
            com.avoqado.pos.transactions.data.ExchangeResultLines(emptyList(), emptyList()))
        assertEquals("Transferencia", exchangeReceipt(result, "Tienda", "Ana", java.util.Date(), "Transferencia").exchange?.methodLabel)
        assertNull(exchangeReceipt(result, "Tienda", "Ana", java.util.Date()).exchange?.methodLabel)
        val cash = result.copy(settlement = result.settlement.copy(method = "CASH"))
        assertEquals(TextosCambio.EFECTIVO, exchangeReceipt(cash, "Tienda", "Ana", java.util.Date(), "Transferencia").exchange?.methodLabel)
    }
    @Test fun `D2 la pregunta de la tarjeta escribe el monto grande sin desbordarse`() {
        assertEquals("$23,000,000.00", exchangeMoney(2_300_000_000L))
    }
    @Test fun `payout caps capacity and only cash above same money needs permission`() {
        val options = listOf(PayoutOption("CASH", 500, 200, true), PayoutOption("BANK_TRANSFER", 300, 300, false))
        assertFalse(ExchangeSettlement.payoutOptions(options, 200, false, true).first().requiresPin)
        val cash = ExchangeSettlement.payoutOptions(options, 201, false, true).first()
        assertTrue(cash.requiresPin)
        assertEquals(true, cash.cashFromNonCash)
        assertNull(ExchangeSettlement.payoutOptions(options, 200, false, true).first().cashFromNonCash)
        assertFalse(ExchangeSettlement.payoutOptions(options, 201, true, true).first().requiresPin)
        assertEquals(listOf("CASH"), ExchangeSettlement.payoutOptions(options, 400, false, true).map { it.method })
        assertTrue(ExchangeSettlement.payoutOptions(options, 501, true, true).isEmpty())
        assertTrue(ExchangeSettlement.payoutOptions(emptyList(), 1, true, true).isEmpty())
    }
    @Test fun `unknown methods and missing capacity are never offered`() {
        assertTrue(ExchangeSettlement.payoutOptions(listOf(PayoutOption("CARD_TERMINAL", 500, 500, false), PayoutOption("CASH")), 1, true, true).isEmpty())
    }
}
