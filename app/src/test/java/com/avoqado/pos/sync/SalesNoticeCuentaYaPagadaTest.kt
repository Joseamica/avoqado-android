package com.avoqado.pos.sync

import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.sync.presentation.salesNoticeReason
import com.avoqado.pos.sync.presentation.salesNoticeServerMoney
import com.avoqado.pos.sync.presentation.salesNoticeStatus
import com.avoqado.pos.sync.presentation.salesNoticeTitle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:52819893:D6 (CPad, WARN 2): un pago de «otra forma» que el SERVIDOR rechazó por «ya está pagada» se retiene con `CUENTA_YA_PAGADA`.
 * «Ventas › Pendientes» y su detalle decían «Cobro sin confirmar · Todavía no podemos comprobar el resultado de este pago», y «Abrir
 * revisión» lo correcto. Ahora los dos lugares dicen lo mismo.
 */
class SalesNoticeCuentaYaPagadaTest {

    @Test fun `la fila retenida por ya esta pagada dice lo mismo que la revision`() = runBlocking {
        SalesNoticeSqlTest.Fixture().use { f ->
            val captura = ConciliacionDelCobro.guardarCaptura(CapturaDelCobro("venue-A", "K-usd", orderId = "order-1", amountCents = 10_000,
                tipCents = 0, tenderTypeId = "usd", tenderRevision = 1, daPorCobradaAlAbandonar = true))
            f.payment("K-usd", changes = mapOf("q15CaptureJson" to captura, "amountCents" to 10_000, "orderId" to "order-1",
                "paymentType" to "ORDER", "method" to "OTHER", "tenderTypeId" to "usd", "tenderRevision" to 1, "syncStatus" to "EN_VUELO",
                "q15Reason" to ConciliacionDelCobro.CUENTA_YA_PAGADA, "q15DetectedAt" to 2_000L))

            val fila = f.dao.page("venue-A", "", null, emptySet()).rows.single()
            assertEquals("Pago no registrado", salesNoticeTitle(fila))
            assertEquals("No se registró", salesNoticeStatus(fila))
            assertEquals(ConciliacionDelCobro.AVISO_CUENTA_YA_PAGADA, salesNoticeReason(fila))
            // Codex r4 #2: el importe tampoco queda «sin confirmar».
            assertEquals("Importe del servidor: no se registró", salesNoticeServerMoney(fila))
        }
    }
}
