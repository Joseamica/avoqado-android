package com.avoqado.pos.customerdisplay

import com.avoqado.pos.core.data.network.ConnectivityInterceptor
import com.avoqado.pos.core.util.ConnectivityMonitor
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Una calificación por ticket, ya pagado, en la pantalla del cliente (founder, 25-dic-2026). Nada de esto frena ni repite un cobro. */
@OptIn(ExperimentalCoroutinesApi::class)
class CalificacionYaPagadaTest {

    private val google = "https://search.google.com/local/writereview?placeid=ChIJ12345abc"
    private fun se(puede: Boolean, pregunta: String? = "\"¿Qué tal tu corte?\"") = 200 to
        """{"success":true,"data":{"canSubmit":$puede,"reviewsEnabled":true,"question":$pregunta,"googleReviewUrl":"$google","reasons":["Tiempo de espera","Servicio","Otro"],"submittedRating":null}}"""

    private var estados: (String) -> Pair<Int, String> = { se(true) }
    private var respuestas: () -> Pair<Int, String> = { 201 to "{}" }
    private var tarda: (String) -> Long = { 0 }
    private var preguntas = 0
    private val mandadas = mutableListOf<Pair<String, String>>()

    private fun TestScope.nueva() = CalificacionYaPagada(this) { ruta, cuerpo ->
        val ticket = ruta.substringBefore('/')
        if (cuerpo == null) {
            assertEquals("$ticket/review/status?pantalla=cliente", ruta)
            preguntas++
            delay(tarda(ticket))
            estados(ticket)
        } else {
            assertEquals("$ticket/review", ruta)
            mandadas += ticket to cuerpo
            respuestas()
        }
    }

    private fun nota(estrellas: Int, motivo: String? = null) =
        """{"overallRating":$estrellas,${motivo?.let { "\"comment\":\"$it\"," }.orEmpty()}"fromDevice":true}"""

    @Test
    fun `pregunta con el texto del negocio, solo si el servidor confirma que ese ticket se puede calificar`() = runTest {
        val c = nueva()
        c.preguntar("t1")
        assertFalse(c.estado.value!!.sePregunta)
        advanceUntilIdle()
        assertTrue(c.estado.value!!.sePregunta)
        assertEquals("¿Qué tal tu corte?", c.estado.value!!.pregunta)
        assertEquals(listOf("Tiempo de espera", "Servicio", "Otro"), c.estado.value!!.motivos)

        estados = { se(false) }
        c.preguntar("t2")
        advanceUntilIdle()
        assertFalse(c.estado.value!!.sePregunta)
    }

    @Test
    fun `con 5 se manda una sola vez, como hecha en el aparato, y ofrece Google`() = runTest {
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        c.calificar(5); c.calificar(1); advanceUntilIdle()
        assertEquals(listOf("t1" to nota(5)), mandadas)
        assertEquals(google, c.estado.value!!.aGoogle)
    }

    @Test
    fun `con 2 espera el motivo y manda uno solo`() = runTest {
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        c.calificar(2); runCurrent()
        assertTrue(mandadas.isEmpty())
        assertTrue(c.estado.value!!.pideMotivo)
        c.motivo("Servicio"); c.motivo("Otro"); advanceUntilIdle()
        assertEquals(listOf("t1" to nota(2, "Servicio")), mandadas)
        assertFalse(c.estado.value!!.pideMotivo)
        assertNull(c.estado.value!!.aGoogle)
    }

    @Test
    fun `si nadie toca el motivo, a los 20 segundos se manda sin el`() = runTest {
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        c.calificar(1); advanceTimeBy(19_000); runCurrent()
        assertTrue(mandadas.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf("t1" to nota(1)), mandadas)
    }

    @Test
    fun `antes de mandarse se puede corregir la estrella, y sale una sola`() = runTest {
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        c.calificar(1); runCurrent(); c.calificar(5); advanceUntilIdle()
        assertEquals(listOf("t1" to nota(5)), mandadas)
    }

    @Test
    fun `al empezar otro ticket lo elegido sale con la llave del suyo y el nuevo empieza vacio`() = runTest {
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        c.calificar(3); runCurrent()
        c.preguntar("t2"); advanceUntilIdle()
        assertEquals(listOf("t1" to nota(3)), mandadas)
        assertEquals("t2", c.estado.value!!.ticket)
        assertEquals(0, c.estado.value!!.estrellas)
    }

    /** En Mesas, «Listo» destruye el cobro y la pantalla del cliente se vuelve a dibujar con el mismo ticket. */
    @Test
    fun `si la pantalla se vuelve a dibujar, el mismo ticket sigue donde iba`() = runTest {
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        c.calificar(2); runCurrent()
        c.preguntar("t1"); runCurrent()
        assertEquals(2, c.estado.value!!.estrellas)
        assertEquals(1, preguntas)
        c.motivo("Otro"); advanceUntilIdle()
        assertEquals(1, mandadas.size)
    }

    @Test
    fun `la respuesta tardia de un ticket no enciende la pregunta de otro`() = runTest {
        tarda = { if (it == "t1") 5_000 else 0 }
        estados = { se(it == "t1") }
        val c = nueva()
        c.preguntar("t1"); runCurrent(); c.preguntar("t2"); advanceUntilIdle()
        assertEquals("t2", c.estado.value!!.ticket)
        assertFalse(c.estado.value!!.sePregunta)
    }

    @Test
    fun `sin red no se pregunta, y tras dos intentos se deja`() = runTest {
        estados = { throw IOException("sin red") }
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        assertFalse(c.estado.value!!.sePregunta)
        assertEquals(2, preguntas)
    }

