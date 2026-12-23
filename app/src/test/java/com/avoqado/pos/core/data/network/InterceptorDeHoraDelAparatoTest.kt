package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.di.NetworkModule
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import javax.inject.Provider

/**
 * `x-device-time` (hz:nube0000:na45839e): el SERVIDOR le resta la hora del toque (`createdAtLocal`, del mismo reloj) y sabe cuánto esperó
 * lo que se hizo sin internet. Si la cabecera trajera la hora en que se armó la petición, y no la del envío, contaría de menos.
 */
class InterceptorDeHoraDelAparatoTest {

    @Volatile private var ahora = 1_000L

    /** Entre un envío y el siguiente pasa un segundo en el reloj del aparato. */
    private val server = MockWebServer().apply {
        dispatcher = object : QueueDispatcher() {
            override fun dispatch(request: RecordedRequest) = super.dispatch(request).also { ahora += 1_000 }
        }
    }
    private val cliente = OkHttpClient.Builder()
        .addNetworkInterceptor(InterceptorDeHoraDelAparato { ahora })
        .authenticator { _, respuesta -> respuesta.request.newBuilder().header("Authorization", "Bearer nuevo").build() }
        .build()

    @After fun apagar() = server.shutdown()

    private fun peticion() = Request.Builder().url(server.url("/"))

    @Test fun `P1 dice la hora del envio, no la de cuando se armo, y reemplaza la que ya viniera`() {
        server.enqueue(MockResponse())
        val enLaFila = cliente.newCall(peticion().header("x-device-time", "7").build())
        ahora = 9_000

        enLaFila.execute().close()

        assertEquals(listOf("9000"), server.takeRequest().headers.values("x-device-time"))
    }

    @Test fun `P1 cada reenvio lleva su propia hora - conexion caida, sesion renovada y redireccion`() {
        server.enqueue(MockResponse()) // deja una conexión abierta…
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) // …que se cae al usarla otra vez
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/otra"))
        server.enqueue(MockResponse())

        repeat(2) { cliente.newCall(peticion().build()).execute().close() }

        assertEquals(listOf("1000", "2000", "3000", "4000", "5000"), List(5) { server.takeRequest().getHeader("x-device-time") })
    }

    /** El de verdad, con su reloj: si se quita de `NetworkModule`, tampoco la mandan los que nacen de él con `newBuilder()`. */
    @Test fun `P1 el cliente principal y los que nacen de el mandan la hora del aparato`() {
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.selloYAccess() } returns (1L to "access")
        val principal = NetworkModule.provideOkHttpClient(
            authInterceptor = AuthInterceptor(storage),
            deviceHeadersInterceptor = DeviceHeadersInterceptor(Provider { error("aquí no hace falta la cola") }, mockk()),
            tokenRefreshAuthenticator = mockk(relaxed = true),
            errorNotifier = mockk(relaxed = true),
            connectivityMonitor = mockk(relaxed = true),
            managerOverrideCoordinator = mockk(relaxed = true),
            secureStorage = storage,
            fotosDeMesas = mockk(relaxed = true),
        )

        for (cliente in listOf(principal, principal.newBuilder().callTimeout(8, TimeUnit.SECONDS).build())) {
            server.enqueue(MockResponse())
            val antes = System.currentTimeMillis()
            cliente.newCall(peticion().build()).execute().close()
            val despues = System.currentTimeMillis()

            val hora = server.takeRequest().getHeader("x-device-time")?.toLongOrNull()
            assertTrue("mandó $hora", hora != null && hora in antes..despues)
        }
    }
}
