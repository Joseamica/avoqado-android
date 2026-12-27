package com.avoqado.pos.customerdisplay

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Las estrellas ya pagado, en la pantalla del cliente de la D3 (1280×800 px a densidad 1.5 = 853×533 dp). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w853dp-h533dp-land")
class CalificacionEnElGraciasTest {
    @get:Rule val compose = createComposeRule()

    private val google = "https://search.google.com/local/writereview?placeid=ChIJ12345abc"
    private var pregunta = "¿Qué tal estuvo tu visita?"
    private var puede = true
    private var extras = ""
    private val mandadas = mutableListOf<String>()
    private val whatsApps = mutableListOf<String>()
    private lateinit var state: CustomerDisplayState

    private fun pagado(ticket: String? = "t1", url: String? = "https://recibo.prueba/r/1", tactil: Boolean = true, ofreceRecibo: Boolean = true) {
        state = CustomerDisplayState().apply {
            setPresenting(true); setCustomerCaptureEnabled(tactil); setTouchCapable(tactil)
            calificacion = CalificacionYaPagada(CoroutineScope(Dispatchers.Main.immediate)) { _, cuerpo ->
                if (cuerpo != null) { mandadas += cuerpo; 201 to "{}" }
                else 200 to """{"data":{"canSubmit":$puede,"question":"$pregunta","googleReviewUrl":"$google","reasons":["Tiempo de espera","Atención","Servicio","Otro"]$extras}}"""
            }
        }
        compose.setContent { AvoqadoTheme { CustomerDisplayScreen(state, onTip = {}, onWhatsApp = { whatsApps += it }) } }
        // Después de `setContent`: al pintar por primera vez el reloj alcanza al de la prueba anterior y se comía los 30 s (hz:ae1ef5f1:D3).
        compose.runOnIdle {
            state.show(CustomerContent.Done(totalCents = 45_000, receiptUrl = url, offerReceipt = ofreceRecibo, ticketPorCalificar = ticket))
        }
    }

    private fun estrella(n: Int) = compose.onNodeWithContentDescription("$n estrellas")
    private fun noSale(texto: String) = assertEquals(texto, 0, compose.onAllNodesWithText(texto).fetchSemanticsNodes().size)

    private fun entero(vararg textos: String) {
        val pantalla = compose.onRoot().getUnclippedBoundsInRoot()
        textos.forEach {
            val c = compose.onNodeWithText(it).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("«$it» se sale: $c de $pantalla", c.top >= pantalla.top && c.bottom <= pantalla.bottom && c.left >= pantalla.left && c.right <= pantalla.right)
        }
    }

    @Test
    fun `sale la pregunta del negocio con las estrellas, sin perder WhatsApp ni Correo ni el QR`() {
        pagado()
        entero("¡Gracias por tu compra!", "\$450.00", pregunta, "WhatsApp", "Correo", "Tu ticket")
        (1..5).forEach { estrella(it).assertIsDisplayed() }
        compose.onNodeWithContentDescription("Código QR").assertIsDisplayed()
    }

    @Test
    fun `una pregunta de 60 letras cabe entera con las estrellas`() {
        pregunta = "¿Cómo te sentiste hoy con el servicio de nuestro equipo aquí?".take(60)
        pagado()
        entero("¡Gracias por tu compra!", pregunta, "WhatsApp")
        assertTrue(estrella(5).getUnclippedBoundsInRoot().bottom <= compose.onRoot().getUnclippedBoundsInRoot().bottom)
    }

    @Test
    fun `con 5 el QR cambia a Google y el ticket se puede pedir igual`() {
        pagado()
        estrella(5).performClick()
        entero("¡Gracias! ¿Nos ayudas en Google?", "Escanea con tu celular", "WhatsApp", "Correo")
        noSale("Tu ticket")
        assertEquals(listOf("""{"overallRating":5,"fromDevice":true}"""), mandadas)
    }

