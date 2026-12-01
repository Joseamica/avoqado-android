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

    // hz:52819893:D9: la app murió tras el rechazo y fue la cola la que recibió del SERVIDOR el rechazo recordado: la fila queda FAILED y
    // retenida con su motivo, y «Ventas › Pendientes» dice lo mismo que la revisión.
    @Test fun `la fila que la cola dejo retenida por el rechazo recordado tampoco queda sin confirmar`() = runBlocking {
        SalesNoticeSqlTest.Fixture().use { f ->
            for ((llave, motivo, aviso) in listOf(
                Triple("K-pagada", ConciliacionDelCobro.CUENTA_YA_PAGADA, ConciliacionDelCobro.AVISO_CUENTA_YA_PAGADA),
                Triple("K-cambio", ConciliacionDelCobro.CUENTA_CAMBIO, ConciliacionDelCobro.AVISO_CUENTA_CAMBIO),
            )) {
                val captura = ConciliacionDelCobro.guardarCaptura(CapturaDelCobro("venue-A", llave, orderId = "order-1", amountCents = 10_000,
                    tipCents = 0, method = "CASH", daPorCobradaAlAbandonar = true))
                f.payment(llave, changes = mapOf("q15CaptureJson" to captura, "amountCents" to 10_000, "orderId" to "order-1",
                    "paymentType" to "ORDER", "method" to "CASH", "syncStatus" to "FAILED", "lastError" to "Error 409: {}",
                    "q15Reason" to motivo, "q15DetectedAt" to 2_000L))

                val fila = f.dao.page("venue-A", "", null, emptySet()).rows.single { it.id == llave }
                assertEquals("No se registró", salesNoticeStatus(fila))
                assertEquals(aviso, salesNoticeReason(fila))
                assertEquals("Importe del servidor: no se registró", salesNoticeServerMoney(fila))
            }
            // Una fila fallida sin motivo (red, o una vieja con el texto del 400) sigue «sin confirmar».
            f.payment("K-red", changes = mapOf("amountCents" to 10_000, "orderId" to "order-1", "paymentType" to "ORDER", "method" to "CASH",
                "syncStatus" to "FAILED", "lastError" to """Error 400: {"message":"Order is already paid"}"""))
            val otra = f.dao.page("venue-A", "", null, emptySet()).rows.single { it.id == "K-red" }
            assertEquals("Sin confirmar", salesNoticeStatus(otra))
        }
    }
}
