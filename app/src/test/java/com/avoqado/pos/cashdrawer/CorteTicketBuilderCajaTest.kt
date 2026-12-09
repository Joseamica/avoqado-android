package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.printing.data.model.PaperWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Varias cajas (hz:de3ca3e4:D1, Task 17): lo que el corte dice de la caja.
 * - «Incluye $X cobrados antes de abrir la caja (hh:mm)», justo arriba de la diferencia: suma los movimientos que el SERVIDOR sumó a
 *   la apertura (nota con el prefijo `Antes de abrir la caja · `), para que nadie lea el sobrante como un error de la cajera.
 * - «Caja: Barra» sólo cuando la caja NO es la principal (en la parte 1 no sale).
 */
class CorteTicketBuilderCajaTest {

    private val cerrada = CashDrawerSessionEntity(
        id = "s1",
        venueId = "v1",
        deviceName = "Caja 1",
        openedByStaffId = "st1",
        openedByName = "Ana Ruiz",
        openedAt = 1_785_000_000_000L,
        startingAmountCents = 50_000,
        closedAt = 1_785_010_000_000L,
        actualAmountCents = 90_000,
    )

    private fun evento(id: String, type: CashDrawerEventType, cents: Int, note: String? = null) = CashDrawerEventEntity(
        id = id,
        sessionId = "s1",
        venueId = "v1",
        type = type.name,
        amountCents = cents,
        note = note,
        staffId = "st1",
        staffName = "Ana Ruiz",
        createdAt = 1_785_005_000_000L,
    )

    private fun papel(
        events: List<CashDrawerEventEntity>,
        session: CashDrawerSessionEntity = cerrada,
        isPartial: Boolean = false,
        nombreDeLaCaja: String? = null,
    ): String = String(
        CorteTicketBuilder.build(
            session = session,
            events = events,
            tenders = null,
            venueName = "Un negocio",
            paperWidth = PaperWidth.MM80,
            isPartial = isPartial,
            nombreDeLaCaja = nombreDeLaCaja,
        ),
        Charsets.ISO_8859_1,
    )

    private val antes = evento("e-antes", CashDrawerEventType.CASH_SALE, 32_600, "Antes de abrir la caja · 09:11")
    private val normal = evento("e-normal", CashDrawerEventType.CASH_SALE, 7_400)

    @Test
    fun `P1 el corte dice cuanto se cobro antes de abrir, justo arriba de la diferencia`() {
        val t = papel(listOf(antes, normal))
        val corrido = t.replace("\n", " ")
        assertTrue(t, corrido.contains("Incluye $326.00 cobrados antes de abrir la caja (09:11)"))
        // Esperado = 500 + 326 + 74 = 900 = conteo: «Diferencia» en cero, y la línea va antes que ella y después del conteo.
        val incluye = t.indexOf("Incluye")
        assertTrue("después del conteo", incluye > t.indexOf("Conteo real"))
        assertTrue("antes de la diferencia", incluye < t.indexOf("Diferencia"))
    }

    @Test
    fun `suma todos los del prefijo y la hora es la mas temprana del dia de negocio`() {
        val a = CorteTicketBuilder.antesDeAbrir(
            listOf(
                evento("a1", CashDrawerEventType.CASH_SALE, 10_000, "Antes de abrir la caja · 01:10"),
                evento("a2", CashDrawerEventType.CASH_SALE, 5_000, "Antes de abrir la caja · 23:50"),
                normal,
            ),
        )
        assertEquals(15_000, a?.cents)
        // Las 01:10 son de la madrugada del MISMO día de negocio (empieza a las 4:00): van después de las 23:50.
        assertEquals("23:50", a?.desde)
    }

    @Test
    fun `sin cobros antes de abrir no sale la linea`() {
        val t = papel(listOf(normal), session = cerrada.copy(actualAmountCents = 57_400))
        assertFalse(t.contains("Incluye"))
        assertNull(CorteTicketBuilder.antesDeAbrir(listOf(normal)))
    }

    @Test
    fun `el corte parcial no la imprime (no hay diferencia todavia)`() {
        val t = papel(listOf(antes, normal), session = cerrada.copy(closedAt = null, actualAmountCents = null), isPartial = true)
        assertFalse(t.contains("Incluye"))
    }

    @Test
    fun `Caja Barra sale solo cuando la caja no es la principal`() {
        assertTrue(papel(listOf(normal), session = cerrada.copy(cajaId = "c-barra"), nombreDeLaCaja = "Barra").contains("Caja: Barra"))
        // La principal (cajaId null) no lleva renglón, aunque se sepa su nombre: así sale hoy.
        assertFalse(papel(listOf(normal), nombreDeLaCaja = "Caja principal").contains("Caja: "))
        // Sin nombre conocido, nada.
        assertFalse(papel(listOf(normal), session = cerrada.copy(cajaId = "c-barra")).contains("Caja: "))
    }
}
