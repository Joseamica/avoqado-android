package com.avoqado.pos.customers.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.customers.data.model.CreateCustomerRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.Collections

/**
 * hz:95925cb6:D3: «Crear cliente» nunca dice que falló si el SERVIDOR sí lo guardó. Un SERVIDOR de prueba con las dos reglas del
 * real: teléfono único por negocio, y la misma `Idempotency-Key` contesta lo que ya hizo (antes de mirar el PIN). Puede guardar y
 * perder la respuesta.
 */
class AltaSinRespuestaTest {
    private lateinit var server: MockWebServer
    private lateinit var repo: CustomersRepository
    private val storage = mockk<SecureStorage>(relaxed = true).conUnaSolaSesion()
    @Volatile private var generacion = 7L

    /** Teclados de PIN que abrió el interceptor (sin candado y sin el permiso), y si el SERVIDOR pide PIN. */
    private var teclados = 0
    private var pidePin = false

    /** teléfono → cliente guardado, y llave → lo que se contestó con ella. */
    private val guardados = Collections.synchronizedMap(LinkedHashMap<String, String>())
    private val porLlave = Collections.synchronizedMap(HashMap<String, String>())
    private val altas = Collections.synchronizedList(mutableListOf<RecordedRequest>())

    /** Lo que le pasa a cada petición, en orden; después de la última, el SERVIDOR contesta bien. */
    private val suerte = ArrayDeque<Suerte>()
    private enum class Suerte { NO_LLEGA, SE_PIERDE, F403, E500, E502, E503, E504, ILEGIBLE, EN_CURSO, E429 }

    private val pedido = CreateCustomerRequest(firstName = "Ana", lastName = "López", phone = "5511112222")