    @Test
    fun `una respuesta que no se entiende no pregunta ni truena`() = runTest {
        estados = { 200 to "<html>hotel</html>" }
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        assertFalse(c.estado.value!!.sePregunta)
    }

    @Test
    fun `al mandar, la red y el 5xx se reintentan hasta 3 veces y el 4xx es final`() = runTest {
        val c = nueva()
        val turnos = ArrayDeque<() -> Pair<Int, String>>(listOf({ throw IOException() }, { 503 to "" }, { throw IOException() }, { 400 to "" }))
        respuestas = { turnos.removeFirst()() }
        c.preguntar("t1"); advanceUntilIdle(); c.calificar(5); advanceUntilIdle()
        assertEquals(3, mandadas.size)
        c.preguntar("t2"); advanceUntilIdle(); c.calificar(5); advanceUntilIdle()
        assertEquals(4, mandadas.size)
    }

    @Test
    fun `un servidor anterior no manda pregunta ni motivos ni google - salen los de fabrica`() = runTest {
        estados = { 200 to """{"success":true,"data":{"canSubmit":true}}""" }
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        assertTrue(c.estado.value!!.sePregunta)
        assertNull(c.estado.value!!.pregunta)
        assertTrue(c.estado.value!!.motivos.isNotEmpty())
        c.calificar(5)
        assertNull(c.estado.value!!.aGoogle)
    }

    /** Codex plan r1 #1: una calificación que falla nunca pone a la caja «Sin conexión», y la ruta es la pública del ticket. */
    @Test
    fun `la peticion real va a la ruta publica y no mueve el aviso de conexion de la caja`() = runTest {
        val monitor = mockk<ConnectivityMonitor>(relaxed = true)
        val cliente = OkHttpClient.Builder().addInterceptor(ConnectivityInterceptor(monitor)).build()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("{}"))
            server.enqueue(MockResponse().setResponseCode(201).setBody("{}"))
            server.start()
            val pedir = peticionesDelTicket(cliente, server.url("/api/v1").toString())
            assertEquals(200 to "{}", pedir("t1/review/status?pantalla=cliente", null))
            assertEquals(201 to "{}", pedir("t1/review", nota(5)))
            server.takeRequest().let { assertEquals("GET /api/v1/public/receipt/t1/review/status?pantalla=cliente", "${it.method} ${it.path}") }
            server.takeRequest().let {
                assertEquals("POST /api/v1/public/receipt/t1/review", "${it.method} ${it.path}")
                assertEquals(nota(5), it.body.readUtf8())
            }
            server.shutdown()
            assertTrue(runCatching { pedir("t1/review/status", null) }.isFailure)
        }
        verify { monitor wasNot io.mockk.Called }
    }

    // ── Las preguntas que agrega el dueño (hz:736a17d8:D1) ──

    private fun conExtras() {
        estados = { 200 to """{"data":{"canSubmit":true,"question":"¿Qué tal tu corte?","googleReviewUrl":"$google","reasons":["Otro"],
            "extraQuestions":["¿La atención?","¿La puntualidad?"],"asked":"comprobante-$it"}}""" }
    }

    private fun notas(estrellas: Int, a: Int?, b: Int?, ticket: String = "t1") =
        ticket to """{"overallRating":$estrellas,"fromDevice":true,"asked":"comprobante-$ticket","answers":[$a,$b]}"""

    @Test
    fun `con mas preguntas sale un solo envio al contestar todas, en cualquier orden, con el comprobante de lo que leyo`() = runTest {
        conExtras()
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        assertEquals(listOf("¿La atención?", "¿La puntualidad?"), c.estado.value!!.extras)
        c.responder(1, 4); c.calificar(5); runCurrent()
        assertTrue("todavía falta una", mandadas.isEmpty())
        assertEquals("Google no espera a las demás", google, c.estado.value!!.aGoogle)
        c.responder(0, 3); advanceUntilIdle()
        assertEquals(listOf(notas(5, 3, 4)), mandadas)
    }

    @Test
    fun `con mas preguntas no se piden motivos y a los 20 segundos del ultimo toque sale lo que haya`() = runTest {
        conExtras()
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        c.calificar(2); advanceTimeBy(15_000); runCurrent()
        assertFalse(c.estado.value!!.pideMotivo)
        c.responder(1, 1); advanceTimeBy(15_000); runCurrent()
        assertTrue("el toque reinicia la espera", mandadas.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf(notas(2, null, 1)), mandadas)
        c.responder(0, 5); c.calificar(5); advanceUntilIdle()
        assertEquals("ya salió: no se cambia", 1, mandadas.size)
    }

    @Test
    fun `sin la principal no se manda nada, y al empezar otro ticket sale lo del anterior`() = runTest {
        conExtras()
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle()
        c.responder(0, 5); c.responder(1, 5); advanceUntilIdle()
        assertTrue(mandadas.isEmpty())
        c.preguntar("t2"); advanceUntilIdle()
        assertTrue(mandadas.isEmpty())
        c.calificar(4); runCurrent(); c.preguntar("t3"); advanceUntilIdle()
        assertEquals(listOf(notas(4, null, null, "t2")), mandadas)
    }

    @Test
    fun `sin mas preguntas el comprobante viaja y no van respuestas`() = runTest {
        estados = { 200 to """{"data":{"canSubmit":true,"extraQuestions":[],"asked":"x.y"}}""" }
        val c = nueva()
        c.preguntar("t1"); advanceUntilIdle(); c.calificar(5); advanceUntilIdle()
        assertEquals(listOf("t1" to """{"overallRating":5,"fromDevice":true,"asked":"x.y"}"""), mandadas)
    }
}
