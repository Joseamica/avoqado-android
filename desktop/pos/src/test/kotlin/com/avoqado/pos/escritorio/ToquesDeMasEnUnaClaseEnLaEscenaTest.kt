package com.avoqado.pos.escritorio

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.escritorio.dibujo.DibujoDeLaCaja
import com.avoqado.pos.escritorio.dibujo.ETIQUETA_DE_LA_BANDA
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val CLASE = "/class-sessions/s1"

/**
 * hz:01434b10:D2 con la app entera: aquí los clics sí llegan dentro de la hoja (en las pruebas de ANDROID, no), y están la barra de abajo, el
 * «Guardar» de verdad y lo que sale al SERVIDOR. El backend lo contesta un servidor local, como en [AbrirSuCitaEnLaEscenaTest].
 */
@OptIn(ExperimentalTestApi::class)
class ToquesDeMasEnUnaClaseEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS toques en una clase")
    private val clase = ZonedDateTime.now(ZoneId.of("America/Mexico_City")).truncatedTo(ChronoUnit.HOURS).toInstant().let {
        """{"id":"s1","venueId":"venue-a","productId":"p1","product":{"id":"p1","name":"Yoga"},"startsAt":"$it","endsAt":"${it.plusSeconds(3_600)}",
            "duration":60,"capacity":10,"reservations":[],"enrolled":0,"acceptsPackages":true}"""
    }
    private val respuestas = mapOf(
        "/venues/venue-a/customers" to """{"data":[{"id":"c1","firstName":"Ana","lastName":"López","phone":"5512345678"}],"meta":{"totalCount":1}}""",
        "/reservations/calendar" to """{"reservations":[]}""",
        "/class-sessions" to "[$clase]",
        CLASE to clase,
        "$CLASE/attendees" to """{"id":"r1"}""",
    )
    /** Método, ruta y cuerpo de lo que llegó. */
    private val peticiones = ConcurrentLinkedQueue<Triple<String, String, String>>()
    private val servidor: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { intercambio ->
            intercambio.use {
                peticiones += Triple(it.requestMethod, it.requestURI.path, it.requestBody.readBytes().decodeToString())
                val contesta = respuestas.entries.firstOrNull { (ruta) -> it.requestURI.path.endsWith(ruta) }?.value
                val cuerpo = (contesta ?: "{}").toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.responseHeaders.add("Connection", "close")
                it.sendResponseHeaders(if (contesta == null) 404 else 200, cuerpo.size.toLong())
                it.responseBody.write(cuerpo)
            }
        }
        start()
    }

    @BeforeTest fun preparar() {
        System.setProperty("http.proxyHost", servidor.address.hostString)
        System.setProperty("http.proxyPort", servidor.address.port.toString())
        System.setProperty("http.nonProxyHosts", "")
        banco.preparar()
        val almacen = Escritorio.inyector.getInstance(SecureStorage::class.java)
        assertTrue(almacen.saveLogin("caja", "caja@prueba.mx", "Caja", "Uno", "venue-a", "Local", "local", "OWNER", "a", "r", venuePermissions = listOf("*:*")))
        almacen.guardarCalendario(almacen.venueId!!, true)
    }

    @AfterTest fun soltar() {
        banco.soltar()
        listOf("http.proxyHost", "http.proxyPort", "http.nonProxyHosts").forEach(System::clearProperty)
        servidor.stop(0)
    }

    private fun ComposeUiTest.hay(cual: SemanticsMatcher) = runOnUiThread { onAllNodes(cual).fetchSemanticsNodes().isNotEmpty() }
    private fun ComposeUiTest.hay(texto: String) = hay(hasText(texto, substring = true))

    /** El reloj se empuja a mano, y se suelta entre pasos: por ahí entra lo que contesta la red (como en [AbrirSuCitaEnLaEscenaTest]). */
    private fun ComposeUiTest.pasan(ms: Long) = repeat((ms / 50).toInt()) {
        runOnUiThread { mainClock.advanceTimeBy(50) }
        Thread.sleep(10)
    }

    private fun ComposeUiTest.esperar(cual: SemanticsMatcher) {
        val hasta = System.nanoTime() + 30_000_000_000
        while (!hay(cual)) {
            check(System.nanoTime() < hasta) {
                "no apareció ${cual.description}; sale: ${loQueSale()}"
            }
            pasan(100)
        }
        pasan(800) // que termine la transición
    }

    private fun ComposeUiTest.loQueSale() = runOnUiThread {
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString(" ") }
    }

    private fun ComposeUiTest.pica(donde: Offset, conRaton: Boolean = false) = runOnUiThread {
        val pantalla = onAllNodes(isRoot()).onLast()
        if (conRaton) pantalla.performMouseInput { click(donde) } else pantalla.performTouchInput { click(donde) }
    }
    private fun ComposeUiTest.centroDe(cual: SemanticsMatcher) = runOnUiThread { onAllNodes(cual and hasClickAction()).onFirst().fetchSemanticsNode().boundsInWindow }
    private fun ComposeUiTest.tocaPorNombre(cual: SemanticsMatcher) {
        runOnUiThread { onAllNodes(cual and hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.OnClick) }
        pasan(800)
    }

    private fun enUnaClase(prueba: ComposeUiTest.() -> Unit) = runDesktopComposeUiTest(1366, 768) {
        mainClock.autoAdvance = false // antes de pintar: con las reservas prendidas la app nunca llega al reposo
        setContent { CompositionLocalProvider(LocalEsEscritorio provides true) { AppEscritorio() } } // como Main: las hojas llevan su X
        pasan(1_600) // el splash tapa los clics
        esperar(hasText("Calendario"))
        tocaPorNombre(hasText("Calendario"))
        esperar(hasText("Yoga", substring = true))
        tocaPorNombre(hasText("Yoga", substring = true))
        esperar(hasText("Asistentes (0/10)"))
        tocaPorNombre(hasText("Asistentes (0/10)"))
        prueba()
    }

    private val interruptor = hasText("Usar su paquete") and isToggleable()
    private val mas = hasText("+")

    private fun guardadas() = peticiones.filter { (metodo) -> metodo == "PATCH" }

    /**
     * Y la primera elección ([primero]), con un toque de verdad en cuanto la hoja la deja alcanzar: un filtro dentro de la hoja se la quedaría. La otra
     * va después; [conPaquete]: cómo debe quedar el interruptor.
     */
    private fun ComposeUiTest.picaYElige(conRaton: Boolean, primero: SemanticsMatcher = interruptor, donde: (Rect) -> Offset) {
        val boton = donde(centroDe(hasText("Agregar asistente")))
        repeat(7) {
            pica(boton, conRaton)
            pasan(300)
            assertTrue(!hay("Usar su paquete"), "la hoja salió bajo el toque ${it + 1}")
        }
        var antes: Rect? = null
        var cuadros = 0
        while (true) { // hasta que deja de subir: antes de eso nadie le atina
            check(cuadros++ < 100) { "la hoja no salió" }
            runOnUiThread { mainClock.advanceTimeByFrame() }
            val ahora = if (hay(primero)) centroDe(primero) else null
            if (ahora != null && ahora == antes && ahora.height > 0) break
            antes = ahora
        }
        pica(centroDe(primero).center, conRaton)
        pasan(1_000)
        val apagaElPaquete = primero == interruptor
        assertTrue(hay(interruptor and if (apagaElPaquete) isOff() else isOn()), "«Usar su paquete» no quedó como se eligió; sale: ${loQueSale()}")
        if (apagaElPaquete) {
            pica(centroDe(mas).center, conRaton)
            pasan(200)
        }
        tocaPorNombre(hasContentDescription("Solo inscribir"))
        pasan(1_000)
        val alta = peticiones.single { (metodo, ruta) -> metodo == "POST" && ruta.endsWith("$CLASE/attendees") }.third
        assertEquals(!apagaElPaquete, "\"usePackage\":true" in alta, alta)
        assertTrue("\"partySize\":2" in alta, "«Lugares» no quedó en los que se eligieron: $alta")
    }

    @Test fun `P1 picar Agregar asistente con el dedo no elige nada, y la primera eleccion cuenta`() = enUnaClase { picaYElige(conRaton = false) { it.center } }

    /** En la orilla del botón: la hoja es más angosta, y el segundo clic a su lado la cerraba. */
    @Test fun `P1 picar con el raton a un lado de la hoja no la cierra, y la primera eleccion cuenta`() =
        enUnaClase { picaYElige(conRaton = true) { Offset(it.left + 20, it.center.y) } }

    /** Codex r2 #3: «+» se tocaba siempre un segundo después, y una espera sólo sobre «Lugares» habría pasado. */
    @Test fun `P1 el primer toque en Lugares cuenta`() = enUnaClase { picaYElige(conRaton = true, primero = mas) { it.center } }

    @Test fun `P1 picar Editar no guarda`() = enUnaClase {
        val boton = centroDe(hasText("Editar")).center
        repeat(7) {
            pica(boton)
            pasan(300)
            assertTrue(!hay("Editar clase"), "abrió bajo el toque ${it + 1}")
        }
        esperar(hasText("Guardar"))
        assertEquals(emptyList(), guardadas())
        pica(centroDe(hasText("Guardar")).center) // y ya abierta, el primero guarda
        pasan(1_000)
        assertEquals(1, guardadas().size)
    }

    /** Codex r1 #1: la franja de arriba y la barra de abajo son de la pantalla de afuera, y sus toques no contaban: «Guardar» salía a media ráfaga. */
    @Test fun `P1 los toques fuera de la clase tambien cuentan`() = enUnaClase {
        val boton = centroDe(hasText("Editar")).center
        pica(boton)
        repeat(3) {
            pasan(300)
            pica(Offset(4f, 750f)) // la orilla de la barra: ahí no hay botón
        }
        pasan(300)
        assertTrue(!hay("Editar clase"), "abrió con toques cada 300 ms")
        pica(boton)
        pasan(300)
        assertEquals(emptyList(), guardadas())
    }

    /** Codex r2 #1: la banda «Esta computadora tarda en dibujar la pantalla» va en su renglón, arriba de la app. */
    @Test fun `P1 los toques en la banda de la computadora lenta tambien cuentan`() {
        val carpeta = Files.createTempDirectory("banda")
        var reloj = 0L
        DibujoDeLaCaja.reiniciarParaPruebas()
        DibujoDeLaCaja.alArrancar(carpeta, { null }, { null }, fijar = { }, ahoraNs = { reloj })
        reloj = 60_000_000_000
        DibujoDeLaCaja.alPintar("OPENGL")
        try {
            enUnaClase {
                val banda = runOnUiThread { onAllNodes(hasTestTag(ETIQUETA_DE_LA_BANDA)).onFirst().fetchSemanticsNode().boundsInWindow }
                pica(centroDe(hasText("Editar")).center)
                repeat(3) {
                    pasan(300)
                    pica(Offset(4f, banda.center.y)) // su margen: ahí no hay botón
                }
                pasan(300)
                assertTrue(!hay("Editar clase"), "abrió con toques cada 300 ms")
            }
        } finally {
            DibujoDeLaCaja.reiniciarParaPruebas()
            carpeta.toFile().deleteRecursively()
        }
    }

    /** Codex r2 #2: al vencer la espera ya no había otra ventana, y salía lo que se había pedido antes de abrirla. */
    @Test fun `P1 otra ventana que se abre y se cierra mientras espera tambien la olvida`() {
        for ((pide, sale) in listOf("Agregar asistente" to "Usar su paquete", "Editar" to "Editar clase")) enUnaClase {
            pica(centroDe(hasText(pide)).center)
            pasan(100)
            pica(centroDe(hasContentDescription("Cambiar usuario")).center)
            var cuadros = 0
            while (PantallaDelPos.ventanasAbiertas.value == 0) { check(cuadros++ < 20) { "no abrió" }; runOnUiThread { mainClock.advanceTimeByFrame() } }
            pasan(50)
            pica(runOnUiThread { onAllNodes(hasContentDescription("Cerrar") and hasClickAction()).onLast().fetchSemanticsNode().boundsInWindow }.center) // la suya, no la ✕ de la clase
            pasan(1_500)
            assertEquals(0, PantallaDelPos.ventanasAbiertas.value, "$pide: quedó algo abierto")
            assertTrue(!hay(sale), "$pide se abrió al cerrar «Cambiar usuario»")
        }
    }

    /** Codex r1 #2: salían las dos ventanas, una encima de la otra. */
    @Test fun `P1 con otra ventana abierta mientras espera, no se abre nada`() {
        for ((pide, sale) in listOf("Agregar asistente" to "Usar su paquete", "Editar" to "Editar clase")) {
            for (ventana in listOf("Reloj checador", "Cambiar usuario")) enUnaClase {
                pica(centroDe(hasText(pide)).center)
                pasan(100)
                pica(centroDe(hasContentDescription(ventana)).center)
                pasan(1_000)
                assertEquals(1, PantallaDelPos.ventanasAbiertas.value, "$pide, $ventana")
                assertTrue(!hay(sale), "$pide se abrió junto con $ventana")
            }
        }
    }
}
