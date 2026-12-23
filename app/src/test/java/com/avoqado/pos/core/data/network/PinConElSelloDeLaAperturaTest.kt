package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * hz:a3cf9914:D28: el PIN de una apertura sale con el sello de la sesión en que se abrió. Si entra otra persona entre el toque y
 * el envío del PIN, no sale ninguna petición: el PIN tecleado para la cajera de antes no autoriza nada con la sesión de otra.
 *
 * El repositorio es el de producción (el que usa Hilt), con su cliente apuntado al servidor de prueba; la sesión es un
 * `SecureStorage` falso cuya generación sube cuando entra otra persona.
 */
class PinConElSelloDeLaAperturaTest {

    private lateinit var server: MockWebServer
    private lateinit var secureStorage: SecureStorage

    /** La generación de la sesión; el access es de esa sesión. */
    @Volatile
    private var generacion = 7L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        secureStorage = mockk(relaxed = true)
        every { secureStorage.selloYAccess() } answers { generacion to "access-$generacion" }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** El repositorio de producción, con su cliente apuntado a [server] (misma reflexión que usa escritorio). */
    private fun repositorio(): PermissionOverrideRepository {
        val repo = PermissionOverrideRepository(secureStorage, TokenRefreshAuthenticator(secureStorage, RefrescoExclusivo()))
        val campo = PermissionOverrideRepository::class.java.getDeclaredField("client").apply { isAccessible = true }
        val original = campo.get(repo) as OkHttpClient
        campo.set(
            repo,
            original.newBuilder().addInterceptor { cadena ->
                val url = cadena.request().url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
                cadena.proceed(cadena.request().newBuilder().url(url).build())
            }.build(),
        )
        return repo
    }

    private fun concedido() = MockResponse().setResponseCode(201)
        .setBody("""{"success":true,"data":{"token":"tok-1","authorizedBy":{"id":"sv-9","name":"Daniel"}}}""")

    @Test
    fun `si entra otra persona justo antes de mandar el PIN no sale ninguna peticion`() {
        server.enqueue(concedido())
        val repo = repositorio()
        generacion = 8L

        val resultado = runBlocking { repo.requestToken("v1", "1234", "customers:create", selloEsperado = 7L) }

        assertEquals(OverrideResult.Failed("La sesión cambió"), resultado)
        assertEquals("ninguna petición", 0, server.requestCount)
    }

    @Test
    fun `con el mismo sello el PIN sale una vez con el access de esa sesion`() {
        server.enqueue(concedido())

        val resultado = runBlocking { repositorio().requestToken("v1", "1234", "customers:create", selloEsperado = 7L) }

        assertEquals(OverrideResult.Granted("tok-1", "Daniel", "sv-9"), resultado)
        assertEquals(1, server.requestCount)
        assertEquals("Bearer access-7", server.takeRequest().getHeader("Authorization"))
    }
}
