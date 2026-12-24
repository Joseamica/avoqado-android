package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.monitor
import com.avoqado.pos.giftcards.data.GiftCardsRepository
import com.avoqado.pos.giftcards.data.PruebaDeTarjeta
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.payment.data.OrderRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * hz:2ff61ccf:D6: la app cancela una consulta que ya no necesita (teclear otra vez en «Buscar folio o nombre», quitar el premio, salir de
 * tarjetas de regalo). Si llevaba plazo total, eso apagaba la conexión de toda la caja y las pantallas volvían a pedir lo suyo. Con los
 * repositorios de verdad, el monitor de verdad y un servidor que no contesta.
 */
class CancelarNoEsCaidaTest {
    /** Lo que contesta el servidor a todo; de entrada, nada. */
    @Volatile private var respuesta: MockResponse = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
    private val server = MockWebServer().also {
        it.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = respuesta
        }
        it.start()
    }
    private val m = monitor(server)
    private val cliente = OkHttpClient.Builder().addInterceptor(ConnectivityInterceptor(m)).build()
    private val sesion = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "v"
        every { accessToken } returns "t"
    }
    private val ventas = OrderRepository(sesion, cliente).also { it.baseUrl = server.url("/api/v1").toString() }

    @Before fun apuntar() {
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString())
    }

    @After fun cerrar() {
        System.clearProperty("avoqado.test.baseUrl")
        runCatching { server.shutdown() }
    }

    private fun folios(con: OkHttpClient = cliente) = OnlineOrdersRepository(sesion, con, mockk(relaxed = true))
    private suspend fun OnlineOrdersRepository.buscar() = porPagar(conLatido = false, seccion = "alLlegar", q = "ana")

    /** Manda [consulta], espera a que le llegue al servidor (y [aMediasMs] más), la cancela y espera a que pase por el interceptor. */
    private fun cancelar(aMediasMs: Long = 0, consulta: suspend () -> Unit) = runBlocking {
        val trabajo = launch(Dispatchers.IO) { consulta() }
        assertNotNull("premisa: le llegó al servidor", server.takeRequest(5, TimeUnit.SECONDS))
        delay(aMediasMs)
        trabajo.cancelAndJoin()
        esperarAQueOkHttpTermine()
    }

    /** La corrutina se suelta al instante; la llamada termina después, en su hilo. Los clientes derivados comparten el `dispatcher`. */
    private suspend fun esperarAQueOkHttpTermine() = withTimeout(5_000) {
        while (cliente.dispatcher.runningCallsCount() > 0) delay(10)
    }

    @Test fun `D6 cancelar la busqueda de folios no dice que el servidor se cayo`() {
        cancelar { folios().buscar() }
        assertTrue(m.isServerReachable.value)
    }

    /** Con el registro de red de debug, el cuerpo se lee dentro de la cadena: cortarlo a la mitad también llega al interceptor. */
    @Test fun `D6 cancelarla a media respuesta tampoco`() {
        respuesta = MockResponse().setBody("x".repeat(400)).throttleBody(1, 100, TimeUnit.MILLISECONDS)
        val conRegistro = cliente.newBuilder().addInterceptor(HttpLoggingInterceptor { }.setLevel(HttpLoggingInterceptor.Level.BODY)).build()
        cancelar(aMediasMs = 300) { folios(conRegistro).buscar() }
        assertTrue(m.isServerReachable.value)
    }

    @Test fun `D6 cancelar la cotizacion del premio combo no dice que el servidor se cayo`() {
        cancelar { ventas.cotizarCombo("v", "{}") }
        assertTrue(m.isServerReachable.value)
    }

    @Test fun `D6 salir de tarjetas de regalo a media consulta no dice que el servidor se cayo`() {
        cancelar { GiftCardsRepository(cliente, sesion).consultar("v", PruebaDeTarjeta.Codigo("ABCD1234")) }
        assertTrue(m.isServerReachable.value)
    }

    @Test fun `D6 soltar la consulta del saldo tras la tarjeta no dice que el servidor se cayo`() {
        ventas.plazoTotalDelSaldoMs = 20_000 // con sus 2 s, una máquina atorada lo dejaba vencer antes de soltarla
        cancelar { ventas.saldoDeLaOrden("o") }
        assertTrue(m.isServerReachable.value)
    }

    // MARK: - Lo que no puede cambiar: si nadie contesta, «Sin conexión» sale al momento

    @Test fun `D6 una busqueda de folios que vence su plazo total si apaga la conexion`() {
        val repo = folios().also { it.plazoTotalDeFoliosMs = 300 }
        runBlocking {
            assertTrue(repo.buscar().isFailure)
            esperarAQueOkHttpTermine()
        }
        assertFalse(m.isServerReachable.value)
    }

    /** `cotizarCombo` lleva 8 s en la llamada y otros 8 s en la corrutina de quien la pide: gane el que gane, nadie contestó. */
    @Test fun `D6 una cotizacion que vence en la corrutina si apaga la conexion`() {
        runBlocking {
            assertNull(withTimeoutOrNull(300) { ventas.cotizarCombo("v", "{}") })
            esperarAQueOkHttpTermine()
        }
        assertFalse(m.isServerReachable.value)
    }

    @Test fun `D6 un cobro que vence su plazo total si apaga la conexion`() {
        val dinero = cliente.newBuilder().callTimeout(300, TimeUnit.MILLISECONDS).build()
        val cobro = Request.Builder().url(server.url("/pay")).post("{}".toRequestBody()).build()
        assertThrows(IOException::class.java) { dinero.newCall(cobro).execute() }
        assertFalse(m.isServerReachable.value)
    }
}
