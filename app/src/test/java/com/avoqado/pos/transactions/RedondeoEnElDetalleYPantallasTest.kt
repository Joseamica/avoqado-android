package com.avoqado.pos.transactions

import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.payment.domain.importeDeRedondeo
import com.avoqado.pos.transactions.data.model.Transaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Redondeo de efectivo (full-testing 27-nov, WARN 1 y 3): el detalle de la venta enseña el ajuste y lo que entró al cajón, y las
 * PANTALLAS escriben el menos con «−» (U+2212), como el cobro; el PAPEL se queda con el guion ASCII «-».
 */
class RedondeoEnElDetalleYPantallasTest {

    @Test fun `detalle - redondeo hacia abajo enseña Redondeo menos 0_42 y 39_50 en efectivo`() {
        val venta = Transaction(id = "p1", amount = 39.92, cashRoundingAmount = -0.42)
        assertEquals(listOf("Redondeo" to "−\$0.42", "Cobrado en efectivo" to "\$39.50"), venta.renglonesDeRedondeo)
    }

    @Test fun `detalle - con propina el efectivo es venta mas propina mas redondeo`() {
        val venta = Transaction(id = "p2", amount = 35.00, tipAmount = 4.92, cashRoundingAmount = 0.08)
        assertEquals(listOf("Redondeo" to "+\$0.08", "Cobrado en efectivo" to "\$40.00"), venta.renglonesDeRedondeo)
    }

    @Test fun `detalle - sin redondeo o en una devolucion queda como hoy`() {
        assertTrue(Transaction(id = "p3", amount = 39.92).renglonesDeRedondeo.isEmpty())
        assertTrue(Transaction(id = "r1", amount = -39.92, cashRoundingAmount = -0.42).renglonesDeRedondeo.isEmpty())
    }

    @Test fun `pantalla usa el menos tipografico y el papel el guion ASCII`() {
        assertEquals("−\$0.42", importeDeRedondeo(-42))
        assertEquals("-\$0.42", CorteTicketBuilder.importeDelRedondeo(-42))
    }

    @Test fun `las pantallas de caja y corte no usan el formato del papel`() {
        listOf(
            "app/src/main/java/com/avoqado/pos/cashdrawer/presentation/CashDrawerScreen.kt",
            "app/src/main/java/com/avoqado/pos/cashdrawer/presentation/DailyReportView.kt",
            "app/src/main/java/com/avoqado/pos/cashdrawer/presentation/EndOfDayScreen.kt",
        ).forEach { ruta ->
            val fuente = leerFuente(ruta)
            assertFalse("$ruta usa el formato del papel", fuente.contains("importeDelRedondeo("))
            assertTrue("$ruta no enseña el redondeo con el formato de pantalla", fuente.contains("importeDeRedondeo("))
        }
    }

    private fun leerFuente(rutaRelativa: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            File(dir, rutaRelativa).takeIf { it.isFile }?.let { return it.readText() }
            File(dir, rutaRelativa.removePrefix("app/")).takeIf { it.isFile }?.let { return it.readText() }
            dir = dir.parentFile
        }
        throw AssertionError("No se encontró $rutaRelativa desde ${System.getProperty("user.dir")}")
    }
}
