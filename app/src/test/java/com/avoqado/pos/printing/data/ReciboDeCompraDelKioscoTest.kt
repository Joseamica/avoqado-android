package com.avoqado.pos.printing.data

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.PrinterStatus
import com.avoqado.pos.printing.data.model.SavedPrinter
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El recibo de una compra del kiosco (diseño r3/r4 · D4): lo que dice el papel, que sale SIEMPRE por la fila de la integrada,
 * que no sale nada si la pantalla ya cambió y que una integrada que no contesta suelta la fila a los 15 s.
 */
class ReciboDeCompraDelKioscoTest {

    private val recibo = ReciboDeCompraDelKiosco(
        negocio = "Estudio",
        paquete = "Premium 20",
        renglones = listOf("20 x Clase de yoga", "Spinning · Ilimitado"),
        total = "$5,900.00 MXN",
        folio = "A1B2C3D4",
        fecha = "30 de nov, 2026, 18:02",
        vigencia = "Vigencia: hasta el 30 de dic, 2026",
    )

    @Test
    fun `el papel lleva negocio, Compra de paquete, Ilimitado, total con moneda, folio, fecha y vigencia`() {
        // 80 mm para leer cada renglón entero (en 58 mm la vigencia da vuelta); el «·» va con la tabla de acentos de la impresora.
        val t = ESCPOSPrinter(PaperWidth.MM80).generateKioskPurchaseReceipt(recibo).toString(Charsets.ISO_8859_1)
        listOf(
            "Estudio", "Compra de paquete", "Premium 20", "20 x Clase de yoga", "Spinning", "Ilimitado", "Total: $5,900.00 MXN",
            "Folio A1B2C3D4", "30 de nov, 2026, 18:02", "Vigencia: hasta el 30 de dic, 2026",
        ).forEach { assertTrue(it, t.contains(it)) }
    }

    private val integrada = mockk<SunmiInnerPrinter>(relaxed = true).also {
        every { it.isAvailable } returns true
        every { it.hasPhysicalPrinter } returns true
        every { it.paperWidthMm } returns 58
        coEvery { it.ensureBound() } returns true
    }

    private fun servicio(): PrinterService {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns null
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        return PrinterService(context, integrada, mockk(relaxed = true))
    }

    @Test
    fun `sale por la fila de la integrada guardada, con su id`() = runTest {
        var bytes: ByteArray? = null
        coEvery { integrada.printRaw(any(), any()) } coAnswers { if (secondArg<() -> Boolean>()()) bytes = firstArg() }
        val service = servicio()
        service.savePrinter(SavedPrinter(id = "mi-integrada", name = "Impresora integrada", connectionType = "internal", address = "internal"))

        val salida = service.printKioskPurchaseReceipt(recibo) { true }

        assertEquals(PrinterService.PrintOutcome.Printed(1), salida)
        assertTrue(bytes!!.toString(Charsets.ISO_8859_1).contains("Folio A1B2C3D4"))
        assertTrue(service.printerStatuses.value["mi-integrada"] is PrinterStatus.Connected)
    }

    @Test
    fun `si la compra ya no esta a la vista no sale ni un byte`() = runTest {
        var salioAlgo = false
        coEvery { integrada.printRaw(any(), any()) } coAnswers {
            if (!secondArg<() -> Boolean>()()) throw PermisoParaImprimirVencido()
            salioAlgo = true
        }

        val salida = servicio().printKioskPurchaseReceipt(recibo) { false }

        assertTrue(salida is PrinterService.PrintOutcome.Failed)
        assertFalse(salioAlgo)
    }

    @Test
    fun `la integrada que no contesta suelta la fila a los 15 s y no se reintenta`() = runTest {
        var llamadas = 0
        coEvery { integrada.printRaw(any(), any()) } coAnswers { llamadas++; awaitCancellation() } coAndThen { llamadas++ }
        val service = servicio()
        val inicio = testScheduler.currentTime

        val salida = service.printKioskPurchaseReceipt(recibo) { true }

        assertTrue(salida is PrinterService.PrintOutcome.Failed)
        assertEquals(KIOSK_PRINT_TIMEOUT_MS, testScheduler.currentTime - inicio)
        assertEquals("sin reintento", 1, llamadas)
        // La fila quedó libre: lo siguiente de la integrada sale.
        service.sendPrintData(byteArrayOf(0x41), SavedPrinter(id = "internal-auto-receipt", name = "Impresora integrada", connectionType = "internal", address = "internal"))
        assertEquals(2, llamadas)
    }

    @Test
    fun `sin integrada no se ofrece ni se imprime`() = runTest {
        every { integrada.hasPhysicalPrinter } returns false
        val service = servicio()

        assertFalse(service.tieneIntegrada())
        assertEquals(PrinterService.PrintOutcome.NoPrinter, service.printKioskPurchaseReceipt(recibo) { true })
    }
}
