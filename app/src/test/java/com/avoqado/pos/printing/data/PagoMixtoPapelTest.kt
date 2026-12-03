package com.avoqado.pos.printing.data

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.printing.data.model.MonoRaster
import com.avoqado.pos.printing.data.model.PagoDelTicket
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.qrsDelPapel
import com.avoqado.pos.printing.sinImagenes
import com.avoqado.pos.printing.receiptlayout.CanonicalLayout
import com.avoqado.pos.tpvsettings.data.ReceiptLayoutPayload
import com.avoqado.pos.tpvsettings.data.ReceiptTicketCache
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PagoMixtoPapelTest {
    private val tarjeta = PagoDelTicket(etiqueta = "Tarjeta", montoCents = 40_000, ultimos4 = "5293")
    private val efectivo = PagoDelTicket(etiqueta = "Efectivo", montoCents = 60_000, recibidoCents = 100_000, cambioCents = 40_000)

    private val cuenta = ReceiptData(
        orderNumber = "M-42", orderType = "Mesa 4",
        items = listOf(ReceiptItem("Alimentos", 1, 100_000, 100_000)),
        subtotal = 100_000, taxAmount = 0, total = 100_000, venueName = "Negocio de prueba",
        pagos = listOf(tarjeta, efectivo),
        // Datos centinela de una parte. Si el intérprete imprime el tender antiguo también, quedan en el papel.
        paymentMethod = "Método anterior", cardLastFour = "7851", cashTendered = 71_222, changeAmount = 19_233,
        poweredByAvoqadoRaster = MonoRaster(8, 1, byteArrayOf(0)),
    )

    /** Los bytes del último [papel], con su QR (imagen desde hz:b0c28cec:D5). */
    private var ultimoPapel = ByteArray(0)

    private suspend fun papel(
        receipt: ReceiptData = cuenta,
        width: PaperWidth = PaperWidth.MM80,
        modificarBloqueDePago: Map<String, JsonPrimitive> = emptyMap(),
    ): List<String> {
        val receta = Json.parseToJsonElement(CanonicalLayout.JSON).jsonArray
        val bloques = kotlinx.serialization.json.JsonArray(receta.map { raw ->
            val block = raw.jsonObject
            when (block["type"]) {
                JsonPrimitive("payment") -> kotlinx.serialization.json.JsonObject(block + modificarBloqueDePago)
                JsonPrimitive("text") -> kotlinx.serialization.json.JsonObject(
                    block + ("lines" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("VUELVE PRONTO")))),
                )
                else -> raw
            }
        })
        val settings = mockk<TpvSettingsRepository>()
        coEvery { settings.receiptTicketFor("venue-1") } returns ReceiptTicketCache(
            layout = ReceiptLayoutPayload(schemaVersion = 1, revision = 9, blocks = bloques),
        )
        val storage = mockk<SecureStorage> { every { venueId } returns "venue-1" }
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns null
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        val branding = ReceiptBranding(context, settings, mockk { every { cachedBitmap("venue-1") } returns null }, storage)
        val bytes = slot<ByteArray>()
        val impresora = mockk<SunmiInnerPrinter> {
            every { isAvailable } returns true
            every { hasPhysicalPrinter } returns true
            coEvery { ensureBound() } returns true
            coEvery { printRaw(capture(bytes), any()) } returns Unit
        }
        val service = PrinterService(context, impresora, branding)
        service.printReceipt(receipt, SavedPrinter(
            id = "caja", name = "Caja", connectionType = "internal", address = "internal", paperWidthMm = width.mm,
        ))
        ultimoPapel = bytes.captured
        return sinImagenes(bytes.captured).toString(Charsets.ISO_8859_1).lines()
    }

    private fun List<String>.filasCon(nombre: String, monto: String): List<String> =
        filter { Regex("${Regex.escape(nombre)}[ :]++${Regex.escape(monto)}", RegexOption.IGNORE_CASE).containsMatchIn(it) }

    @Test fun `P1 el papel de mil muestra tarjeta cuatrocientos y efectivo seiscientos con su cambio`() = runTest {
        val lines = papel()
        assertTrue(lines.any { "VUELVE PRONTO" in it }) // confía en la receta configurada del negocio.
        assertEquals(1, lines.filasCon("total", "$1,000.00").filterNot { "subtotal" in it.lowercase() }.size)
        assertEquals(1, lines.filasCon("subtotal", "$1,000.00").size)
        assertEquals(1, lines.filasCon("tarjeta", "$400.00").size)
        val filaDeEfectivo = lines.filasCon("efectivo", "$600.00").single()
        val comienzoDelEfectivo = lines.indexOf(filaDeEfectivo)
        // En 48 columnas caben ambas ayudas debajo del cargo, como continuación del mismo pago.
        val seccionDeEfectivo = lines.drop(comienzoDelEfectivo).take(3)
        assertTrue(seccionDeEfectivo.any { Regex("recibió[ :]++\\$1,000\\.00", RegexOption.IGNORE_CASE).containsMatchIn(it) })
        val filaConCambio = lines.single { "cambio" in it.lowercase() }
        assertTrue(filaConCambio in seccionDeEfectivo)
        assertTrue(Regex("cambio[ :]++\\$400\\.00", RegexOption.IGNORE_CASE).containsMatchIn(filaConCambio))
        assertFalse(lines.any {
            "recibido" in it.lowercase() || "Método anterior" in it || "7851" in it || "$712.22" in it || "$192.33" in it
        })
        assertFalse(lines.any { "ajustes" in it.lowercase() })
    }

    @Test fun `el redondeo de la ultima parte se imprime sin cambiar el total de la cuenta`() = runTest {
        val lines = papel(cuenta.copy(
            subtotal = 10_021, total = 10_021,
            pagos = listOf(
                tarjeta.copy(montoCents = 4_013),
                PagoDelTicket("Efectivo", 6_008, recibidoCents = 6_000, redondeoCents = -8),
            ),
        ))
        assertEquals(1, lines.filasCon("total", "$100.21").filterNot { "subtotal" in it.lowercase() }.size)
        assertEquals(1, lines.filasCon("efectivo", "$60.08").size)
        assertEquals(1, lines.filasCon("redondeo", "-$0.08").size)
        assertEquals(1, lines.filasCon("recibió", "$60.00").size)
        assertFalse(lines.any { "ajustes" in it.lowercase() })
    }

    @Test fun `P1 el centavo perdonado sale como ajuste positivo`() = runTest {
        val lines = papel(cuenta.copy(
            subtotal = 10_000, total = 10_000,
            pagos = listOf(tarjeta.copy(montoCents = 4_000), PagoDelTicket("Efectivo", 5_999)),
        ))
        assertEquals(1, lines.count { Regex("ajustes[ :]++[+]?\\$0\\.01", RegexOption.IGNORE_CASE).containsMatchIn(it) })
    }

    @Test fun `P1 una devolucion a media mesa sale como ajuste negativo`() = runTest {
        val lines = papel(cuenta.copy(pagos = listOf(tarjeta, efectivo, PagoDelTicket("Transferencia", 2_000))))
        assertEquals(1, lines.filasCon("ajustes", "-$20.00").size)
    }

    @Test fun `P1 en papel de 58 la receta oculta cambio y ultimos cuatro y conserva el desglose`() = runTest {
        val lines = papel(
            cuenta, PaperWidth.MM58,
            mapOf("showChange" to JsonPrimitive(false), "showCardLastFour" to JsonPrimitive(false)),
        )
        assertTrue(lines.any { "VUELVE PRONTO" in it })
        assertEquals(1, lines.filasCon("tarjeta", "$400.00").size)
        assertEquals(1, lines.filasCon("efectivo", "$600.00").size)
        assertFalse(lines.any { "cambio" in it.lowercase() || "5293" in it })
    }

    @Test fun `P1 en papel de 58 cabe el metodo con acento y no se pierde su monto`() = runTest {
        val lines = papel(
            cuenta.copy(pagos = listOf(PagoDelTicket("Vales de alimentación y despensa", 40_000), efectivo)),
            width = PaperWidth.MM58,
        )
        val inicio = lines.indexOfFirst { "Vales de alimentación" in it }
        assertTrue(inicio >= 0)
        val seccionDeVales = lines.drop(inicio).takeWhile { "Efectivo" !in it }
        assertTrue(seccionDeVales.any { "despensa" in it })
        assertTrue(seccionDeVales.any { "$400.00" in it })
    }

    @Test fun `P1 el QR conserva la salida fiscal e identifica el recibo del ultimo pago`() = runTest {
        val url = "https://example.test/receipts/public/ultimo-pago"
        val lines = papel(cuenta.copy(receiptUrl = url, autofacturaAvailable = true))
        assertEquals(listOf(url), qrsDelPapel(ultimoPapel))
        assertTrue(lines.any { "recibo del último pago" in it.lowercase() })
        assertTrue(lines.any { "factur" in it.lowercase() })
    }
}
