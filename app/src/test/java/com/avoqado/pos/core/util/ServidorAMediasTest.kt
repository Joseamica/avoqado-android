package com.avoqado.pos.core.util

import com.avoqado.pos.core.data.network.ConnectivityInterceptor
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.payment.data.PaymentSyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * hz:2ff61ccf:D4: el SERVIDOR falla A MEDIAS (unas rutas 5xx, otras 200). Cada 5xx apagaba la bandera y cada 200 la prendía; al prenderse,
 * las pantallas y las colas vuelven a pedir lo suyo, y entre eso viene otro 5xx: un ciclo de peticiones (medido el 24-dic en una tableta:
 * 70 en unos 7 s).
 */
class ServidorAMediasTest {
    /** Lo que contesta cada ruta; lo demás (el ping y la salud incluidos), 503. */
    private val rutas = java.util.concurrent.ConcurrentHashMap<String, MockResponse>()
    private val saludSana = MockResponse().setHeader("Content-Type", "application/json").setBody("""{"status":"ok"}""")
    private val server = MockWebServer().also {
        it.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = rutas[request.path] ?: MockResponse().setResponseCode(503)
        }
        it.start()
    }
    @Volatile private var reloj = 1_000_000L
    private val m = monitor(server).also { it.ahoraMs = { reloj } }
    private val cliente = OkHttpClient.Builder().addInterceptor(ConnectivityInterceptor(m)).build()
    private val pantallas = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun cerrar() {
        pantallas.cancel()
        runCatching { server.shutdown() }
    }

    private fun pedir(ruta: String, con: OkHttpClient = cliente) {
        runCatching { con.newCall(Request.Builder().url(server.url(ruta)).build()).execute().close() }
    }

    /** Cuántas veces «volvió» el servidor; en cada una, [alVolver] vuelve a pedir lo suyo, como las pantallas y las colas. */
    private fun contarVueltas(alVolver: () -> Unit): AtomicInteger = AtomicInteger().also { vueltas ->
        pantallas.launch(start = CoroutineStart.UNDISPATCHED) {
            m.isServerReachable.drop(1).collect { vivo -> if (vivo) { vueltas.incrementAndGet(); alVolver() } }
        }
    }

    @Test fun `D4 con unas rutas en 503 y otras en 200 no vuelve a pedir todo en ciclo`() {
        // La cuenta contesta bien, un poco después que el 503 de lo demás.
        rutas["/cuenta"] = MockResponse().setBody("{}").setHeadersDelay(30, TimeUnit.MILLISECONDS)
        val vueltas = contarVueltas {
            pantallas.launch { pedir("/capacidades") }
            pantallas.launch { pedir("/cuenta") }
        }
        pedir("/capacidades")
        pedir("/cuenta")
        Thread.sleep(3_000)
        assertTrue("volvió ${vueltas.get()} veces en 3 s, con ${server.requestCount} peticiones", vueltas.get() <= 1)
    }

    /** «Pedidos» abierto pregunta la salud en cada caída (`nadieContesta`), y la salud sana prende la bandera. */
    @Test fun `D4 con la salud sana y una ruta en 503 tampoco hay ciclo por preguntar si nadie contesta`() {
        rutas["/api/public/healthcheck"] = saludSana
        rutas["/saldo"] = MockResponse().setResponseCode(503).setHeadersDelay(30, TimeUnit.MILLISECONDS)
        val vueltas = contarVueltas { pantallas.launch { pedir("/saldo") } }
        pantallas.launch(start = CoroutineStart.UNDISPATCHED) {
            m.isServerReachable.collect { vivo -> if (!vivo) m.nadieContesta() }
        }
        pedir("/saldo")
        Thread.sleep(3_000)
        assertTrue("volvió ${vueltas.get()} veces en 3 s, con ${server.requestCount} peticiones", vueltas.get() <= 1)
    }

    /**
     * Auditoría r1 #1: con la llave vencida, el SERVIDOR contesta 401 y lo que falla es renovarla. Eso llega como [SesionSinRenovar], una
     * IOException, y apagaba la bandera como si nadie contestara; «Pedidos» preguntaba la salud, la prendía, y otra vez.
     */
    @Test fun `D4 con la sesion sin poder renovarse y la salud sana tampoco hay ciclo`() {
        for (motivo in listOf("servidor:503", "red:SocketTimeoutException")) {
            rutas["/api/public/healthcheck"] = saludSana
            rutas["/saldo"] = MockResponse().setResponseCode(401)
            val vencida = cliente.newBuilder().authenticator(object : okhttp3.Authenticator {
                override fun authenticate(route: okhttp3.Route?, response: okhttp3.Response): Request? {
                    response.body?.close()
                    throw SesionSinRenovar(motivo)
                }
            }).build()
            val vueltas = contarVueltas { pantallas.launch { pedir("/saldo", vencida) } }
            pantallas.launch(start = CoroutineStart.UNDISPATCHED) {
                m.isServerReachable.collect { vivo -> if (!vivo) m.nadieContesta() }
            }
            pedir("/saldo", vencida)
            Thread.sleep(3_000)
            assertTrue("$motivo: volvió ${vueltas.get()} veces en 3 s, con ${server.requestCount} peticiones", vueltas.get() <= 1)
            pantallas.coroutineContext.cancelChildren()
        }
    }

    // MARK: - Lo que no puede empeorar

    /**
     * Auditoría r1 #2: la salud que se pregunta sola al vencer la espera no decide «nadie contesta». Una base saturada la deja sin
     * respuesta mientras el SERVIDOR sí contesta, y con eso el efectivo se iba a la cola sin intentarlo.
     */
    @Test fun `D4 la salud que no alcanza a contestar al vencer la espera no dice que nadie contesta`() = runBlocking {
        rutas["/cuenta"] = MockResponse().setBody("{}")
        rutas["/api/public/healthcheck"] = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        pedir("/saldo")
        pedir("/cuenta")
        reloj += 8_000
        pedir("/saldo")
        withTimeout(5_000) { m.isServerReachable.first { !it } }
        delay(1_000)
        assertFalse(m.sinRespuesta.value)
        assertTrue("premisa: sí se preguntó", generateSequence { server.takeRequest(0, TimeUnit.SECONDS) }.any { it.path == "/api/public/healthcheck" })
    }

    /** Auditoría r2 #1: una consulta anterior se quedó sin respuesta. Sin preguntar, la caja seguía «Sin conexión» hasta el ping (10 s). */
    @Test fun `D4 al vencer la espera se pregunta la salud aunque la anterior se quedara sin respuesta`() = runBlocking {
        rutas["/cuenta"] = MockResponse().setBody("{}")
        rutas["/api/public/healthcheck"] = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        pedir("/saldo")
        pedir("/cuenta")
        m.elServidorContesta()
        assertTrue("premisa", m.sinRespuesta.value && m.isServerReachable.value)
        rutas["/api/public/healthcheck"] = saludSana
        reloj += 8_000
        pedir("/saldo")
        withTimeout(7_000) { m.isServerReachable.first { !it }; m.isServerReachable.first { it } }
        Unit
    }

    @Test fun `D4 un 5xx suelto la apaga y el siguiente 200 la prende al instante como antes`() {
        rutas["/cuenta"] = MockResponse().setBody("{}")
        pedir("/saldo")
        assertFalse("un 5xx la apaga", m.isServerReachable.value)
        pedir("/cuenta")
        assertTrue("el siguiente 200 la prende", m.isServerReachable.value)
    }

    /** `RendirseRapido` sólo se rinde con la bandera apagada: si nadie contesta, no se espera nada. */
    @Test fun `D4 recien vuelto el servidor, si nadie contesta se apaga al instante`() {
        rutas["/cuenta"] = MockResponse().setBody("{}")
        rutas["/efectivo"] = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        pedir("/saldo")
        pedir("/cuenta")
        assertTrue("premisa: volvió", m.isServerReachable.value)
        pedir("/efectivo")
        assertFalse(m.isServerReachable.value)
    }

    /** Con su base caída, el SERVIDOR contesta el ping (no la toca) y 5xx todo lo demás: el aviso «Sin conexión» se queda, como antes. */
    @Test fun `D4 si solo contesta el ping, el siguiente 5xx la apaga al instante`() {
        rutas["/api/v1"] = MockResponse().setResponseCode(404)
        pedir("/saldo")
        m.pingServer()
        assertTrue("premisa: el ping la prende", m.isServerReachable.value)
        pedir("/saldo")
        assertFalse(m.isServerReachable.value)
    }

    /**
     * Una cola cuyo envío recibió el 5xx espera el «volvió la red» para mandarlo otra vez («Pagar después» no tiene otro disparador en 15
     * min): al vencer la espera, la bandera se apaga, la salud sana la prende y la cola sale.
     */
    @Test fun `D4 la cola que recibio el 5xx aplazado si vuelve a salir`() = runBlocking {
        rutas["/cuenta"] = MockResponse().setBody("{}")
        rutas["/api/public/healthcheck"] = saludSana
        pedir("/saldo")
        pedir("/cuenta")
        var salidas = 0
        pantallas.launch(start = CoroutineStart.UNDISPATCHED) {
            PaymentSyncService.alReconectar(m.isServerReachable, esperaMs = 0) { salidas++; pedir("/cola") }
        }
        reloj += 8_000
        repeat(5) { pedir("/cola") } // cinco 5xx, una sola caída
        assertTrue("aplazada: sigue prendida", m.isServerReachable.value)
        assertEquals(0, salidas)
        rutas["/cola"] = MockResponse().setBody("{}")
        withTimeout(5_000) { while (salidas == 0) delay(10) }
        delay(300)
        assertEquals("una sola vuelta", 1, salidas)
        assertTrue(m.isServerReachable.value)
    }

    @Test fun `D4 si el servidor de verdad se cayo, al vencer la espera se queda apagada`() = runBlocking {
        rutas["/cuenta"] = MockResponse().setBody("{}")
        pedir("/saldo")
        pedir("/cuenta")
        rutas.clear()
        reloj += 8_000
        pedir("/cuenta")
        assertTrue("aplazada", m.isServerReachable.value)
        withTimeout(5_000) { m.isServerReachable.first { !it } }
        delay(500)
        assertFalse("la salud también está mal", m.isServerReachable.value)
        assertFalse("un 503 sí contestó", m.sinRespuesta.value)
    }

    /** La espera se mide desde que volvió: pasados los 10 s, un 5xx la apaga al instante. */
    @Test fun `D4 a los 10 s de haber vuelto un 5xx la apaga al instante`() {
        rutas["/cuenta"] = MockResponse().setBody("{}")
        pedir("/saldo")
        pedir("/cuenta")
        reloj += 10_000
        pedir("/saldo")
        assertFalse(m.isServerReachable.value)
    }
}
