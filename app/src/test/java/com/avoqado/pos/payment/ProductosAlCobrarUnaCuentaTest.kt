package com.avoqado.pos.payment

import com.avoqado.pos.payment.presentation.renglonesDeLaCuentaParaVer
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailPayment
import com.avoqado.pos.tables.data.PreBillBalance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:2d85d6fc:D12: cobrar desde «Cuentas» una cita de dos servicios decía «Ver productos (1)» y no enseñaba su descuento. */
class ProductosAlCobrarUnaCuentaTest {
    private val masaje = OrderDetailItem(id = "a", productName = "Masaje", quantity = 1, unitPrice = 800.0, total = 800.0)
    private val facial = OrderDetailItem(id = "b", productName = "Facial", quantity = 1, unitPrice = 600.0, total = 600.0)
    private val cita = OrderDetail(id = "o1", subtotal = 1400.0, discountAmount = 260.0, total = 1140.0, items = listOf(masaje, facial),
        preBillBalance = PreBillBalance(orderTotalCents = 114_000, totalPaidCents = 0, remainingBalanceCents = 114_000))

    @Test
    fun `la cita con dos servicios y descuento ensena los dos a su precio`() {
        val vistos = renglonesDeLaCuentaParaVer(cita, 114_000)
        assertEquals(listOf("Masaje", "Facial"), vistos.map { it.name })
        assertEquals(140_000, vistos.sumOf { it.lineTotal })
    }

    @Test
    fun `sin descuento tambien ensena sus productos`() {
        assertEquals(2, renglonesDeLaCuentaParaVer(cita.copy(discountAmount = 0.0, total = 1400.0), 140_000).size)
    }

    /** La lista nunca dice algo distinto de lo que se cobra: con un abono o un cargo por servicio queda «Saldo pendiente». */
    @Test
    fun `si no cuadra con lo que se cobra queda un solo renglon`() {
        val conAbono = cita.copy(payments = listOf(OrderDetailPayment(id = "p", amount = 500.0, status = "COMPLETED")))
        assertTrue(renglonesDeLaCuentaParaVer(conAbono, 64_000).isEmpty())
        assertTrue(renglonesDeLaCuentaParaVer(cita.copy(serviceChargeAmount = 100.0, total = 1240.0), 124_000).isEmpty())
        assertTrue(renglonesDeLaCuentaParaVer(cita.copy(items = emptyList()), 114_000).isEmpty())
    }
}
