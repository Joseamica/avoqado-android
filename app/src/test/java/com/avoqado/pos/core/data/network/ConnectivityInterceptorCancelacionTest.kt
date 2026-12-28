package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.util.ConnectivityMonitor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ConnectivityInterceptorCancelacionTest {
    private val monitor = mockk<ConnectivityMonitor>(relaxed = true)
    private val server = MockWebServer()

    @Before fun arrancar() = server.start()
    @After fun apagar() { runCatching { server.shutdown() } }

    private fun cliente(ajustar: OkHttpClient.Builder.() -> Unit = {}) = OkHttpClient.Builder()
        .addInterceptor(ConnectivityInterceptor(monitor)).apply(ajustar).build()
    private fun peticion() = Request.Builder().url(server.url("/x")).build()

    @Test fun `cancelar la peticion no dice que el servidor se cayo`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val llamada = cliente().newCall(peticion())
        thread { Thread.sleep(200); llamada.cancel() }
        assertThrows(IOException::class.java) { llamada.execute() }
        verify(exactly = 0) { monitor.reportServerError() }
    }

    @Test fun `un plazo total vencido si cuenta como servidor caido`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val llamada = cliente { callTimeout(300, TimeUnit.MILLISECONDS) }.newCall(peticion())
        assertThrows(IOException::class.java) { llamada.execute() }
        verify(exactly = 1) { monitor.reportServerError() }
    }

    @Test fun `una sesion sin renovar cuenta aunque se haya cerrado la pantalla`() {
        val llamada = mockk<okhttp3.Call> { every { isCanceled() } returns true; every { timeout() } returns okio.Timeout() }
        val cadena = mockk<okhttp3.Interceptor.Chain> {
            every { call() } returns llamada
            every { request() } returns peticion()
            every { proceed(any()) } throws SesionSinRenovar("503")
        }
        assertThrows(IOException::class.java) { ConnectivityInterceptor(monitor).intercept(cadena) }
        verify(exactly = 1) { monitor.reportServerError() }
    }

    @Test fun `una falla de red real cuenta como servidor caido`() {
        val url = server.url("/x")
        server.shutdown()
        val llamada = cliente().newCall(Request.Builder().url(url).build())
        assertThrows(IOException::class.java) { llamada.execute() }
        verify(exactly = 1) { monitor.reportServerError() }
    }

    // ── hz:83064746:D4: una entrega de paquete que SIEMPRE da 500 dejaba a toda la caja «Sin conexión», con el efectivo sin subir. ──

    private fun contesta(codigo: Int, deUnaCola: Boolean) {
        server.enqueue(MockResponse().setResponseCode(codigo))
        val p = peticion().newBuilder().apply { if (deUnaCola) tag(ColaConReloj::class.java, ColaConReloj) }.build()
        cliente().newCall(p).execute().close()
    }

    @Test fun `D4 el 500 de una cola con reloj propio no apaga a toda la caja si el servidor esta sano`() {
        io.mockk.coEvery { monitor.elServidorContestaEn(any(), any(), prenderLaBandera = false) } returns true
        contesta(500, deUnaCola = true)
        verify(exactly = 0) { monitor.reportServerError() }
    }

    /** hz:9934d7f6:D2 (Codex r4): CAJERA tocó «Reintentar» y ya tiene la lista; la búsqueda vieja, que esperaba a la salud, le cerraba el selector. */
    @Test fun `D2 el 500 de una peticion que la app cancelo mientras esperaba a la salud no dice nada del servidor`() {
        server.enqueue(MockResponse().setResponseCode(500))
        val llamada = cliente().newCall(peticion().newBuilder().tag(ColaConReloj::class.java, ColaConReloj).build())
        io.mockk.coEvery { monitor.elServidorContestaEn(any(), any(), prenderLaBandera = false) } answers { llamada.cancel(); false }
        runCatching { llamada.execute().close() }
        verify(exactly = 0) { monitor.reportServerError() }
    }

    /** Codex r1 #2: con la base del SERVIDOR caída ese 500 sí es de todos; ignorarlo gastaba intentos del efectivo en cola. */
    @Test fun `D4 el 500 de esa cola con el servidor enfermo si apaga la bandera`() {
        io.mockk.coEvery { monitor.elServidorContestaEn(any(), any(), any()) } returns false
        contesta(500, deUnaCola = true)
        verify(exactly = 1) { monitor.reportServerError() }
    }

    @Test fun `D4 un 503 de esa cola y un 500 de cualquier otra peticion si cuentan`() {
        contesta(503, deUnaCola = true)
        verify(exactly = 1) { monitor.reportServerError() }
        contesta(500, deUnaCola = false)
        verify(exactly = 2) { monitor.reportServerError() }
    }
}