    @Test
    fun `con 2 pide el motivo, caben los cuatro y un toque lo manda`() {
        pagado()
        estrella(2).performClick()
        entero("¿Qué podemos mejorar?", "Tiempo de espera", "Atención", "Servicio", "Otro", "WhatsApp")
        assertTrue(mandadas.isEmpty())
        compose.onNodeWithText("Servicio").performClick()
        assertEquals(listOf("""{"overallRating":2,"comment":"Servicio","fromDevice":true}"""), mandadas)
        entero("¡Gracias por tu opinión!", "Tu ticket")
    }

    /**
     * Auditoría del código r1 #1: con 1 a 3 todo subía y «Atención» quedaba donde estaban las estrellas; el segundo toque del cliente (doble toque,
     * o corregir de 3 a 4) mandaba un motivo que no eligió.
     */
    private fun `el segundo toque en el mismo lugar no elige un motivo`() {
        pagado()
        val antes = (1..5).map { estrella(it).getUnclippedBoundsInRoot() }
        estrella(2).performClick()
        assertEquals(antes, (1..5).map { estrella(it).getUnclippedBoundsInRoot() })
        val abajo = antes.maxOf { it.bottom }
        listOf("Tiempo de espera", "Atención", "Servicio", "Otro").forEach {
            assertTrue("«$it» quedó bajo el dedo", compose.onNodeWithText(it).getUnclippedBoundsInRoot().top >= abajo)
        }
        estrella(4).performClick()
        assertEquals(listOf("""{"overallRating":4,"fromDevice":true}"""), mandadas)
    }

    @Test
    fun `con la pregunta corta las estrellas no se mueven al pedir el motivo`() = `el segundo toque en el mismo lugar no elige un motivo`()

    @Test
    fun `con la pregunta mas larga tampoco, y todo cabe`() {
        pregunta = "¿CÓMO MEJORAMOS NUESTROS MAGNÍFICOS DESAYUNOS Y MOMENTOS YA?"
        pagado()
        entero("¡Gracias por tu compra!", "\$450.00", pregunta)
        val techo = compose.onNodeWithText(pregunta).getUnclippedBoundsInRoot().bottom
        assertTrue(estrella(1).getUnclippedBoundsInRoot().top >= techo)
        val antes = estrella(3).getUnclippedBoundsInRoot()
        estrella(3).performClick()
        assertEquals(antes, estrella(3).getUnclippedBoundsInRoot())
        entero("¿Qué podemos mejorar?", "Tiempo de espera", "Atención", "Servicio", "Otro")
    }

    /** Mesas: «Listo» destruye el cobro y se va el formulario; la pregunta y lo que el cliente ya tocó siguen. */
    @Test
    fun `al volver al plano se va el formulario y sigue la pregunta donde iba`() {
        val mesa = object : CobroALaVista { override fun volverALaVista() = Unit }
        pagado()
        compose.runOnIdle { state.show(state.content.value, de = mesa) }
        estrella(2).performClick()
        compose.runOnIdle { state.olvidar(mesa) }
        noSale("WhatsApp")
        entero("¿Qué podemos mejorar?", "Atención", "Tu ticket")
    }

    @Test
    fun `mandarse el ticket no quita la pregunta`() {
        pagado()
        compose.runOnIdle { state.setReceiptSend(CustomerDisplayState.ReceiptSend.Sent) }
        entero(pregunta, "¡Ticket enviado!")
        noSale("WhatsApp")
        estrella(4).performClick()
        entero("¡Gracias por tu opinión!")
    }

    /** Los botones no se mueven bajo el dedo del cliente cuando la pregunta llega tarde: el acomodo ya es el de dos lados. */
    @Test
    fun `sin respuesta del servidor quedan el gracias y el ticket, sin estrellas`() {
        puede = false
        pagado()
        entero("¡Gracias por tu compra!", "\$450.00", "WhatsApp", "Correo", "Tu ticket")
        noSale(pregunta)
        assertEquals(0, compose.onAllNodesWithText("5 estrellas").fetchSemanticsNodes().size)
    }

