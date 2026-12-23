package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:a41e2e94:D38: en los movimientos de la caja, un reembolso en efectivo no se llama «Retiro de efectivo». */
class NombreDeLaSalidaTest {

    @Test
    fun `lo que saca la cajera con el botón es un retiro`() {
        for (nota in listOf("Bajada al banco", "", null, "Se dio el Reembolso: de ayer")) {
            assertEquals("Retiro de efectivo", nombreDeLaSalida(nota))
        }
    }

    @Test
    fun `lo que escribe el servidor al reembolsar en efectivo no es un retiro`() {
        for (nota in listOf("${CorteTicketBuilder.PREFIJO_REEMBOLSO} cliente inconforme", CorteTicketBuilder.PREFIJO_REEMBOLSO)) {
            assertEquals("Reembolso en efectivo", nombreDeLaSalida(nota))
        }
    }
}
