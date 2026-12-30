package com.avoqado.pos.areatickets.presentation

import com.avoqado.pos.areatickets.data.AreaTicketException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AreaTicketOperatorMessageTest {
    @Test
    fun `printer connection failure keeps the ticket code and gives an actionable route`() {
        val message = areaTicketPrintFailureMessage(
            code = "9069942672",
            error = IllegalStateException(
                "failed to connect to /192.168.100.220 (port 9100) from /192.168.1.192 after 10000ms",
            ),
        )

        assertTrue(message.contains("9069942672"))
        assertTrue(message.contains("Más › Impresoras y cajón"))
        assertTrue(message.contains("misma red"))
        assertTrue(message.contains("PDF"))
        assertFalse(message.contains("192.168"))
        assertFalse(message.contains("9100"))
    }

    @Test
    fun `sin red en area externa dice que hacer y no promete el POS normal`() {
        val offline = AreaTicketException(
            "AREA_TICKETS_REQUIRE_CONNECTION",
            "Los vales por área requieren conexión con Avoqado. El POS normal sigue disponible; reintenta el vale cuando vuelva el servidor.",
            true,
        )
        assertEquals(
            "Sin conexión con Avoqado no se puede emitir el vale. Reintenta cuando vuelva la conexión; mientras, la caja principal puede capturar los productos a mano.",
            areaTicketIssueFailureMessage(offline, externalArea = true),
        )
        assertEquals(offline.message, areaTicketIssueFailureMessage(offline, externalArea = false))
    }

    @Test
    fun `el conflicto de llave avisa del vale que ya se creo y como salir`() {
        // D2 (vales-ciclo): el mismo texto que iOS; la llave ya no rota sola.
        val conflicto = AreaTicketException("AREA_TICKET_IDEMPOTENCY_CONFLICT", "La llave de idempotencia ya fue utilizada…", false)
        assertEquals(
            "Este vale ya se creó con otro contenido. Deja el carrito como estaba para recuperarlo, o vacíalo.",
            areaTicketIssueFailureMessage(conflicto, externalArea = false),
        )
    }

    @Test
    fun `un rechazo del servidor se muestra tal cual`() {
        val negocio = AreaTicketException("EXTERNAL_CODE_MAPPING_MISSING", "Falta el SKU de caja externa para: Leche de almendra (extra).", false)
        assertEquals("Falta el SKU de caja externa para: Leche de almendra (extra).", areaTicketIssueFailureMessage(negocio, externalArea = true))
    }

    // hz:2790c379:D10: WINDOWS no sabe hacer el PDF; ofrecerlo dejaba a la empleada dando vueltas entre dos ventanas.
    @Test
    fun `donde no hay PDF no se ofrece, y el vale sigue diciendo su numero y como reimprimirlo`() {
        val error = areaTicketPrintFailureMessage("9069942672", IllegalStateException(), conPdf = false)
        val pendiente = valePendienteDeImpresionMessage("9069942672", conPdf = false)
        listOf(error, pendiente).forEach {
            assertTrue(it.contains("9069942672"))
            assertFalse(it, it.contains("PDF"))
        }
        assertTrue(pendiente.contains("Reimprímelo"))
        assertTrue(valePendienteDeImpresionMessage("9069942672", conPdf = true).contains("guárdalo como PDF"))
    }

    @Test
    fun `P2 en WINDOWS el aviso dice que el papel pudo salir y no manda a revisar la red`() {
        val motivo = "No se pudo cancelar el trabajo en Windows; revisa la cola de la impresora antes de volver a imprimir."
        val error = com.avoqado.pos.printing.data.model.PrinterException.PrintFailed(motivo)
        assertEquals("El vale 9069942672 ya quedó creado y sigue pendiente de impresión. $motivo", areaTicketPrintFailureMessage("9069942672", error, conPdf = false))
        assertFalse("En ANDROID el motivo técnico no llega a la pantalla", areaTicketPrintFailureMessage("9069942672", error, conPdf = true).contains(motivo))
    }
}
