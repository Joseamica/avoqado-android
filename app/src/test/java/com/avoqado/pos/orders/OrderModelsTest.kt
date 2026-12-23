package com.avoqado.pos.orders

import com.avoqado.pos.orders.data.model.OrderDetail
import com.avoqado.pos.orders.data.model.OrderPage
import com.avoqado.pos.orders.data.model.OrderPaymentInfo
import com.avoqado.pos.orders.data.model.OrderStatus
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.data.model.PaymentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrderModelsTest {

    // MARK: - D3 (hz:abdd85a0:D3): ningún estado del servidor se pinta como otro

    @Test
    fun `un pedido en linea listo o en preparacion ya no dice Pendiente`() {
        assertEquals("Listo", OrderSummary(id = "1", status = "READY").orderStatus.label)
        assertEquals("En preparación", OrderSummary(id = "1", status = "PREPARING").orderStatus.label)
        assertEquals("Eliminado", OrderSummary(id = "1", status = "DELETED").orderStatus.label)
    }

    @Test
    fun `listo y en preparacion siguen siendo cuentas abiertas, como PENDING`() {
        assertTrue(OrderSummary(id = "1", status = "READY").orderStatus.abierta)
        assertTrue(OrderSummary(id = "1", status = "PREPARING").orderStatus.abierta)
        assertTrue(OrderSummary(id = "1", status = "PENDING").orderStatus.abierta)
        assertFalse(OrderSummary(id = "1", status = "COMPLETED").orderStatus.abierta)
        assertFalse(OrderSummary(id = "1", status = "DELETED").orderStatus.abierta)
    }

    @Test
    fun `una venta reembolsada ya no dice Sin pagar`() {
        val order = OrderSummary(id = "1", status = "COMPLETED", paymentStatus = "REFUNDED")
        assertEquals(PaymentStatus.REFUNDED, order.orderPaymentStatus)
        assertEquals("Reembolsado", order.orderPaymentStatus.label)
    }

    // MARK: - OrderSummary

    @Test
    fun `orderStatus parses COMPLETED correctly`() {
        val order = OrderSummary(id = "1", status = "COMPLETED")
        assertEquals(OrderStatus.COMPLETED, order.orderStatus)
    }

    @Test
    fun `orderStatus defaults to PENDING for unknown status`() {
        val order = OrderSummary(id = "1", status = "UNKNOWN_STATUS")
        assertEquals(OrderStatus.PENDING, order.orderStatus)
    }

    @Test
    fun `orderPaymentStatus parses PAID correctly`() {
        val order = OrderSummary(id = "1", paymentStatus = "PAID")
        assertEquals(PaymentStatus.PAID, order.orderPaymentStatus)
    }

    @Test
    fun `formattedTotal formats with dollar sign and commas`() {
        val order = OrderSummary(id = "1", total = 1234.56)
        assertEquals("$1,234.56", order.formattedTotal)
    }

    // MARK: - OrderPaymentInfo

    @Test
    fun `payment methodLabel maps CASH to Efectivo`() {
        val payment = OrderPaymentInfo(id = "1", method = "CASH")
        assertEquals("Efectivo", payment.methodLabel)
    }

    @Test
    fun `payment methodLabel maps CARD to Tarjeta`() {
        val payment = OrderPaymentInfo(id = "1", method = "CARD")
        assertEquals("Tarjeta", payment.methodLabel)
    }

    // MARK: - OrderPage

    @Test
    fun `hasMore is true when page less than pageCount`() {
        val page = OrderPage(page = 1, pageCount = 3)
        assertTrue(page.hasMore)
    }

    @Test
    fun `hasMore is false when page equals pageCount`() {
        val page = OrderPage(page = 3, pageCount = 3)
        assertFalse(page.hasMore)
    }

    // MARK: - OrderDetail

    @Test
    fun `order detail has same computed properties as summary`() {
        val detail = OrderDetail(id = "1", status = "COMPLETED", paymentStatus = "PAID", total = 99.50)
        assertEquals(OrderStatus.COMPLETED, detail.orderStatus)
        assertEquals(PaymentStatus.PAID, detail.orderPaymentStatus)
        assertEquals("$99.50", detail.formattedTotal)
    }
}
