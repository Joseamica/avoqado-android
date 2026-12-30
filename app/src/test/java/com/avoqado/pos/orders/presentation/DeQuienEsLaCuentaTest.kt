package com.avoqado.pos.orders.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.orders.data.model.OrderSummary
import com.avoqado.pos.orders.data.model.horaDeSuCita
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:15ec4b14:D20, D22 y D12: el renglón de «Cuentas» sólo decía el folio, y «Confirmado» con palomita verde en lo que nadie había pagado. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // para medir el texto de verdad
class DeQuienEsLaCuentaTest {

    @get:Rule val rule = createComposeRule()

    // 4:30 p. m. y 4:41 p. m. del 29-abr en México.
    private val cuenta = OrderSummary("o", customerName = "Ana López", status = "PENDING", createdAt = "2026-04-29T22:41:00.000Z",
        citaAt = "2026-04-29T22:30:00.000Z")

    @Before fun zona() = VenueTimeZone.set("America/Mexico_City")

    @Test fun `dice la hora de su cita, con la palabra del giro`() {
        assertEquals("Cita 4:30 p. m.", cuenta.horaDeSuCita("cita"))
        assertEquals("Reserva 4:30 p. m.", cuenta.horaDeSuCita("reserva"))
        assertEquals("el lugar de una clase es reserva en cualquier giro", "Reserva 4:30 p. m.", cuenta.copy(citaDeClase = true).horaDeSuCita("cita"))
        assertNull("no es de una cita, o el SERVIDOR es anterior", cuenta.copy(citaAt = null).horaDeSuCita("cita"))
    }

    /** Quien llega sin cita queda guardado como «Sin cita»: el renglón decía «Sin cita · Cita 2:02 p. m.». */
    @Test fun `de quien llego sin cita dice solo la hora`() {
        val sinCita = cuenta.copy(customerName = "Sin cita")
        assertEquals("4:30 p. m.", sinCita.horaDeSuCita("cita"))
        assertEquals("4:30 p. m.", sinCita.copy(customerName = "Sin reserva ").horaDeSuCita("reserva"))
        assertEquals("28 de abril, 4:30 p. m.", sinCita.copy(citaAt = "2026-04-28T22:30:00.000Z").horaDeSuCita("cita"))
    }

    @Test fun `si la cuenta se abrio otro dia, dice de que dia era la cita`() =
        assertEquals("Cita 28 de abril, 4:30 p. m.", cuenta.copy(citaAt = "2026-04-28T22:30:00.000Z").horaDeSuCita("cita"))

    @Test fun `con un nombre largo se corta el nombre y la hora de la cita se lee entera`() {
        val largo = "María Fernanda Guadalupe Hernández Villaseñor de la Garza"
        rule.setContent { Box(Modifier.width(240.dp)) { DeQuienEs(cuenta.copy(customerName = largo), "cita") } }
        // Ancho pintado contra el que pide el texto (`hasVisualOverflow` no sirve: ver MesasEnPantallaAngostaTest).
        fun cortado(texto: String): Boolean {
            val nodo = rule.onNodeWithText(texto).fetchSemanticsNode()
            val medidas = mutableListOf<TextLayoutResult>()
            nodo.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(medidas)
            return nodo.size.width + 1 < medidas.single().multiParagraph.maxIntrinsicWidth
        }
        assertTrue(cortado(largo))
        assertFalse(cortado(" · Cita 4:30 p. m."))
    }

    @Test fun `dice lo que sepa, y nada si no sabe nada`() {
        val ve = mutableStateOf(cuenta.copy(citaAt = null))
        rule.setContent { DeQuienEs(ve.value, "cita") }
        rule.onNodeWithText("Ana López").assertExists()
        ve.value = cuenta.copy(customerName = " ")
        rule.onNodeWithText("Cita 4:30 p. m.").assertExists()
        ve.value = cuenta.copy(customerName = null, citaAt = null)
        rule.waitForIdle()
        rule.onNodeWithText("Cita 4:30 p. m.").assertDoesNotExist()
        rule.onNodeWithText("Ana López").assertDoesNotExist()
    }

    @Test fun `la que su paquete ya pago no dice Pendiente`() {
        rule.setContent { EstadoEnLaLista(cuenta.copy(pagadaConPaquete = true)) }
        rule.onNodeWithText("Pagada con paquete").assertExists()
        rule.onNodeWithText("Pendiente").assertDoesNotExist()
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
