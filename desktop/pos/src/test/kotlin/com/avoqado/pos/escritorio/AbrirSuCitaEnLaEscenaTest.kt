package com.avoqado.pos.escritorio

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * hz:0e9fdf20:D1 en WINDOWS, con la app entera: la caja elige al cliente, le avisa de su anticipo, y «Abrir su cita» abre la ficha con
 * «¿Qué pasó en la caja?». El backend de las pruebas es un puerto cerrado: aquí un servidor local contesta por él, como proxy.
 */
@OptIn(ExperimentalTestApi::class)
class AbrirSuCitaEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS abrir su cita")
    /** Lo que contesta por ruta. Va antes que [servidor], que la lee; la prueba cambia una a media escena. */
    private val respuestas = ConcurrentHashMap(
        mapOf(
            "/mobile/venues/venue-a/customers" to
                """{"data":[{"id":"c1","firstName":"Ana","lastName":"López","phone":"5512345678"}],"meta":{"totalCount":1}}""",
            "/customers/c1/unused-deposits" to
                """{"deposits":[{"reservationId":"r1","guestName":"Ana López","startsAt":"2026-04-29T16:00:00.000Z","amount":"300"}]}""",
            "/dashboard/venues/venue-a/reservations/r1" to
                """{"id":"r1","venueId":"venue-a","confirmationCode":"RES-ANA","cancelSecret":"s","status":"CONFIRMED","channel":"DASHBOARD",
                "startsAt":"2026-04-29T16:00:00.000Z","endsAt":"2026-04-29T17:00:00.000Z","duration":60,"guestName":"Ana López",
                "createdAt":"2026-04-28T10:00:00.000Z","updatedAt":"2026-04-28T10:05:00.000Z","depositAmount":"300","depositStatus":"PAID",
                "depositRequestedAt":"2026-04-28T09:00:00.000Z",
                "depositQuestion":{"amount":"300","since":"2026-04-28T10:00:00.000Z","orderWithoutDeposit":null}}""",
        ),
    )
    private val servidor: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { intercambio ->
            intercambio.use {
                val contesta = respuestas.entries.firstOrNull { (ruta) -> it.requestURI.path.endsWith(ruta) }?.value
                val cuerpo = (contesta ?: "{}").toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.responseHeaders.add("Connection", "close")   // ninguna conexión a este servidor le queda guardada a la prueba que sigue
                it.sendResponseHeaders(if (contesta == null) 404 else 200, cuerpo.size.toLong())
                it.responseBody.write(cuerpo)
            }
        }
        start()
    }

    @BeforeTest fun preparar() {
        // Con propiedades y no con `ProxySelector.setDefault`: `ConexionesCompartidas.base` vive toda la JVM, y si otra prueba ya lo creó se queda con
        // el selector de entonces. El de Java lee éstas en cada petición. Sin «nonProxyHosts» vacío se salta 127.0.0.1.
        System.setProperty("http.proxyHost", servidor.address.hostString)
        System.setProperty("http.proxyPort", servidor.address.port.toString())
        System.setProperty("http.nonProxyHosts", "")
        banco.preparar()
        val almacen = Escritorio.inyector.getInstance(SecureStorage::class.java)
        assertTrue(
            almacen.saveLogin("caja", "caja@prueba.mx", "Caja", "Uno", "venue-a", "Local", "local", "OWNER", "a", "r", venuePermissions = listOf("*:*")),
        )
    }

    @AfterTest fun soltar() {
        banco.soltar()
        listOf("http.proxyHost", "http.proxyPort", "http.nonProxyHosts").forEach(System::clearProperty)
        servidor.stop(0)
    }

    private fun ComposeUiTest.hay(texto: String) =
        runOnUiThread { onAllNodesWithText(texto, substring = true).fetchSemanticsNodes().isNotEmpty() }

    /**
     * El reloj se empuja a mano: con la app entera siempre hay algo dibujándose, y en automático Compose no llega al reposo. Y todo va en el
     * hilo de Swing, como en la caja: la navegación no se deja mover desde otro. Se suelta entre pasos: por ahí entra lo que contesta la red.
     */
    private fun ComposeUiTest.esperar(texto: String, quede: Boolean = true) {
        val hasta = System.nanoTime() + 30_000_000_000
        while (hay(texto) != quede) {
            check(System.nanoTime() < hasta) {
                val sale = runOnUiThread {
                    onAllNodesWithText("", substring = true).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].joinToString(" ") }
                }
                "${if (quede) "no apareció" else "no se fue"} «$texto»; sale: $sale"
            }
            runOnUiThread { mainClock.advanceTimeBy(100) }
            Thread.sleep(50)
        }
        runOnUiThread { mainClock.advanceTimeBy(800) }   // que termine la transición: a la mitad, el toque cae en la pantalla de antes
    }

    /** El primero: un número también puede salir en un contador, y la pestaña va antes que lo suyo. */
    private fun ComposeUiTest.toca(cual: SemanticsMatcher, como: TouchInjectionScope.() -> Unit = { click() }) = runOnUiThread {
        onAllNodes(cual and hasClickAction()).onFirst().performTouchInput(como)
        mainClock.advanceTimeBy(800)
    }
    private fun ComposeUiTest.toca(texto: String) = toca(hasText(texto))

    @Test fun `Abrir su cita abre la ficha con la pregunta, y un doble toque la abre una sola vez`() = runDesktopComposeUiTest(1366, 768) {
        setContent { AppEscritorio() }
        mainClock.advanceTimeBy(1_600)   // el splash tapa los clics
        mainClock.autoAdvance = false

        esperar("Teclado")
        toca("Teclado")
        esperar("+ Nota")
        listOf("5", "0", "0", "+").forEach { toca(it) }
        esperar("Cobrar \$5.00")
        toca("Agregar cliente")
        esperar("Ana López")
        toca("Ana López")
        esperar("Abrir su cita")
        assertTrue(hay("Ana López trae \$300.00 de anticipo de su cita de hoy"))

        toca(hasText("Abrir su cita")) { doubleClick() }
        esperar("Anticipo sin usar: \$300.00 · ¿Qué pasó en la caja?")
        assertTrue(hay("Todavía no le cobramos"))

        // Cerrarla una vez regresa a la venta, con su cliente y su aviso: no quedó otra ficha debajo.
        toca(hasContentDescription("Cerrar"))
        esperar("Abrir su cita")
        assertTrue(!hay("¿Qué pasó en la caja?"))

        // La abre otra vez, la atiende ahí y regresa: su cuenta ya se abrió con el anticipo, y la caja dice cuánto falta y dónde se cobra.
        toca("Abrir su cita")
        esperar("Anticipo sin usar: \$300.00 · ¿Qué pasó en la caja?")
        respuestas["/customers/c1/unused-deposits"] = """{"deposits":[],"accounts":[{"reservationId":"r1","orderId":"o1",
            "orderNumber":"RES-77","isTableOrder":false,"guestName":"Ana López","startsAt":"2026-04-29T16:00:00.000Z","productIds":["corte"],"remaining":"500"}]}"""
        toca(hasContentDescription("Cerrar"))
        val suCuenta = "La cuenta de la cita de Ana López de hoy a las 10:00 a. m. ya está abierta, con su anticipo descontado: faltan \$500.00. " +
            "Cóbrala en Más › Cuentas (RES-77). Si su servicio está en esta venta, quítalo."
        esperar(suCuenta)
        assertTrue(!hay("Abrir su cita"))
        assertTrue(hay("Cobrar \$5.00"))

        // Otra venta con el mismo cliente vuelve a preguntar, y se entera antes de marcarle nada.
        toca("Guardar carrito")
        esperar("¡Carrito guardado!")
        esperar("¡Carrito guardado!", quede = false)   // tapa la pantalla: el siguiente toque sería para quitarlo
        assertTrue(hay("Agregar cliente"))
        assertTrue(!hay(suCuenta))
        toca("Agregar cliente")
        esperar("Ana López")
        toca("Ana López")
        esperar(suCuenta)
        assertTrue(hay("El carrito está vacío"))
    }
}
