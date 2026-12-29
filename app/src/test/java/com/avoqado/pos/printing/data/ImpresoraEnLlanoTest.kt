package com.avoqado.pos.printing.data

import com.avoqado.pos.printing.data.model.PrinterException
import com.avoqado.pos.printing.data.model.PrinterStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.SocketException

/** hz:20bf198f:D2: sin red, la tarjeta enseñaba «Error: Error de conexión: failed to connect to … ENETUNREACH». */
class ImpresoraEnLlanoTest {
    private fun tarjeta(e: Throwable) = PrinterStatus.Error(PrinterException.enLlano(e)).displayName

    @Test
    fun `el texto de Java nunca llega a la tarjeta`() {
        assertEquals("No responde", tarjeta(SocketException("sendto failed: EPIPE (Broken pipe)")))
    }

    @Test
    fun `la causa que ya venia en llano se conserva, sin prefijos`() {
        assertEquals("La impresora no tiene papel", tarjeta(PrinterException.OutOfPaper()))
        assertEquals(
            "Impresora USB no conectada. Revisa el cable.",
            tarjeta(PrinterException.ConnectionFailed("Impresora USB no conectada. Revisa el cable.")),
        )
    }
}
