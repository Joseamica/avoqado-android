package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.RendirseRapido
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.di.NetworkModule
import com.avoqado.pos.core.domain.RoleManager
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Permisos 4e-5 (hz:1c2e2347:D7): lo que sale por el cable con el PIN del gerente en Mesas («Cortesía en la cuenta», cobro por servicio y
 * fichas para «Abrir cuenta») y al liberar la mesa sin `tables:update`. Con PIN la petición va sólo en línea: la cola la subiría sin él.
 * El `ApiService` y los interceptores son los de verdad, con el `Json` de la app (escribe los `null` y los valores por omisión).
 */
class MesasConPinEnLaRedTest {
    // Con su identidad de verdad (UUID): si no, `llaveDelCanje` da null y un `httpOperation` de más no se vería en el cuerpo.
    private val cola = mockk<SyncOutbox>(relaxed = true) { every { deviceId } returns APARATO }
    private var sesion = 1L
    private var tecladosViejos = 0
    private var puedeMesas = true
    private var responde: (RecordedRequest) -> MockResponse = { json("""{"success":true}""") }

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = responde(request) }
        start(InetAddress.getByName("127.0.0.1"), 0)
    }
    @After fun apagar() { server.shutdown() }

    private val repo: TableServiceRepository = run {
        val storage = mockk<SecureStorage>(relaxed = true).conUnaSolaSesion()
        every { storage.selloYAccess() } answers { sesion to "access" }
        val teclado = object : ManagerOverrideCoordinator(mockk(relaxed = true)) {
            override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? { tecladosViejos++; return "otro" }
        }
        val api = Retrofit.Builder()
            .baseUrl(server.url("/api/v1/").newBuilder().host("127.0.0.1").build())
            .client(OkHttpClient.Builder().addInterceptor(AuthInterceptor(storage)).addInterceptor(ForbiddenInterceptor(ErrorNotifier(), teclado) { it == sesion }).build())
            .addConverterFactory(NetworkModule.provideJson().asConverterFactory("application/json".toMediaType()))
            .build()
            .create(ApiService::class.java)
        val roles = mockk<RoleManager>(relaxed = true) { every { canUpdateTables } answers { puedeMesas } }
        // La cuenta se abrió sin red en esta tablet (`local-1`) y su apertura ya subió: el SERVIDOR la conoce como `o1`.
        val borradores = mockk<TableRoundDraftStore> {
            every { loadResolved("v", any()) } answers { secondArg<String>().replace("local-1", "o1") to TableRoundDraftStore.Snapshot() }
        }
        // Sin esto el mock contesta un plano guardado con el JSON vacío, y releer el plano truena antes de salir a la red.
        val sinPlanoGuardado = mockk<CachedPayloadDao>(relaxed = true).also { coEvery { it.get(any()) } returns null }
        TableServiceRepository(api, PayloadCache(sinPlanoGuardado), cola, TableSession(), roles, borradores, coloresDeMesaEnMemoria())
    }

    private fun json(cuerpo: String, codigo: Int = 200) =
        MockResponse().setResponseCode(codigo).setHeader("Content-Type", "application/json").setBody(cuerpo)

    /** Lo que llegó al SERVIDOR desde la última vez que se preguntó. */
    private fun llegaron(): List<RecordedRequest> = generateSequence { server.takeRequest(0, TimeUnit.SECONDS) }.toList()
    private fun RecordedRequest.linea() = "$method ${path!!.removePrefix("/api/v1/mobile/venues/v/")}"

    private suspend fun cortesia() = repo.cortesiaEnLinea("v", "o1", "Cumpleaños", version = 7, hastaCentavos = 45_000, autorizacion = "tok", sello = 1)
    private suspend fun cargo() = repo.cargoEnLinea("v", "o1", "sc1", hastaCentavos = 4_500, autorizacion = "tok", sello = 1)
    private suspend fun fichas() = repo.ensureTabSlots("v", autorizacion = "tok", localOrderId = "local-1", sello = 1)
    private val lasTres: List<Pair<String, suspend () -> Result<Unit>>> =
        listOf("cortesía" to { cortesia() }, "cargo" to { cargo() }, "fichas" to { fichas() })
    private fun <T> cadaUna(valor: T) = lasTres.map { it.first to valor }

    /** Una petición con PIN: el cuerpo exacto, su 403 vuelve aquí, espera la respuesta entera y, sin ella, falla sin tocar la cola. */
    private suspend fun revisa(linea: String, cuerpo: String, accion: suspend () -> Result<Unit>) {
        assertTrue(accion().isSuccess)
        val salio = llegaron().single()
        assertEquals(linea, salio.linea())
        assertEquals(Json.parseToJsonElement(cuerpo), Json.parseToJsonElement(salio.body.readUtf8()))
        assertEquals("1", salio.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertNull("no se rinde antes de tiempo: no tiene cola que la rescate", salio.getHeader(RendirseRapido.HEADER))

        for (perdida in listOf(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST), json("""{"error":"Gateway Timeout"}""", 504))) {
            responde = { perdida }
            assertTrue("sin respuesta: $perdida", accion().isFailure)
        }
        verify { cola wasNot Called }
    }

    @Test fun `la cortesía con PIN manda autorizacion, version y hastaCentavos, sin httpOperation, y con error de red no encola nada`() = runBlocking {
        revisa("POST orders/o1/comp", """{"reason":"Cumpleaños","autorizacion":"tok","version":7,"hastaCentavos":45000}""") { cortesia() }
    }

    @Test fun `el cobro por servicio con PIN manda autorizacion y hastaCentavos, sin httpOperation, y con error de red no encola nada`() = runBlocking {
        revisa("POST orders/o1/service-charges", """{"serviceChargeId":"sc1","autorizacion":"tok","hastaCentavos":4500}""") { cargo() }
    }

    @Test fun `pedir fichas con PIN manda autorizacion y localOrderId, y con error de red no encola nada`() = runBlocking {
        revisa("POST tab-slots/ensure", """{"autorizacion":"tok","localOrderId":"local-1"}""") { fichas() }
    }

    /** hz:7f6c365e:D3: al subir la cola la caja relee el plano sola; a la de cocina, que no ve mesas, le abría «Para ver las mesas». */
    @Test fun `P2 releer el plano en fondo no abre el PIN de gerente, y abrir Mesas si`() = runBlocking {
        responde = { json("""{"error":"Forbidden","message":"Permission 'tables:read' required","required":"tables:read","userRole":"KITCHEN","overridable":true}""", 403) }

        kotlinx.coroutines.withContext(CargaDeFondo.enElContexto) { assertTrue(repo.refresh("v").isFailure) }
        assertEquals(listOf("GET tables"), llegaron().map { it.linea() })
        assertEquals("nadie tocó nada", 0, tecladosViejos)

        repo.refresh("v")
        assertTrue("quien abre Mesas sí puede pedirlo", tecladosViejos > 0)
    }

    @Test fun `sin PIN el cuerpo es idéntico al de develop`() = runBlocking {
        repo.compWholeOrder("v", "o1", "Cumpleaños").getOrThrow()
        repo.compItem("v", "o1", "i1", "Cumpleaños").getOrThrow()
        repo.applyServiceCharge("v", "o1", "sc1").getOrThrow()
        repo.ensureTabSlots("v").getOrThrow()

        val salieron = llegaron()
        assertEquals(
            listOf(
                "POST orders/o1/comp" to """{"reason":"Cumpleaños"}""",
                "POST orders/o1/items/i1/comp" to """{"reason":"Cumpleaños"}""",
                "POST orders/o1/service-charges" to
                    """{"serviceChargeId":"sc1","httpOperation":{"version":1,"id":"<toque>","deviceId":"$APARATO"}}""",
                "POST tab-slots/ensure" to "",
            ),
            salieron.map { it.linea() to it.body.readUtf8().replace(Regex("(?<=\"id\":\")[0-9a-f-]{36}"), "<toque>") },
        )
        assertEquals("ninguna trae el encabezado del PIN", listOf(null, null, null, null), salieron.map { it.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER) })
        assertEquals("se rinden rápido las mismas de siempre", listOf("1", null, null, "1"), salieron.map { it.getHeader(RendirseRapido.HEADER) })
    }

    @Test fun `si cambió la sesión antes de salir, la petición no sale`() = runBlocking {
        sesion = 2 // el PIN se pidió con la 1
        assertEquals(cadaUna(SesionCambiada::class.java), lasTres.map { (nombre, accion) -> nombre to accion().exceptionOrNull()?.javaClass })
        assertEquals(0, server.requestCount)
        verify { cola wasNot Called }
    }

    @Test fun `el rechazo de una petición con PIN vuelve a quien la mandó y no abre otro teclado`() = runBlocking {
        responde = { json("""{"error":"Forbidden","message":"No","required":"orders:comp","userRole":"WAITER","overridable":true}""", 403) }
        assertEquals(cadaUna(403), lasTres.map { (nombre, accion) -> nombre to (accion().exceptionOrNull() as? HttpException)?.code() })
        assertEquals("una vez cada una: nadie la repite con otro PIN", lasTres.size, server.requestCount)
        assertEquals(0, tecladosViejos)
        responde = { json("""{"success":false}""") }
        assertEquals("sin un «sí» del SERVIDOR no se da por hecha", cadaUna(true), lasTres.map { (nombre, accion) -> nombre to accion().isFailure })
        verify { cola wasNot Called }
    }

    /**
     * hz:4df35876:D1: el envío ya no se corta al salir de la mesa, así que puede contestar con otra persona adentro: ni se le pide a ella el PIN de un
     * gerente por lo que tocó otro, ni sale a su nombre.
     */
    @Test fun `lo que va solo en linea - pide PIN cuando ya entró otra persona - ni teclado ni reenvío`() = runBlocking {
        val seis: List<suspend () -> Result<Any?>> = listOf(
            { repo.compItem("v", "o1", "i1", "Cumpleaños") }, { repo.voidItemDeLaMesa("v", "o1", "i1", "Error") },
            { repo.removeOrderDiscount("v", "o1", "od1") }, { repo.removeServiceCharge("v", "o1", "osc1") },
            { repo.applyOrderCoupon("v", "o1", "CUMPLE20") }, { repo.redeemLoyaltyPointsDeLaMesa("v", "o1", "c1", 100, 10.0, 1) })
        val pidePin = json("""{"error":"Forbidden","message":"No","required":"orders:comp","userRole":"WAITER","overridable":true}""", 403)
        responde = { sesion++; pidePin }
        seis.forEach { assertTrue(it().isFailure) }
        assertEquals(0, tecladosViejos)
        assertEquals("una petición cada una", seis.size, server.requestCount)
        // Con la misma persona sí se pide y se reenvía, como siempre.
        responde = { if (it.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) == null) pidePin else json("""{"success":true}""") }
        assertTrue(repo.compItem("v", "o1", "i1", "Cumpleaños").isSuccess)
        assertEquals(1, tecladosViejos)
    }

    // MARK: - Liberar la mesa

    private fun laCuentaEsta(status: String) { responde = { json("""{"success":true,"order":{"id":"o1","status":"$status"}}""") } }

    @Test fun `liberar sin permiso - cuenta cobrada da éxito, sin pedir liberar ni encolar`() = runBlocking {
        puedeMesas = false
        laCuentaEsta("COMPLETED")
        for (id in listOf("o1", "local-1")) {
            assertTrue(id, repo.clearTable("v", "t1", id).isSuccess)
            assertEquals("sólo pregunta por la cuenta, con el id del SERVIDOR", listOf("GET orders/o1"), llegaron().map { it.linea() })
        }
        verify { cola wasNot Called }
    }

    @Test fun `liberar sin permiso - sin red da éxito y no encola nada`() = runBlocking {
        puedeMesas = false
        server.shutdown()
        assertTrue(repo.clearTable("v", "t1", "o1").isSuccess)
        verify { cola wasNot Called }
    }

    @Test fun `liberar sin permiso - si todavía debe, falla`() = runBlocking {
        puedeMesas = false
        laCuentaEsta("PENDING")
        assertTrue(repo.clearTable("v", "t1", "o1").isFailure)
        assertEquals(listOf("GET orders/o1"), llegaron().map { it.linea() })
        verify { cola wasNot Called }
    }

    @Test fun `liberar con permiso - como hoy, con red y sin ella`() = runBlocking {
        assertTrue(repo.clearTable("v", "t1", "o1").isSuccess)
        assertEquals(listOf("POST tables/t1/clear"), llegaron().map { it.linea() })
        responde = { json("""{"success":false,"message":"Cannot clear table with unpaid order"}""", 400) }
        assertTrue("un rechazo no se encola", repo.clearTable("v", "t1", "o1").isFailure)
        verify { cola wasNot Called }
        server.shutdown()
        assertTrue(repo.clearTable("v", "t1", "o1").isSuccess)
        coVerify(exactly = 1) { cola.enqueue("v", "CLEAR_TABLE", any(), any()) }
    }

    private companion object { const val APARATO = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d" }
}
