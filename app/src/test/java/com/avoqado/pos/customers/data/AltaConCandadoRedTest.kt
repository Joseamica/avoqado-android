package com.avoqado.pos.customers.data

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.customers.data.model.CreateCustomerRequest
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:a3cf9914:D28: «Guardar» de un «Crear cliente» con candado, con el repositorio de producción y los interceptores reales
 * (`AuthInterceptor` y `ForbiddenInterceptor`) sobre un servidor de prueba. Con candado el teclado es SÓLO de la apertura: el
 * interceptor nunca abre el suyo (cero `awaitToken`), y el 403 lo clasifica el repositorio.
 */
class AltaConCandadoRedTest {
    @get:Rule val main = MainDispatcherRule()

    private lateinit var server: MockWebServer
    private lateinit var repo: CustomersRepository
    private val storage = mockk<SecureStorage>(relaxed = true).conUnaSolaSesion()
    private val avisos = ErrorNotifier()

    /** La generación de la sesión; el access es de esa sesión. */
    @Volatile
    private var generacion = 7L

    /** El teclado del interceptor cuenta cuántas veces se le pidió; el de la apertura contesta los tokens en orden. */
    private class CoordinadorQueCuenta : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        @Volatile
        var esperas = 0
        val tokens = ArrayDeque<String>()

        override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? {
            esperas++
            return null
        }

