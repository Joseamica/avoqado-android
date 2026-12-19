package com.avoqado.pos.kiosk

import com.avoqado.pos.kiosk.domain.KioskCodePanel
import com.avoqado.pos.kiosk.domain.KioskCodePanel.Note
import com.avoqado.pos.kiosk.domain.KioskCodePanel.Stage
import com.avoqado.pos.kiosk.domain.primerNombre
import com.avoqado.pos.kiosk.domain.textoDelPanel
import com.avoqado.pos.kiosk.domain.vigenciaTexto
import org.junit.Assert.assertEquals
import org.junit.Test

class KioskCodigoTest {
    private fun panel(
        phoneHint: String? = null, viaWhatsapp: Boolean = false, viaEmail: Boolean = false,
        note: Note? = null, attemptsLeft: Int = 3,
    ) = KioskCodePanel("r1", "Sofía", Stage.Enter, phoneHint = phoneHint, viaWhatsapp = viaWhatsapp,
        viaEmail = viaEmail, note = note, attemptsLeft = attemptsLeft)

    @Test fun textos() {
        assertEquals("Te mandamos un código al WhatsApp que termina en 65 y a tu correo", textoDelPanel(panel(phoneHint = "65", viaWhatsapp = true, viaEmail = true)))
        assertEquals("Te mandamos un código al WhatsApp que termina en 65", textoDelPanel(panel(phoneHint = "65", viaWhatsapp = true)))
        assertEquals("Te mandamos un código a tu correo", textoDelPanel(panel(viaEmail = true)))
        assertEquals("Código incorrecto. Te quedan 2 intentos", textoDelPanel(panel(note = Note.Wrong, attemptsLeft = 2)))
        assertEquals("Código incorrecto. Te queda 1 intento", textoDelPanel(panel(note = Note.Wrong, attemptsLeft = 1)))
        assertEquals("Ya no quedan intentos. Pide que te registren en el mostrador", textoDelPanel(panel(note = Note.NoAttempts)))
        assertEquals("Sin conexión: no podemos mandarte el código. Pide que te registren en el mostrador", textoDelPanel(panel(note = Note.OfflineSend)))
        assertEquals("No pudimos registrar tu llegada. Pide ayuda en el mostrador.", textoDelPanel(panel(note = Note.Rejected)))
        assertEquals("No pudimos mandarte el código. Pide que te registren en el mostrador", textoDelPanel(panel(note = Note.CannotSend)))
        val sinEntregas = panel(phoneHint = "65", viaWhatsapp = true).copy(sinEntregas = true)
        assertEquals("Ya pediste el código 3 veces. Si te llegó, escríbelo aquí o pide que te registren en el mostrador", textoDelPanel(sinEntregas))
        assertEquals("Código incorrecto. Te quedan 2 intentos", textoDelPanel(sinEntregas.copy(note = Note.Wrong, attemptsLeft = 2)))
    }

    @Test fun vigenciaYNombre() {
        assertEquals("Vigencia: 30 días", vigenciaTexto(30))
        assertEquals("Vigencia: 1 día", vigenciaTexto(1))
        assertEquals("Sin vencimiento", vigenciaTexto(null))
        assertEquals("Sofía", primerNombre("Sofía P."))
    }

    /** hz:79185340:D6: un paquete que empieza a contar en la primera clase lo dice así; los tres de hoy no cambian. */
    @Test fun vigenciaDesdeLaPrimeraClase() {
        assertEquals("30 días desde tu primera clase", vigenciaTexto(30, true))
        assertEquals("1 día desde tu primera clase", vigenciaTexto(1, true))
        assertEquals("Vigencia: 30 días", vigenciaTexto(30, false))
        assertEquals("Vigencia: 1 día", vigenciaTexto(1, false))
        assertEquals("Sin vencimiento", vigenciaTexto(null, false))
        // Sin días no hay nada que contar: el interruptor sólo existe con días (SERVIDOR), así que se queda lo de hoy.
        assertEquals("Sin vencimiento", vigenciaTexto(null, true))
    }
}
