package com.avoqado.pos.orders.presentation

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.data.model.comoDetalle
import com.avoqado.pos.orders.data.model.deQuienEs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:15ec4b14:D20, D22 y D12: el renglón de «Cuentas» sólo decía el folio, y «Confirmado» con palomita verde en lo que nadie había pagado. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DeQuienEsLaCuentaTest {

    @get:Rule val rule = createComposeRule()

    // 4:30 p. m. y 4:41 p. m. del 29-abr en México.
    private val cuenta = OrderSummary("o", customerName = "Ana López", status = "PENDING", createdAt = "2026-04-29T22:41:00.000Z",
        citaAt = "2026-04-29T22:30:00.000Z")

    @Before fun zona() = VenueTimeZone.set("America/Mexico_City")

    @Test fun `dice el nombre y la hora de su cita, con la palabra del giro`() {
        assertEquals("Ana López · Cita 4:30 p. m.", cuenta.deQuienEs("cita"))
        assertEquals("Ana López · Reserva 4:30 p. m.", cuenta.deQuienEs("reserva"))
        assertEquals("el lugar de una clase es reserva en cualquier giro", "Ana López · Reserva 4:30 p. m.", cuenta.copy(citaDeClase = true).deQuienEs("cita"))
    }

    @Test fun `si la cuenta se abrio otro dia, dice de que dia era la cita`() =
        assertEquals("Ana López · Cita 28 de abril, 4:30 p. m.", cuenta.copy(citaAt = "2026-04-28T22:30:00.000Z").deQuienEs("cita"))

    @Test fun `dice lo que sepa, y nada si no sabe nada o el SERVIDOR es anterior`() {
        assertEquals("Ana López", cuenta.copy(citaAt = null).deQuienEs("cita"))
        assertEquals("Cita 4:30 p. m.", cuenta.copy(customerName = " ").deQuienEs("cita"))
        assertNull(cuenta.copy(customerName = null, citaAt = null).deQuienEs("cita"))
    }

    @Test fun `la que su paquete ya pago no dice Pendiente`() {
        rule.setContent { EstadoEnLaLista(cuenta.copy(pagadaConPaquete = true)) }
        rule.onNodeWithText("Pagada con paquete").assertExists()
        rule.onNodeWithText("Pendiente").assertDoesNotExist()
        assertEquals("también en la copia que se enseña mientras llega el detalle", true, cuenta.copy(pagadaConPaquete = true).comoDetalle().pagadaConPaquete)
    }

    @Test fun `un pedido aceptado y sin pagar dice Sin pagar`() {
        rule.setContent { EstadoEnLaLista(cuenta.copy(status = "CONFIRMED", paymentStatus = "PENDING")) }
        rule.onNodeWithText("Sin pagar").assertExists()
        rule.onNodeWithText("Confirmado").assertDoesNotExist()
    }

    @Test fun `ya pagado en linea sigue diciendo Confirmado`() {
        rule.setContent { EstadoEnLaLista(cuenta.copy(status = "CONFIRMED", paymentStatus = "PAID")) }
        rule.onNodeWithText("Confirmado").assertExists()
    }
}