        override suspend fun autorizarApertura(permission: String, contexto: String?, sello: Long, sigue: () -> Boolean): String? =
            tokens.removeFirst()
    }

    private val coordinador = CoordinadorQueCuenta()
    private val conCandado = AutorizacionDeApertura("customers:create", sello = 7L, token = "tok-1", atNanos = 0L)
    private val pedido = CreateCustomerRequest(firstName = "Ana", phone = "+525511112222")

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        every { storage.venueId } returns "venue-1"
        every { storage.generacion } answers { generacion }
        every { storage.selloYAccess() } answers { generacion to "access-$generacion" }
        val cliente = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(storage))
            .addInterceptor(ForbiddenInterceptor(avisos, coordinador) { it == generacion })
            .build()
        repo = CustomersRepository(storage, cliente)
        repo.baseUrl = server.url("/api/v1").toString().trimEnd('/')
    }

    @After fun tearDown() = server.shutdown()

    private fun prohibido(cuerpo: String) = MockResponse().setResponseCode(403).setBody(cuerpo)

    private fun creada(id: String) =
        MockResponse().setResponseCode(201).setBody("""{"customer":{"id":"$id","firstName":"Ana","phone":"+525511112222"}}""")

    private val renovable =
        """{"error":"Forbidden","message":"Permission 'customers:create' required","required":"customers:create","userRole":"WAITER","overridable":true}"""

    private fun vm() = CustomersViewModel(
        repo, mockk(relaxed = true), coordinador,
        mockk<TpvSettingsRepository>(relaxed = true) { every { managerPinOverrideEnabled } returns MutableStateFlow(true) }, storage,
    )

    /** «Guardar» y espera su desenlace (el POST corre en el hilo de red). */
    private fun guardarYEsperar(v: CustomersViewModel): CustomersViewModel.AltaTerminada = runBlocking {
        val n = v.createCustomer("Ana", null, "+525511112222", null)
        withTimeout(5_000) {
            val t = v.altaTerminada.first { it?.numero == n }!!
            v.isSaving.first { !it }
            t
        }
    }

    private fun siguiente(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!

    @Test
    fun `cerrar A y abrir B con el mismo ViewModel - cada peticion lleva solo su token`() {
        server.enqueue(creada("a"))
        server.enqueue(creada("b"))
        server.enqueue(creada("c"))
        coordinador.tokens += listOf("tok-A", "tok-B")
        val v = vm()

        v.abrirAltaConPin {}
        assertEquals("a", guardarYEsperar(v).cliente?.id)
        v.cerrarAlta()
        v.abrirAltaConPin {}
        assertEquals("b", guardarYEsperar(v).cliente?.id)
        v.cerrarAlta()
        // «Crear» sin candado (con el permiso): cerrarAlta() y el formulario de siempre.
        v.cerrarAlta()
        assertEquals("c", guardarYEsperar(v).cliente?.id)

        val a = siguiente()
        val b = siguiente()
        val c = siguiente()
        assertEquals("tok-A", a.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertEquals("tok-B", b.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertNull(c.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertEquals("1", a.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertEquals("1", b.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertNull(c.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertEquals("Bearer access-7", a.getHeader("Authorization"))
        assertEquals(3, server.requestCount)
        assertEquals(0, coordinador.esperas)
    }

    @Test
    fun `con candado sale con LOCAL_ERROR, su sello y el token`() = runBlocking {
        server.enqueue(creada("a"))
        assertEquals("a", repo.createCustomer(pedido, conCandado).getOrNull()?.id)
        val req = siguiente()
        assertEquals("1", req.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertEquals("tok-1", req.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertEquals("salio con la sesion de su sello", "Bearer access-7", req.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `con candado, un 403 overridable de customers-create da AltaPinOtraVez`() = runBlocking {
        server.enqueue(prohibido(renovable))
        val r = repo.createCustomer(pedido, conCandado)
        assertSame(AltaPinOtraVez, r.exceptionOrNull())
        assertEquals("el interceptor no abre su teclado", 0, coordinador.esperas)
        assertEquals(1, server.requestCount)
        assertNull("sin aviso global", avisos.forbiddenError.value)
    }

    @Test
    fun `con candado, un 403 de plan (featureCode) da el error con el texto del SERVIDOR`() = runBlocking {
        server.enqueue(
            prohibido(
                """{"error":"Feature not available","message":"This venue does not have access to the CUSTOMERS feature. Please subscribe to enable this feature.","featureCode":"CUSTOMERS","subscriptionRequired":true}""",
            ),
        )
        val r = repo.createCustomer(pedido, conCandado)
        assertFalse(r.exceptionOrNull() is AltaPinOtraVez)
        assertEquals(
            "This venue does not have access to the CUSTOMERS feature. Please subscribe to enable this feature.",
            r.exceptionOrNull()?.message,
        )
        assertEquals(0, coordinador.esperas)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `con candado, un 403 de acceso o de otro permiso da el error con el texto del SERVIDOR`() = runBlocking {
        server.enqueue(prohibido("""{"error":"Forbidden","message":"No tienes acceso a esta sucursal"}"""))
        server.enqueue(
            prohibido(
                """{"error":"Forbidden","message":"Permission 'customers:read' required","required":"customers:read","overridable":true}""",
            ),
        )
        assertEquals("No tienes acceso a esta sucursal", repo.createCustomer(pedido, conCandado).exceptionOrNull()?.message)
        assertEquals(
            "No tienes permiso para hacer esto. Pídele a un administrador que te active «ver los clientes».",
            repo.createCustomer(pedido, conCandado).exceptionOrNull()?.message,
        )
        assertEquals(0, coordinador.esperas)
        assertEquals(2, server.requestCount)
        assertNull("sin aviso global", avisos.forbiddenError.value)
    }

    /** Control: quien crea sin candado sigue el camino de siempre (el interceptor abre su teclado; el formulario, su rojo). */
    @Test
    fun `sin candado, un 403 es No se pudo crear el cliente por el camino de siempre`() {
        server.enqueue(prohibido(renovable))
        val t = guardarYEsperar(vm())
        assertEquals(
            "el rojo del formulario dice qué falta",
            "No tienes permiso para hacer esto. Pídele a un administrador que te active «dar de alta un cliente».", t.error,
        )
        assertFalse(t.sinAutorizar)
        assertEquals("el interceptor pide su PIN como hoy", 1, coordinador.esperas)
        val req = siguiente()
        assertNull(req.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertNull(req.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `si entra otra persona justo antes de Guardar no sale ninguna peticion`() = runBlocking {
        generacion = 8L
        assertTrue(repo.createCustomer(pedido, conCandado).isFailure)
        assertEquals(0, server.requestCount)
        assertEquals(0, coordinador.esperas)
    }
}