    @Test
    fun `con Ofrecer recibo apagado salen las estrellas sin QR, y con 5 el de Google`() {
        pagado(ofreceRecibo = false)
        entero(pregunta)
        noSale("Tu ticket"); noSale("WhatsApp")
        estrella(5).performClick()
        entero("¡Gracias! ¿Nos ayudas en Google?", "Escanea con tu celular")
    }

    @Test
    fun `si el cliente no puede tocar su pantalla no se le pregunta`() {
        pagado(tactil = false)
        entero("¡Gracias por tu compra!", "Escanea tu ticket")
        noSale(pregunta)
    }

    @Test
    fun `un cobro que no se califica se ve como siempre`() {
        pagado(ticket = null)
        entero("¿Cómo quieres tu ticket?", "WhatsApp", "Correo")
        noSale(pregunta)
    }

    // ── Las preguntas que agrega el dueño (hz:736a17d8:D1): una sola pantalla ──

    private val larga1 = "¿QUÉ TE PARECIÓ LA LIMPIEZA DE NUESTRAS MESAS Y BAÑOS HOY MÁS?".take(60)
    private val larga2 = "¿CÓMO MEJORAMOS NUESTROS MAGNÍFICOS DESAYUNOS Y MOMENTOS YA?"

    @Test
    fun `tres preguntas de 60 letras caben enteras en la D3, cada una con sus estrellas del tamaño de un dedo`() {
        pregunta = larga2
        extras = ""","extraQuestions":["$larga1","${larga2.reversed()}"],"asked":"x.y""""
        pagado()
        entero("¡Gracias por tu compra!", "\$450.00", larga2, larga1, larga2.reversed(), "WhatsApp", "Correo", "Tu ticket")
        val pantalla = compose.onRoot().getUnclippedBoundsInRoot()
        val principal = estrella(1).getUnclippedBoundsInRoot()
        for (extra in listOf(larga1, larga2.reversed())) {
            val texto = compose.onNodeWithText(extra).getUnclippedBoundsInRoot()
            assertTrue("«$extra» se encima con la principal", texto.top >= principal.bottom)
            for (n in 1..5) {
                val e = compose.onNodeWithContentDescription("$extra: $n estrellas").assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("$n: $e", e.bottom <= pantalla.bottom && e.left >= texto.right && (e.right - e.left).value >= 44f)
            }
        }
        assertTrue(compose.onNodeWithText(larga1).getUnclippedBoundsInRoot().bottom <= compose.onNodeWithText(larga2.reversed()).getUnclippedBoundsInRoot().top)
    }

    @Test
    fun `con mas preguntas la principal no se mueve, no pide motivo y Google sale a la vez`() {
        extras = ""","extraQuestions":["¿La atención?","¿La puntualidad?"],"asked":"x.y""""
        pagado()
        val antes = estrella(5).getUnclippedBoundsInRoot()
        estrella(2).performClick()
        noSale("¿Qué podemos mejorar?")
        entero(pregunta, "¿La atención?", "¿La puntualidad?")
        estrella(5).performClick()
        assertEquals(antes, estrella(5).getUnclippedBoundsInRoot())
        compose.onNodeWithContentDescription("¿La atención?: 4 estrellas").performClick()
        entero(pregunta, "¿La puntualidad?", "¿Nos ayudas en Google?")
        assertTrue(mandadas.isEmpty())
        compose.onNodeWithContentDescription("¿La puntualidad?: 3 estrellas").performClick()
        assertEquals(listOf("""{"overallRating":5,"fromDevice":true,"asked":"x.y","answers":[4,3]}"""), mandadas)
        entero("¡Gracias! ¿Nos ayudas en Google?", "Escanea con tu celular")
        noSale("¿La atención?")
    }
}
