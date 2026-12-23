package com.avoqado.pos.auth.data

import com.avoqado.pos.bloqueo.RespuestaDelServidor
import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.RefrescoExclusivo
import com.avoqado.pos.core.data.network.TokenRefreshAuthenticator
import com.avoqado.pos.core.di.NetworkModule
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * hz:5e806e4b:D7 · dirección B′: el SERVIDOR cierra la sesión de quien sale al aceptar el PIN y, a una consulta que llega
 * después con esa llave, le contesta 401 con `code: SESSION_SWITCHED_USER`. Con un relevo en curso, la tablet no renueva ni
 * cierra por ese rechazo; si el relevo termina sin instalar a nadie, se cierra entonces (como hoy en ese caso raro).
 *
 * Con el SERVIDOR en medio (MockWebServer), la sesión real ([VerificadorDePinTest.AlmacenDePrueba]) y la cadena real:
 * `AuthInterceptor` + [TokenRefreshAuthenticator] en el cliente principal, y `AuthRepository` por Retrofit sobre ese cliente.
 */
class RelevoSinIniciarSesionTest {

    private val server = MockWebServer()
    private val refresco = RefrescoExclusivo()
    private val ahora = System.currentTimeMillis() / 1000

    private fun llave(quien: String) = VerificadorDePinTest.jwt("""{"sub":"staff-$quien","sid":"sid-$quien","exp":${ahora + 3_600}}""")

    private val llaveDeMaria = llave("maria")

    /** Lo que llegó al SERVIDOR, en orden («ruta» o «ruta|reintento»). */
    private val llegadas: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val pinesQueLlegaron = LinkedBlockingQueue<String>()
    private val retenidos = ConcurrentHashMap<String, CountDownLatch>()

    @Volatile private var alPin: (pin: String) -> MockResponse = { entra("berta") }
    @Volatile private var alConsultar: (RecordedRequest) -> MockResponse = { MockResponse().setBody("{}") }
    /** Por defecto, lo que contesta el SERVIDOR al renovar una sesión que cerró un relevo. */
    @Volatile private var alRenovar: (RecordedRequest) -> MockResponse = { renovacionMarcada() }

