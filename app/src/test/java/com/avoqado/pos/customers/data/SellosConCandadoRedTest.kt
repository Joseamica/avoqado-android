package com.avoqado.pos.customers.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * hz:a3cf9914:D28: «Guardar» de un «Ajustar sellos» con candado, con el repositorio de producción y los interceptores reales
 * (`AuthInterceptor` y `ForbiddenInterceptor`) sobre un servidor de prueba. Con candado el teclado es SÓLO de la apertura: el
 * interceptor nunca abre el suyo (cero `awaitToken`), y el 403 lo clasifica el repositorio.
 */
class SellosConCandadoRedTest {
    private lateinit var server: MockWebServer
    private lateinit var repo: SellosRepository
    private val storage = mockk<SecureStorage>(relaxed = true).conUnaSolaSesion()
    private val avisos = ErrorNotifier()
    private val vista = TarjetaDeSellos(3, 8, "Cafe", 0, "card-1", 4, true)

    /** La generación de la sesión; el access es de esa sesión. */
    @Volatile
    private var generacion = 7L

    /** El teclado del interceptor: cuenta cuántas veces se le pidió. */
    private class CoordinadorQueCuenta : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        @Volatile
        var esperas = 0

        override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? {
            esperas++
            return null
        }
    }

    private val coordinador = CoordinadorQueCuenta()
    private val conCandado = AutorizacionDeApertura("loyalty:adjust", sello = 7L, token = "tok-1", atNanos = 0L)

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        every { storage.venueId } returns "venue-1"
        every { storage.generacion } answers { generacion }
        every { storage.selloYAccess() } answers { generacion to "access-$generacion" }
        val cliente = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(storage))
            .addInterceptor(ForbiddenInterceptor(avisos, coordinador) { it == generacion })
            .build()
        repo = SellosRepository(storage, cliente)
        repo.baseUrl = server.url("/api/v1").toString().trimEnd('/')
    }

    @After fun tearDown() = server.shutdown()

    private fun prohibido(cuerpo: String) = MockResponse().setResponseCode(403).setBody(cuerpo)

    private val renovable =
        """{"error":"Forbidden","message":"Permission 'loyalty:adjust' required","required":"loyalty:adjust","userRole":"WAITER","overridable":true}"""

    @Test
    fun `con candado sale con LOCAL_ERROR, su sello y el token`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"to":5,"completed":false}"""))
        assertEquals(ResultadoDeAjuste.Hecho(5, false), repo.ajustar("c1", 5, "Migracion de sellos", vista, conCandado))
        val req = server.takeRequest()
        assertEquals("1", req.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertEquals("tok-1", req.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertEquals("salio con la sesion de su sello", "Bearer access-7", req.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `con candado, un 403 overridable de loyalty-adjust da PinOtraVez`() = runBlocking {
        server.enqueue(prohibido(renovable))
        assertEquals(ResultadoDeAjuste.PinOtraVez, repo.ajustar("c1", 5, "Migracion de sellos", vista, conCandado))
        assertEquals("el interceptor no abre su teclado", 0, coordinador.esperas)
        assertEquals(1, server.requestCount)
        assertNull("sin aviso global", avisos.forbiddenError.value)
    }

    @Test
    fun `con candado, un 403 de plan (featureCode LOYALTY_PROGRAM) da Error con el texto del SERVIDOR`() = runBlocking {
        server.enqueue(
            prohibido(
                """{"error":"Feature not available","message":"This venue does not have access to the LOYALTY_PROGRAM feature. Please subscribe to enable this feature.","featureCode":"LOYALTY_PROGRAM","subscriptionRequired":true}""",
            ),
        )
        assertEquals(
            ResultadoDeAjuste.Error("This venue does not have access to the LOYALTY_PROGRAM feature. Please subscribe to enable this feature."),
            repo.ajustar("c1", 5, "Migracion de sellos", vista, conCandado),
        )
        assertEquals(0, coordinador.esperas)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `con candado, un 403 de acceso o de otro permiso da Error con el texto del SERVIDOR`() = runBlocking {
        server.enqueue(prohibido("""{"error":"Forbidden","message":"No tienes acceso a esta sucursal"}"""))
        server.enqueue(
            prohibido(
                """{"error":"Forbidden","message":"Permission 'loyalty:read' required","required":"loyalty:read","overridable":true}""",
            ),
        )
        assertEquals(
            ResultadoDeAjuste.Error("No tienes acceso a esta sucursal"),
            repo.ajustar("c1", 5, "Migracion de sellos", vista, conCandado),
        )
        assertEquals(
            ResultadoDeAjuste.Error("No tienes permiso para hacer esto. Pídele a un administrador que te active «ver los puntos del cliente»."),
            repo.ajustar("c1", 5, "Migracion de sellos", vista, conCandado),
        )
        assertEquals(0, coordinador.esperas)
        assertEquals(2, server.requestCount)
        assertNull("sin aviso global", avisos.forbiddenError.value)
    }

    /** Control: quien manda sin candado sigue el camino de siempre (el interceptor abre su teclado). */
    @Test
    fun `sin candado un 403 overridable sigue el camino de siempre`() = runBlocking {
        server.enqueue(prohibido(renovable))
        assertEquals(
            ResultadoDeAjuste.Error("No se pudieron ajustar los sellos"),
            repo.ajustar("c1", 5, "Migracion de sellos", vista),
        )
        assertEquals("el interceptor pide su PIN como hoy", 1, coordinador.esperas)
        val req = server.takeRequest()
        assertNull(req.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertNull(req.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertEquals(1, server.requestCount)
    }

    /** C6: lo que pasó es que cambió la persona, no que falte internet: «Se necesita autorización», no «Sin conexión». */
    @Test
    fun `si entra otra persona justo antes de Guardar no sale ninguna peticion y da SinAutorizar, no SinRed`() = runBlocking {
        generacion = 8L
        assertEquals(ResultadoDeAjuste.SinAutorizar, repo.ajustar("c1", 5, "Migracion de sellos", vista, conCandado))
        assertEquals(0, server.requestCount)
        assertEquals(0, coordinador.esperas)
    }
}
