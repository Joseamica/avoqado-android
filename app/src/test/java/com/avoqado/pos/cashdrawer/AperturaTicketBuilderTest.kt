package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.AperturaTicketBuilder
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.printing.data.model.SavedPrinter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Lo que sale IMPRESO en el papel del monto inicial (hz:308c6202:D1): los bytes ESC/POS decodificados, como en `RetiroTicketBuilderTest`. */
class AperturaTicketBuilderTest {
    private val zonaAnterior = VenueTimeZone.current

    @Before fun zona() = VenueTimeZone.set("America/Mexico_City")
    @After fun regresaLaZona() = VenueTimeZone.set(zonaAnterior)

    private val caja = CashDrawerSessionEntity(
        id = "s1", venueId = "v1", deviceName = "samsung SM-X133", openedByStaffId = "staff-1", openedByName = "Ana Ruiz",
        openedAt = 1_798_646_400_000L, // 30-dic-2026 16:00 UTC = 10:00 en la Ciudad de México
        startingAmountCents = 200_000,
    )

    /** 2 de $500 + 4 de $200 + 5 de $20 en billete + 3 de $20 en moneda + $40 de otro importe = $2,000 */
    private val conteo = ConteoDeEfectivo()
        .con(PiezaDeEfectivo.BILLETE_500, 2).con(PiezaDeEfectivo.BILLETE_200, 4)
        .con(PiezaDeEfectivo.BILLETE_20, 5).con(PiezaDeEfectivo.MONEDA_20, 3).conOtro("40")

    private fun papel(
        sesion: CashDrawerSessionEntity = caja,
        negocio: String = "Farmacia del Centro",
        nombreDeLaCaja: String? = null,
        aparato: String? = null,
        conteo: ConteoDeEfectivo? = null,
        reimpresion: Boolean = false,
        ancho: Int = 80,
        margen: Int = 0,
    ) = String(AperturaTicketBuilder.build(sesion, negocio, nombreDeLaCaja, aparato, conteo, reimpresion, rollo(ancho).copy(leftMarginChars = margen)), Charsets.ISO_8859_1)

    private fun rollo(mm: Int) = SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", paperWidthMm = mm)

    private fun enOrden(texto: String, vararg partes: String) {
        var desde = 0
        for (s in partes) {
            val i = texto.indexOf(s, desde)
            assertTrue("falta o está fuera de orden: $s\n$texto", i >= 0)
            desde = i + s.length
        }
    }

    @Test
    fun `trae todo en orden, con la hora del negocio y una sola firma`() {
        val t = papel(nombreDeLaCaja = "Barra", aparato = "Windows 10 (2)")
        enOrden(
            t, "Farmacia del Centro", "MONTO INICIAL DE CAJA", "30/12/2026", "10:00", "Caja: Barra", "Aparato: Windows 10 (2)",
            "Abrió:", "Ana Ruiz", "Monto inicial:", "\$2,000.00", "Firma de quien recibe",
        )
        assertEquals("una firma", 1, Regex("Firma").findAll(t).count())
        assertFalse(t.contains("REIMPRESIÓN"))
    }

    @Test
    fun `sin caja, sin aparato y sin conteo no se inventa nada`() {
        val t = papel()
        for (s in listOf("Caja:", "Aparato:", "Billetes", "Monedas", "Otro importe")) assertFalse(s, t.contains(s))
    }

    @Test
    fun `la reimpresion lo dice bajo el titulo`() =
        enOrden(papel(reimpresion = true), "MONTO INICIAL DE CAJA", "REIMPRESIÓN", "30/12/2026")

    @Test
    fun `con lo que conto salen sus billetes, sus monedas y el otro importe, cada uno con lo que suma`() {
        val t = papel(conteo = conteo)
        enOrden(
            t, "Monto inicial:", "\$2,000.00",
            "Billetes", "2 x \$500", "\$1,000.00", "4 x \$200", "\$800.00", "5 x \$20", "\$100.00",
            "Monedas", "3 x \$20", "\$60.00",
            "Otro importe", "\$40.00", "Firma de quien recibe",
        )
        assertFalse("sólo las piezas que hay", t.contains("x \$1,000") || t.contains("x \$50\u0020"))
    }

    @Test
    fun `solo monedas no lleva el renglon de billetes, y los centavos se leen`() {
        val t = papel(caja.copy(startingAmountCents = 250), conteo = ConteoDeEfectivo().con(PiezaDeEfectivo.CENTAVOS_50, 5))
        assertFalse(t.contains("Billetes"))
        enOrden(t, "Monedas", "5 x 50¢", "\$2.50")
    }

    @Test
    fun `si el total ya no es lo que conto, sale sin desglose`() {
        val t = papel(caja.copy(startingAmountCents = 200_001), conteo = conteo)
        enOrden(t, "Monto inicial:", "\$2,000.01", "Firma de quien recibe")
        assertFalse(t.contains("Billetes"))
        assertFalse(t.contains("Monedas"))
    }

    @Test
    fun `acentos y enie`() {
        val t = papel(caja.copy(openedByName = "Íñigo Peña"), negocio = "Café Ñandú")
        assertTrue(t.contains("Café Ñandú"))
        assertTrue(t.contains("Íñigo Peña"))
    }

    @Test
    fun `en 58 y 80 mm nada se corta ni se pasa del ancho, tampoco con margen`() {
        for ((ancho, margen, columnas) in listOf(Triple(58, 0, 32), Triple(58, 5, 32), Triple(80, 0, 48), Triple(80, 5, 43))) {
            val t = papel(
                caja.copy(openedByName = "Q".repeat(60)), negocio = "Z".repeat(70), nombreDeLaCaja = "Y".repeat(60), aparato = "K".repeat(60),
                conteo = conteo, ancho = ancho, margen = margen,
            )
            assertTrue("$ancho+$margen el monto en su renglón", Regex("Monto inicial: {${columnas - 23}}\\$2,000\\.00").containsMatchIn(t))
            // Sin W: es el segundo byte de `GS W`, la orden del ancho, y se contaría como letra.
            for ((letra, cuantas) in listOf('Q' to 60, 'Z' to 70, 'Y' to 60, 'K' to 60)) {
                assertEquals("$ancho $letra completa", cuantas, t.count { it == letra })
                assertTrue("$ancho $letra cabe", Regex("$letra+").findAll(t).maxOf { it.value.length } <= columnas)
            }
        }
    }
}