    private lateinit var almacen: SecureStorage
    private lateinit var principal: OkHttpClient
    private lateinit var repo: AuthRepository
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val ruta = request.path!!.removePrefix("/api/v1").substringBefore('?')
                llegadas += ruta + if (request.getHeader("X-Retry-After-Refresh") != null) "|reintento" else ""
                return when {
                    ruta.endsWith("/auth/switch-user") || ruta.endsWith("/auth/screen-unlock") -> {
                        val pin = pinDe(request.body.readUtf8())
                        pinesQueLlegaron += pin
                        retenidos[pin]?.await(30, TimeUnit.SECONDS)
                        alPin(pin)
                    }
                    ruta.endsWith("/auth/refresh") -> alRenovar(request)
                    else -> alConsultar(request)
                }
            }
        }
        server.start()
        val base = server.url("/api/v1").toString().trimEnd('/')

        val (s, valores) = VerificadorDePinTest.AlmacenDePrueba.nuevo()
        valores["userId"] = "staff-maria"
        valores["venueId"] = "v1"
        valores["accessToken"] = llaveDeMaria
        valores["refreshToken"] = "r-maria"
        almacen = s

        val autenticador = TokenRefreshAuthenticator(almacen, refresco).apply { refreshBaseUrl = base }
        principal = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(almacen))
            .authenticator(autenticador)
            .build()
        val retrofit = Retrofit.Builder()
            .baseUrl("$base/")
            .client(principal)
            .addConverterFactory(NetworkModule.provideJson().asConverterFactory("application/json".toMediaType()))
            .build()
        repo = AuthRepository(
            apiService = retrofit.create(ApiService::class.java),
            secureStorage = almacen,
            productsRepository = mockk(relaxed = true),
            discountsRepository = mockk(relaxed = true),
            promotionsRepository = mockk(relaxed = true),
            tpvSettingsRepository = mockk(relaxed = true),
            savedCartsRepository = mockk(relaxed = true),
            inventoryRepository = mockk(relaxed = true),
            transactionRepository = mockk(relaxed = true),
            notificationsRepository = mockk(relaxed = true),
            refrescoExclusivo = refresco,
        )
    }

    @After
    fun tearDown() {
        retenidos.values.forEach { it.countDown() }
        alcance.cancel()
        server.shutdown()
    }

    // MARK: - Ayudas

    private fun pinDe(cuerpo: String): String =
        ((Json.parseToJsonElement(cuerpo) as JsonObject)["pin"] as JsonPrimitive).content

    private fun entra(quien: String) = MockResponse().setBody(
        """{"success":true,"accessToken":"${llave(quien)}","refreshToken":"r-$quien","user":{"id":"staff-$quien",""" +
            """"email":"$quien@x.com","firstName":"${quien.replaceFirstChar { it.uppercase() }}",""" +
            """"venues":[{"id":"v1","name":"Local","role":"CASHIER"}]}}""",
    )

    private fun destapaCon(quien: String) = MockResponse().setBody(
        """{"result":"SWITCHED","accessToken":"${llave(quien)}","refreshToken":"r-$quien","user":{"id":"staff-$quien",""" +
            """"email":"$quien@x.com","firstName":"${quien.replaceFirstChar { it.uppercase() }}",""" +
            """"venues":[{"id":"v1","name":"Local","role":"CASHIER"}]}}""",
    )

    /** El 401 del middleware a una llave cuya sesión cerró un relevo (contrato B′ del SERVIDOR). */
    private fun marcado() = MockResponse().setResponseCode(401)
        .setBody("""{"message":"Sesión cerrada. Inicia sesión de nuevo.","code":"SESSION_SWITCHED_USER"}""")

    private fun renovacionMarcada() = MockResponse().setResponseCode(401)
        .setBody("""{"message":"Tu sesión ya no es válida. Vuelve a iniciar sesión.","code":"SESSION_SWITCHED_USER"}""")

    /** La llave venció (rechazo del token, sin marca). */
    private fun vencida() = MockResponse().setResponseCode(401).setBody("""{"error":"Unauthorized","message":"Token has expired"}""")

    /** Revocación real (panel, contraseña, baja): 401 sin marca. */
    private fun revocada() = MockResponse().setResponseCode(401).setBody("""{"message":"Sesión cerrada. Inicia sesión de nuevo."}""")

    private fun renovada() = MockResponse().setBody("""{"accessToken":"${llave("maria-2")}","refreshToken":"r-maria-2"}""")

    private fun retener(pin: String) = CountDownLatch(1).also { retenidos[pin] = it }

    private fun esperarElPin(pin: String) {
        val limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < limite) {
            if (pinesQueLlegaron.poll(100, TimeUnit.MILLISECONDS) == pin) return
        }
        throw AssertionError("El PIN $pin no llegó al SERVIDOR")
    }

    /** Una consulta de rutina por el cliente principal; devuelve el estado que le llega a quien la hizo. */
    private fun consulta(): Int = principal.newCall(
        Request.Builder().url(server.url("/api/v1/mobile/venues/v1/orders")).build(),
    ).execute().use { it.code }

    private fun relevo(pin: String = "2468"): Deferred<SwitchUserResult> = alcance.async { repo.switchUser(pin) }

    private fun <T> esperar(d: Deferred<T>): T = runBlocking { withTimeout(15_000) { d.await() } }

    private fun sigueMaria() = almacen.userId == "staff-maria" && almacen.refreshToken != null

    private fun cerrada() = almacen.userId == null && almacen.refreshToken == null

    private fun renovaciones() = llegadas.count { it.endsWith("/auth/refresh") }

    // MARK: - (a)–(e) el autenticador

    @Test
    fun `P1 a - una consulta de quien sale con 401 marcado mientras viaja el PIN no renueva ni cierra y entra quien llega`() {
        val suelta = retener("2468")
        val antes = almacen.generacion
        val r = relevo()
        esperarElPin("2468")

        alConsultar = { marcado() }
        assertEquals("A quien hizo la consulta le llega su 401, igual que hoy", 401, consulta())
        assertTrue("Nadie sale a «Iniciar sesión» a media entrada", sigueMaria())
        assertEquals("Con el relevo en curso no se renueva la sesión que el SERVIDOR ya cerró", 0, renovaciones())

        suelta.countDown()
        assertTrue(esperar(r) is SwitchUserResult.Success)
        assertEquals("staff-berta", almacen.userId)
        assertEquals("Una sola subida de generación: la de quien entró", antes + 1, almacen.generacion)
    }

    @Test
    fun `P1 b - con la llave de quien sale vencida la renovacion rechazada por el relevo no cierra y entra quien llega`() {
        val suelta = retener("2468")
        val r = relevo()
        esperarElPin("2468")

        alConsultar = { vencida() }
        alRenovar = { renovacionMarcada() }
        assertEquals(401, consulta())
        assertEquals("Sí intentó renovar: el 401 de la llave no traía marca", 1, renovaciones())
        assertTrue("La renovación rechazada por el relevo no cierra la sesión", sigueMaria())

        suelta.countDown()
        assertTrue(esperar(r) is SwitchUserResult.Success)
        assertEquals("staff-berta", almacen.userId)
    }

    @Test
    fun `P1 c - renovo bien justo antes del cierre y el reintento choca con el relevo - no cierra`() {
        val suelta = retener("2468")
        val r = relevo()
        esperarElPin("2468")

        alConsultar = { req -> if (req.getHeader("X-Retry-After-Refresh") != null) marcado() else vencida() }
        alRenovar = { renovada() }
        assertEquals(401, consulta())
        assertTrue("Sí se reintentó tras renovar", llegadas.any { it.endsWith("|reintento") })
        assertTrue("El 401 marcado del reintento no cierra la sesión", sigueMaria())

        suelta.countDown()
        assertTrue(esperar(r) is SwitchUserResult.Success)
        assertEquals("staff-berta", almacen.userId)
    }

    @Test
    fun `P1 d - un 401 marcado sin relevo en curso cierra como hoy (la respuesta del PIN se perdio)`() {
        alConsultar = { marcado() }
        alRenovar = { renovacionMarcada() }
        assertEquals(401, consulta())
        assertTrue("Sin relevo en curso es la respuesta perdida de hoy: a «Iniciar sesión»", cerrada())
    }

    @Test
    fun `P1 e - con relevo en curso un rechazo sin marca cierra como hoy y el PIN que llega despues no instala`() {
        val suelta = retener("2468")
        val r = relevo()
        esperarElPin("2468")

        alConsultar = { revocada() }
        alRenovar = { revocada() }
        assertEquals(401, consulta())
        assertTrue("Revocación real (panel, contraseña, baja): se cierra al instante, como hoy", cerrada())

        suelta.countDown()
        assertEquals(SwitchUserResult.Error(AuthRepository.OTRA_PERSONA_ENTRO), esperar(r))
        assertNull("El PIN tardío no revive la sesión", almacen.userId)
    }

    // MARK: - (f) rechazo confirmado sin relevo instalado (B′ v3, punto 7)

    private fun rechazoMarcadoYElPinTermina(alTerminar: (Deferred<SwitchUserResult>) -> Unit) {
        val r = relevo()
        esperarElPin("2468")
        alConsultar = { marcado() }
        assertEquals(401, consulta())
        assertTrue("Mientras viaja el relevo no se cierra", sigueMaria())
        alTerminar(r)
    }

    @Test
    fun `P1 f - rechazo marcado anotado y el PIN contesta 500 - se cierra la sesion de quien salio`() {
        val suelta = retener("2468")
        alPin = { MockResponse().setResponseCode(500).setBody("{}") }
        rechazoMarcadoYElPinTermina { r ->
            suelta.countDown()
            assertTrue(esperar(r) is SwitchUserResult.Error)
        }
        assertTrue("El SERVIDOR ya cerró a quien salía y no entró nadie: a «Iniciar sesión», como hoy", cerrada())
    }

    @Test
    fun `P1 f - rechazo marcado anotado y la respuesta del PIN se corta - se cierra la sesion de quien salio`() {
        val suelta = retener("2468")
        alPin = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        rechazoMarcadoYElPinTermina { r ->
            suelta.countDown()
            assertTrue(esperar(r) is SwitchUserResult.Error)
        }
        assertTrue(cerrada())
    }

    @Test
    fun `P1 f - rechazo marcado anotado y se cancela el relevo con la X - se cierra la sesion de quien salio`() {
        retener("2468")
        rechazoMarcadoYElPinTermina { r ->
            r.cancel()
            runBlocking { withTimeout(10_000) { r.join() } }
        }
        assertTrue(cerrada())
    }

    @Test
    fun `P1 f - sin rechazo anotado un PIN que contesta 500 deja a quien estaba`() {
        alPin = { MockResponse().setResponseCode(500).setBody("{}") }
        assertTrue(esperar(relevo()) is SwitchUserResult.Error)
        assertTrue(sigueMaria())
    }

    @Test
    fun `P1 f - un PIN incorrecto deja a quien estaba`() {
        alPin = { MockResponse().setResponseCode(401).setBody("""{"message":"PIN incorrecto"}""") }
        assertEquals(SwitchUserResult.Error("PIN incorrecto"), esperar(relevo()))
        assertTrue(sigueMaria())
        assertEquals(0, renovaciones())
    }

    // MARK: - (i) el candado con relevo

    @Test
    fun `P1 i - el destape del candado con relevo tambien cuenta como relevo en curso`() {
        val suelta = retener("2468")
        alPin = { destapaCon("berta") }
        val r = alcance.async { repo.destaparPantalla("2468", puedeRelevo = true) }
        esperarElPin("2468")

        alConsultar = { marcado() }
        assertEquals(401, consulta())
        assertTrue("El candado con relevo sube el contador: nadie sale a «Iniciar sesión»", sigueMaria())

        suelta.countDown()
        assertEquals(RespuestaDelServidor.Entro("Berta"), esperar(r))
        assertEquals("staff-berta", almacen.userId)
    }

    @Test
    fun `P2 i - el destape sin relevo no es un relevo en curso - un 401 marcado cierra como hoy`() {
        retener("2468")
        alcance.async { repo.destaparPantalla("2468", puedeRelevo = false) }
        esperarElPin("2468")

        alConsultar = { marcado() }
        assertEquals(401, consulta())
        assertTrue(cerrada())
    }

    // MARK: - (j) dos relevos

    @Test
    fun `P1 j - dos relevos seguidos con consultas rechazadas en cada uno - nadie sale a Iniciar sesion`() {
        val antes = almacen.generacion
        alConsultar = { marcado() }

        val suelta1 = retener("1111")
        alPin = { pin -> if (pin == "1111") entra("berta") else entra("carlos") }
        val r1 = relevo("1111")
        esperarElPin("1111")
        assertEquals(401, consulta())
        suelta1.countDown()
        assertTrue(esperar(r1) is SwitchUserResult.Success)
        assertEquals("staff-berta", almacen.userId)

        val suelta2 = retener("2222")
        val r2 = relevo("2222")
        esperarElPin("2222")
        assertEquals(401, consulta())
        assertEquals("staff-berta", almacen.userId)
        suelta2.countDown()
        assertTrue(esperar(r2) is SwitchUserResult.Success)

        assertEquals("staff-carlos", almacen.userId)
        assertEquals("Dos entradas, ningún cierre", antes + 2, almacen.generacion)
        assertEquals(0, renovaciones())
    }

    @Test
    fun `P1 j - la X del primer relevo no apaga el contador del segundo que sigue en camino`() {
        retener("1111")
        val suelta2 = retener("2222")
        alPin = { entra("berta") }
        val r1 = relevo("1111")
        esperarElPin("1111")
        val r2 = relevo("2222")
        esperarElPin("2222")

        r1.cancel()
        runBlocking { withTimeout(10_000) { r1.join() } }

        alConsultar = { marcado() }
        assertEquals(401, consulta())
        assertTrue("El segundo relevo sigue en curso: no se cierra", sigueMaria())

        suelta2.countDown()
        assertTrue(esperar(r2) is SwitchUserResult.Success)
        assertEquals("staff-berta", almacen.userId)
        assertFalse("Entró alguien: el rechazo anotado de quien salió ya no cierra nada", cerrada())
    }
}
