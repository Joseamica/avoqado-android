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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    private fun papel(r: ReciboDeCompraDelKiosco) =
        ESCPOSPrinter(PaperWidth.MM80).generateKioskPurchaseReceipt(r).toString(Charsets.ISO_8859_1)

    @Test
    fun `con telefono y correo el papel los lleva despues de la fecha`() {
        val t = papel(recibo.copy(telefono = "55 1234 5678", correo = "a***@example.com"))
        assertTrue(t.contains("Tel: 55 1234 5678"))
        assertTrue(t.contains("Correo: a***@example.com"))
        assertTrue(t.indexOf("18:02") < t.indexOf("Tel: "))
        assertTrue(t.indexOf("Tel: ") < t.indexOf("Correo: "))
    }

    @Test
    fun `sin telefono o sin correo sale sólo la linea que existe`() {
        val soloTel = papel(recibo.copy(telefono = "55 1234 5678"))
        assertTrue(soloTel.contains("Tel: 55 1234 5678"))
        assertFalse(soloTel.contains("Correo:"))
        val soloCorreo = papel(recibo.copy(correo = "a***@example.com"))
        assertTrue(soloCorreo.contains("Correo: a***@example.com"))
        assertFalse(soloCorreo.contains("Tel:"))
        val ninguno = papel(recibo)
        assertFalse(ninguno.contains("Tel:") || ninguno.contains("Correo:"))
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

    // El trabajo corre en IO (Codex código r1 #17): con reloj virtual, los 15 s vencerían antes de que el hilo de IO termine.
    // Por eso lo que debe SALIR se prueba con el reloj de verdad, y sólo los vencimientos con el virtual.
    @Test
    fun `sale por la fila de la integrada guardada, con su id`() = runBlocking {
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
    fun `si la compra ya no esta a la vista no sale ni un byte`() = runBlocking {
        var salioAlgo = false
        coEvery { integrada.printRaw(any(), any()) } coAnswers {
            if (!secondArg<() -> Boolean>()()) throw PermisoParaImprimirVencido()
            salioAlgo = true
        }

        val salida = servicio().printKioskPurchaseReceipt(recibo) { false }

        assertTrue(salida is PrinterService.PrintOutcome.Failed)
        assertFalse(salioAlgo)
    }

    private val otraIntegrada = SavedPrinter(id = "internal-auto-receipt", name = "Impresora integrada", connectionType = "internal", address = "internal")

    private fun esElRecibo(bytes: ByteArray) = String(bytes, Charsets.ISO_8859_1).contains("Folio A1B2C3D4")

    @Test
    fun `la integrada que no contesta suelta la fila a los 15 s y no se reintenta`() = runTest {
        val intentos = AtomicInteger()
        coEvery { integrada.printRaw(any(), any()) } coAnswers {
            if (esElRecibo(firstArg())) {
                intentos.incrementAndGet()
                awaitCancellation()
            }
        }
        val service = servicio()
        val inicio = testScheduler.currentTime

        val salida = service.printKioskPurchaseReceipt(recibo) { true }

        assertTrue(salida is PrinterService.PrintOutcome.Failed)
        assertEquals(KIOSK_PRINT_TIMEOUT_MS, testScheduler.currentTime - inicio)
        assertTrue("sin reintento", intentos.get() <= 1)
        // La fila quedó libre: lo siguiente de la integrada sale.
        service.sendPrintData(byteArrayOf(0x41), otraIntegrada)
    }

    /**
     * Codex código r1 #17: la llamada al hardware de Sunmi es síncrona. Trabada, retenía el hilo de quien imprimía (el de la
     * pantalla) y el plazo de 15 s no la interrumpía. Ahora quien espera recibe la falla sin esperar al hardware.
     */
    @Test
    fun `r1 17 - la integrada trabada en el hardware no detiene a quien espera`() = runTest {
        val suelta = CountDownLatch(1)
        coEvery { integrada.printRaw(any(), any()) } coAnswers {
            if (esElRecibo(firstArg())) suelta.await(5, TimeUnit.SECONDS)
        }
        val service = servicio()
        val antes = System.nanoTime()
        try {
            val salida = service.printKioskPurchaseReceipt(recibo) { true }
            val tardo = (System.nanoTime() - antes) / 1_000_000
            assertTrue("salió $salida", salida is PrinterService.PrintOutcome.Failed)
            assertTrue("esperó al hardware $tardo ms", tardo < 2_000)
        } finally {
            suelta.countDown()
        }
        // Cuando el hardware suelta, la fila queda libre para lo siguiente.
        service.sendPrintData(byteArrayOf(0x41), otraIntegrada)
    }

    /**
     * Codex código r2 #17: Sunmi se traba preparando el cabezal, a los 15 s la D3 ya dijo «No se pudo imprimir» y luego Sunmi
     * regresa con el folio todavía a la vista. El trabajo vencido no puede mandar los bytes.
     */
    @Test
    fun `r2 17 - un trabajo que ya vencio no manda bytes aunque el folio siga a la vista`() = runBlocking {
        val entro = CountDownLatch(1)
        val suelta = CountDownLatch(1)
        var mandoBytes = false
        coEvery { integrada.printRaw(any(), any()) } coAnswers {
            if (esElRecibo(firstArg())) {
                entro.countDown()
                suelta.await(5, TimeUnit.SECONDS) // el cabezal tarda en prepararse
                if (secondArg<() -> Boolean>()()) mandoBytes = true else throw PermisoParaImprimirVencido()
            }
        }
        val service = servicio().also { it.kioskPrintTimeoutMs = 1_000 }

        val salida = service.printKioskPurchaseReceipt(recibo) { true }
        assertTrue(salida is PrinterService.PrintOutcome.Failed)
        assertEquals("el trabajo no llegó al cabezal", 0L, entro.count)
        suelta.countDown()
        // La fila de la integrada se suelta cuando el trabajo vencido termina: después de esto ya terminó.
        service.sendPrintData(byteArrayOf(0x41), otraIntegrada)
        assertFalse("mandó los bytes de un trabajo vencido", mandoBytes)
    }

    /**
     * Codex código r7 #42: ALUMNA toca «Imprimir recibo» → la integrada tarda más que el plazo → el hilo de quien espera (el de
     * la pantalla) está ocupado justo entonces y no procesa el vencimiento. La guarda leía esa marca y dejaba salir los bytes;
     * ahora compara contra el plazo con el reloj de verdad.
     */
    @Test
    fun `r7 42 - pasado el plazo no sale ni un byte aunque el hilo de quien espera siga ocupado`() = runBlocking {
        val hilo = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        var mandoBytes = false
        coEvery { integrada.printRaw(any(), any()) } coAnswers {
            if (esElRecibo(firstArg())) {
                Thread.sleep(1_500) // la integrada tarda más que el plazo
                if (secondArg<() -> Boolean>()()) mandoBytes = true else throw PermisoParaImprimirVencido()
            }
        }
        val service = servicio().also { it.kioskPrintTimeoutMs = 1_000 }
        try {
            val impresion = async(hilo) { service.printKioskPurchaseReceipt(recibo) { true } }
            delay(100)
            withContext(hilo) { Thread.sleep(2_500) } // el hilo de quien espera se ocupa justo cuando vence el plazo
            val salida = impresion.await()
            assertTrue("salió $salida", salida is PrinterService.PrintOutcome.Failed)
            assertFalse("mandó los bytes después del plazo", mandoBytes)
        } finally {
            hilo.close()
        }
    }

    @Test
    fun `sin integrada no se ofrece ni se imprime`() = runBlocking {
        every { integrada.hasPhysicalPrinter } returns false
        val service = servicio()

        assertFalse(service.tieneIntegrada())
        assertEquals(PrinterService.PrintOutcome.NoPrinter, service.printKioskPurchaseReceipt(recibo) { true })
    }
}
