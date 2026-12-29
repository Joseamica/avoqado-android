package com.avoqado.pos.transactions.data.model

import com.avoqado.pos.transactions.presentation.toReceiptData
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:9509ef76:D6: «Ventas» decía «Otro» en lo pagado con Rappi, Uber, «Vales» o la terminal de otro; en Cuentas ya salía su nombre. */
class NombreDeLaFormaDePagoEnVentasTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun venta(datos: String) = json.decodeFromString<Transaction>("""{"id":"pago","amount":99.0,$datos}""")

    @Test
    fun `un OTHER con nombre lo dice en la lista, en el detalle y en el papel`() {
        for (nombre in listOf("Rappi", "Uber Eats", "Vales", "Tarjeta (otra terminal)")) {
            val tx = venta(""""method":"OTHER","tenderLabel":"$nombre"""")
            assertEquals(nombre, tx.methodDescription)
            assertEquals(nombre, tx.toReceiptData("Café").paymentMethod)
        }
    }

    @Test
    fun `sin nombre (SERVIDOR anterior, null o vacío) sigue diciendo Otro`() {
        for (extra in listOf("", ",\"tenderLabel\":null", ",\"tenderLabel\":\"  \"")) {
            assertEquals("Otro", venta(""""method":"OTHER"$extra""").methodDescription)
        }
    }

    @Test
    fun `efectivo y tarjeta no cambian aunque traigan nombre`() {
        assertEquals("Efectivo", venta(""""method":"CASH","tenderLabel":"Efectivo · máquina"""").methodDescription)
        assertEquals("Tarjeta de crédito", venta(""""method":"CREDIT_CARD","tenderLabel":"Tarjeta de crédito"""").methodDescription)
        assertEquals("Visa ****1234", venta(""""method":"CARD","cardBrand":"Visa","maskedPan":"1234","tenderLabel":"X"""").methodDescription)
    }

    @Test
    fun `la tarjeta de regalo y lo pagado en línea conservan su nombre`() {
        assertEquals("Tarjeta de regalo", venta(""""method":"OTHER","esSaldoDeTarjeta":true,"tenderLabel":"Saldo"""").methodDescription)
        assertEquals(PAGADO_EN_LINEA, venta(""""method":"OTHER","esPagadoEnLinea":true,"tenderLabel":"Anticipo"""").methodDescription)
        // hz:0e9fdf20:D24: el que se dejó en la caja dice cómo; con un SERVIDOR anterior, como siempre.
        assertEquals("Anticipo en efectivo", venta(""""method":"OTHER","esPagadoEnLinea":true,"tenderLabel":"Anticipo en efectivo"""").methodDescription)
        assertEquals(PAGADO_EN_LINEA, venta(""""method":"OTHER","esPagadoEnLinea":true""").methodDescription)
    }
}