    private val corte = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private fun atender(r: RecordedRequest): MockResponse {
        altas += r
        val cuerpo = r.body.readUtf8()
        val telefono = Regex("\"phone\":\"([^\"]+)\"").find(cuerpo)!!.groupValues[1]
        val llave = r.getHeader("Idempotency-Key")!!
        val sinPin = pidePin && llave !in porLlave && r.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) == null
        val s = if (sinPin) null else suerte.removeFirstOrNull() // la suerte es del envío que el SERVIDOR acepta
        when (s) {
            Suerte.NO_LLEGA -> return corte
            Suerte.F403 -> return MockResponse().setResponseCode(403).setBody("<html>Access denied</html>")
            Suerte.E429 -> return MockResponse().setResponseCode(429).setBody("""{"message":"Demasiados intentos"}""")
            Suerte.EN_CURSO -> return MockResponse().setResponseCode(409)
                .setBody("""{"error":"IDEMPOTENCY_IN_FLIGHT","message":"La operación está en curso."}""")
            else -> Unit
        }
        if (sinPin) {
            return MockResponse().setResponseCode(403)
                .setBody("""{"error":"Forbidden","message":"Permission 'customers:create' required","required":"customers:create","overridable":true}""")
        }
        val respuesta = porLlave[llave] ?: run {
            if (telefono in guardados) {
                return MockResponse().setResponseCode(400)
                    .setBody("""{"status":"fail","message":"Ya existe un cliente con el teléfono $telefono en este negocio"}""")
            }
            val c = """{"customer":{"id":"c${guardados.size + 1}","firstName":"Ana","phone":"$telefono"}}"""
            guardados[telefono] = c
            porLlave[llave] = c
            c
        }
        return when (s) {
            Suerte.SE_PIERDE -> corte
            Suerte.ILEGIBLE -> MockResponse().setResponseCode(201).setBody("""{"customer":""")
            Suerte.E500, Suerte.E502, Suerte.E503, Suerte.E504 ->
                MockResponse().setResponseCode(s.name.drop(1).toInt()).setBody("<html>Gateway</html>")
            else -> MockResponse().setResponseCode(201).setBody(respuesta)
        }
    }

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = atender(request)
        }
        // 127.0.0.1 literal: «localhost» tiene dos direcciones en GitHub y, tras un corte, el segundo envío se iba a la otra.
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        every { storage.venueId } returns "venue-1"
        every { storage.generacion } answers { generacion }
        every { storage.selloYAccess() } answers { generacion to "access-$generacion" }
        val coordinador = object : ManagerOverrideCoordinator(mockk(relaxed = true)) {
            override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean) = "tok-${++teclados}"
        }
        val cliente = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(storage))
            .addInterceptor(ForbiddenInterceptor(ErrorNotifier(), coordinador) { true })
            .retryOnConnectionFailure(false) // cada envío de la prueba es uno
            .build()
        repo = CustomersRepository(storage, cliente)
        repo.baseUrl = server.url("/api/v1").newBuilder().host("127.0.0.1").build().toString().trimEnd('/')
    }

    @After fun tearDown() = server.shutdown()

    private fun llaves() = altas.map { it.getHeader("Idempotency-Key") }

    @Test fun `se guardo y se perdio la respuesta - sigue con el cliente, sin decir que fallo`() = runTest {
        for (s in listOf(Suerte.SE_PIERDE, Suerte.E500, Suerte.E502, Suerte.E503, Suerte.E504, Suerte.ILEGIBLE)) {
            guardados.clear(); porLlave.clear(); altas.clear(); suerte += s
            assertEquals("$s", "c1", repo.createCustomer(pedido).getOrNull()?.id)
            assertEquals("$s: un solo cliente", 1, guardados.size)
            assertEquals("$s: la repetición lleva la misma llave", 1, llaves().toSet().size)
            assertEquals("$s", 2, altas.size)
        }
    }

    @Test fun `no llego la primera vez - la repeticion crea uno solo`() = runTest {
        suerte += Suerte.NO_LLEGA
        assertEquals("c1", repo.createCustomer(pedido).getOrNull()?.id)
        assertEquals(1, guardados.size)
    }

    @Test fun `sigue sin respuesta - no se pudo confirmar, y el siguiente Guardar lo encuentra`() = runTest {
        suerte += listOf(Suerte.SE_PIERDE, Suerte.SE_PIERDE)
        assertSame(AltaSinConfirmar, repo.createCustomer(pedido).exceptionOrNull())

        assertEquals("c1", repo.createCustomer(pedido).getOrNull()?.id)
        assertEquals(1, guardados.size)
        assertEquals("la llave se quedó para el segundo toque", 1, llaves().toSet().size)
    }

    @Test fun `lo que no contesta la llave no resuelve la duda`() = runTest {
        for (s in listOf(Suerte.EN_CURSO, Suerte.E429, Suerte.F403)) {
            guardados.clear(); porLlave.clear(); altas.clear(); suerte += listOf(Suerte.SE_PIERDE, s)
            assertSame("$s", AltaSinConfirmar, repo.createCustomer(pedido).exceptionOrNull())
            assertEquals("c1", repo.createCustomer(pedido).getOrNull()?.id)
        }
    }

    @Test fun `contestada una vez, la llave ya no se usa`() = runTest {
        repo.createCustomer(pedido)
        val r = repo.createCustomer(pedido)
        assertEquals("Ya existe un cliente con el teléfono 5511112222 en este negocio", r.exceptionOrNull()?.message)
        assertNotEquals(llaves()[0], llaves()[1])
    }

    @Test fun `en duda y con otros datos, es otra alta - el SERVIDOR dice que ya existe`() = runTest {
        suerte += listOf(Suerte.SE_PIERDE, Suerte.SE_PIERDE)
        repo.createCustomer(pedido)
        val r = repo.createCustomer(pedido.copy(firstName = "Ana María"))
        assertEquals("Ya existe un cliente con el teléfono 5511112222 en este negocio", r.exceptionOrNull()?.message)
        assertEquals(1, guardados.size)
    }

    @Test fun `sin salir a la red dice Sin conexion`() = runTest {
        repo.baseUrl = "http://no-existe.invalid/api/v1"
        assertEquals("Sin conexión: para crear al cliente necesitas internet.", repo.createCustomer(pedido).exceptionOrNull()?.message)
        assertTrue(altas.isEmpty())
    }

    @Test fun `en duda y luego sin red sigue siendo duda`() = runTest {
        suerte += listOf(Suerte.SE_PIERDE, Suerte.SE_PIERDE)
        repo.createCustomer(pedido)
        server.shutdown()
        assertSame(AltaSinConfirmar, repo.createCustomer(pedido).exceptionOrNull())
    }

    @Test fun `con candado, la repeticion va con el mismo PIN y la misma sesion`() = runTest {
        suerte += Suerte.SE_PIERDE
        val r = repo.createCustomer(pedido, AutorizacionDeApertura("customers:create", sello = 7L, token = "tok-1", atNanos = 0L))
        assertEquals("c1", r.getOrNull()?.id)
        assertEquals(listOf("tok-1", "tok-1"), altas.map { it.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) })
        assertEquals(listOf("Bearer access-7", "Bearer access-7"), altas.map { it.getHeader("Authorization") })
    }

    @Test fun `sin candado y con PIN al guardar, un Guardar abre un solo teclado aunque se corte`() = runTest {
        pidePin = true
        // Se corta antes de llegar: la repetición sola no saca otro teclado. Queda en duda y el siguiente «Guardar» sí lo pide.
        suerte += Suerte.NO_LLEGA
        assertSame(AltaSinConfirmar, repo.createCustomer(pedido).exceptionOrNull())
        assertEquals(1, teclados)
        // Se guardó y se perdió la respuesta: la repetición sola lo encuentra por su llave, sin PIN.
        suerte += Suerte.SE_PIERDE
        assertEquals("c1", repo.createCustomer(pedido).getOrNull()?.id)
        assertEquals(2, teclados)
        assertEquals(1, guardados.size)
    }

    @Test fun `si entra otra persona antes de repetir, no sale con su sesion`() = runTest {
        val original = server.dispatcher
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = original.dispatch(request).also { generacion = 8L }
        }
        suerte += Suerte.SE_PIERDE
        assertTrue(repo.createCustomer(pedido).exceptionOrNull() is SesionCambiada)
        assertEquals(1, altas.size)
    }
}
