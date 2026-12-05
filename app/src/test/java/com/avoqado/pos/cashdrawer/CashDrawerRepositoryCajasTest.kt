package com.avoqado.pos.cashdrawer

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 🔴 Varias cajas por sucursal (Task 13, hz:de3ca3e4:D1): la caja local sabe de qué caja es y NUNCA se funden cajas distintas.
 * La principal es `null`, igual que en el SERVIDOR. Un SERVIDOR viejo (sin `cashRegisterId`) sólo tiene la principal.
 */
class CashDrawerRepositoryCajasTest {

    private val barra = "caja-barra"

    /** Servidor falso: contesta por sufijo del path (lo que no está es «sin red») y anota cada URL completa, con su `?caja=`. */
    private class Servidor(var rutas: Map<String, Pair<Int, String>> = emptyMap(), val antesDeContestar: (Request) -> Unit = {}) {
        val urls: MutableList<HttpUrl> = Collections.synchronizedList(mutableListOf())
        val client: OkHttpClient = mockk {
            every { newCall(any()) } answers {
                val request = firstArg<Request>()
                urls += request.url
                val path = request.url.encodedPath
                val configurada = rutas.entries.firstOrNull { path.endsWith(it.key) }?.value
                llamadaFalsa().also { call ->
                    if (configurada == null) {
                        every { call.execute() } throws IOException("sin red: $path")
                    } else {
                        every { call.execute() } answers {
                            antesDeContestar(request)
                            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(configurada.first)
                                .message("OK").body(configurada.second.toResponseBody("application/json".toMediaType())).build()
                        }
                    }
                }
            }
        }
        fun pedidasA(ruta: String) = urls.filter { it.encodedPath.endsWith(ruta) }
    }

    /** `/current` del SERVIDOR con varias cajas: la sesión más `caja` al lado (de qué caja contestó). */
    private fun current(sesion: String, cajaId: String?) =
        sesion.trimEnd().removeSuffix("}") + ""","caja":{"id":${cajaId?.let { "\"$it\"" } ?: "null"},"nombre":"x","ninguna":false}}"""

    private fun repo(dao: FakeCashDrawerDao, servidor: Servidor, almacen: AlmacenDelCierre = AlmacenDelCierre()) =
        cashDrawerRepo(dao, servidor.client, secureStorage = almacen.st)

    private fun FakeCashDrawerDao.conLaPrincipalAbierta() {
        sessions["srv-P"] = sesionLocal("srv-P", openedAt = haceMinutos(30))
        events["ev-P"] = eventoLocal("ev-P", "srv-P", "PAY_IN", PAY_IN_CENTS, createdAt = haceMinutos(20))
    }

    // MARK: - Adoptar funde sólo con las de SU caja

    @Test
    fun `adoptar la sesion de Barra funde solo con las de Barra y la principal queda intacta`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.conLaPrincipalAbierta()
        // La provisional de Barra (sólo su apertura): ésta sí se funde en la de Barra del servidor.
        dao.sessions["prov-B"] = sesionLocal("prov-B", openedAt = haceMinutos(70), cajaId = barra)
        dao.events["ev-open-B"] = eventoLocal("ev-open-B", "prov-B", "OPEN", FONDO_CENTS, createdAt = haceMinutos(70))
        val servidor = Servidor(mapOf("/current" to (200 to current(sesionJson("srv-B", aperturaDelServer, cashRegisterId = barra), barra))))
        val repo = repo(dao, servidor).apply { cajaActual = { barra } }

        assertTrue(repo.syncFromApi())

        assertEquals("la de Barra del servidor queda como de Barra", barra, dao.sessions["srv-B"]?.cajaId)
        assertEquals("la principal sigue abierta", "OPEN", dao.sessions["srv-P"]?.status)
        assertNull("la principal sigue siendo la principal", dao.sessions["srv-P"]?.cajaId)
        assertEquals("el movimiento de la principal no se muda", "srv-P", dao.events["ev-P"]?.sessionId)
        assertNotEquals("la provisional de Barra sí se fundió", "OPEN", dao.sessions["prov-B"]?.status)
        val preguntas = servidor.pedidasA("/current").map { it.queryParameter("caja") }
        assertTrue("se preguntó por Barra: $preguntas", preguntas.isNotEmpty() && preguntas.all { it == barra })
    }

    @Test
    fun `una respuesta sin cashRegisterId es la principal y no toca la de Barra`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.sessions["srv-B"] = sesionLocal("srv-B", openedAt = haceMinutos(30), cajaId = barra)
        dao.events["ev-B"] = eventoLocal("ev-B", "srv-B", "PAY_IN", PAY_IN_CENTS, createdAt = haceMinutos(20))
        // SERVIDOR viejo: ni `cashRegisterId` ni `caja` al lado.
        val servidor = Servidor(mapOf("/current" to (200 to sesionJson("srv-1", aperturaDelServer))))
        val repo = repo(dao, servidor)

        assertTrue(repo.syncFromApi())

        assertNull("sin el campo, es la principal", dao.sessions["srv-1"]?.cajaId)
        assertEquals("la de Barra sigue abierta", "OPEN", dao.sessions["srv-B"]?.status)
        assertEquals("y con su movimiento", "srv-B", dao.events["ev-B"]?.sessionId)
        val preguntas = servidor.pedidasA("/current").map { it.queryParameter("caja") }
        assertTrue("la principal se pide como PRINCIPAL: $preguntas", preguntas.isNotEmpty() && preguntas.all { it == "PRINCIPAL" })
    }

    @Test
    fun `parseSessionFromApi lee cashRegisterId y si no viene usa el respaldo`() {
        val repo = repo(FakeCashDrawerDao(), Servidor())
        fun data(json: String) = Json.parseToJsonElement(json).jsonObject["data"] as JsonObject
        assertEquals(barra, repo.parseSessionFromApi(data(sesionJson("s", cashRegisterId = barra))).cajaId)
        assertNull(repo.parseSessionFromApi(data(sesionJson("s"))).cajaId)
        assertEquals("otra", repo.parseSessionFromApi(data(sesionJson("s")), cajaSiNoLaDice = "otra").cajaId)
        val conNulo = sesionJson("s").replace("\"status\":\"OPEN\",", "\"status\":\"OPEN\",\"cashRegisterId\":null,")
        assertNull("el campo en null manda sobre el respaldo", repo.parseSessionFromApi(data(conNulo), cajaSiNoLaDice = "otra").cajaId)
    }

    // MARK: - Lo que cerró otro aparato y la cola: sólo la caja actual

    @Test
    fun `el ninguna de Barra cierra solo la de Barra`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.conLaPrincipalAbierta()
        dao.sessions["srv-B"] = sesionLocal("srv-B", openedAt = haceMinutos(30), cajaId = barra)
        val servidor = Servidor(mapOf("/current" to (200 to """{"success":true,"data":null,"caja":{"id":"$barra","nombre":"Barra","ninguna":true}}""")))
        val repo = repo(dao, servidor).apply { cajaActual = { barra } }

        assertTrue(repo.syncFromApi())

        assertNotEquals("la de Barra la cerró otro aparato", "OPEN", dao.sessions["srv-B"]?.status)
        assertEquals("la principal no es de esta respuesta", "OPEN", dao.sessions["srv-P"]?.status)
    }

    @Test
    fun `la apertura de la principal no se muda a una sesion de otra caja ni sale de la cola`() = runTest {
        val dao = FakeCashDrawerDao()
        val almacen = AlmacenDelCierre()
        val servidor = Servidor()
        val repo = repo(dao, servidor, almacen)
        val prov = repo.openSession(FONDO_CENTS)
        repo.addPayIn(PAY_IN_CENTS, "fondo extra")
        assertEquals(listOf("OPEN", "PAY_IN"), almacen.laCola().map { it.kind })
        // Un SERVIDOR que, preguntado por la principal, contesta la de Barra: nunca se funde ni se da por adoptada.
        servidor.rutas = mapOf(
            "/open" to (409 to """{"message":"Ya hay un turno de caja abierto en este negocio.","code":"CASH_SHIFT_ALREADY_OPEN"}"""),
            "/current" to (200 to current(sesionJson("srv-B", aperturaDelServer, cashRegisterId = barra), barra)),
        )

        repo.reproducirPendientes()

        assertEquals("la provisional de la principal sigue abierta", "OPEN", dao.sessions[prov.id]?.status)
        assertTrue("la cola sigue nombrando a la principal: ${almacen.laCola()}", almacen.laCola().all { it.sessionId == prov.id })
        assertTrue("la apertura sigue en la cola", almacen.laCola().any { it.kind == "OPEN" })
    }

    // MARK: - Un solo vuelo

    @Test
    fun `dos syncFromApi a la vez hacen una sola peticion`() = runBlocking(Dispatchers.Default) {
        val entro = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val servidor = Servidor(mapOf("/current" to (200 to """{"success":true,"data":null}"""))) { req ->
            if (req.url.encodedPath.endsWith("/current")) {
                entro.countDown()
                soltar.await(10, TimeUnit.SECONDS)
            }
        }
        val repo = repo(FakeCashDrawerDao(), servidor)

        val primero = async { repo.syncFromApi() }
        assertTrue(entro.await(10, TimeUnit.SECONDS))
        val segundo = async { repo.syncFromApi() }
        delay(300)
        soltar.countDown()

        assertEquals(true to true, primero.await() to segundo.await())
        assertEquals("una sola petición a /current", 1, servidor.pedidasA("/current").size)
    }

    // MARK: - La apertura encolada recupera SU caja (vc-r1 #8)

    @Test
    fun `la apertura encolada guarda su caja y la manda`() = runTest {
        val dao = FakeCashDrawerDao()
        val almacen = AlmacenDelCierre()
        val servidor = Servidor()
        val repo = repo(dao, servidor, almacen).apply { cajaActual = { barra } }

        val sesion = repo.openSession(FONDO_CENTS)

        assertEquals(barra, sesion.cajaId)
        assertEquals(barra, almacen.laCola().single { it.kind == "OPEN" }.cajaId)
        val principal = repo(FakeCashDrawerDao(), Servidor(), AlmacenDelCierre())
        assertNull("abrir en la principal no inventa caja", principal.openSession(FONDO_CENTS).cajaId)
    }

    @Test
    fun `recupera la apertura de SU caja aunque el aparato ya este en otra`() = runTest {
        val dao = FakeCashDrawerDao()
        val almacen = AlmacenDelCierre()
        val servidor = Servidor()
        val repo = repo(dao, servidor, almacen)
        // Se abre la principal sin red…
        val prov = repo.openSession(FONDO_CENTS)
        assertNull(almacen.laCola().single { it.kind == "OPEN" }.cajaId)
        // …el aparato pasa a Barra (que ya tiene su caja abierta) antes de que la apertura suba…
        dao.sessions["srv-B"] = sesionLocal("srv-B", openedAt = haceMinutos(10), cajaId = barra)
        dao.events["ev-B"] = eventoLocal("ev-B", "srv-B", "PAY_IN", PAY_IN_CENTS, createdAt = haceMinutos(5))
        repo.cajaActual = { barra }
        // …y el SERVIDOR ya tiene la de la principal.
        servidor.rutas = mapOf(
            "/open" to (409 to """{"message":"Ya hay un turno de caja abierto en este negocio.","code":"CASH_SHIFT_ALREADY_OPEN"}"""),
            "/current" to (200 to current(sesionJson("srv-P", aperturaDelServer), null)),
        )

        repo.reproducirPendientes()

        val preguntas = servidor.pedidasA("/current").map { it.queryParameter("caja") }
        assertTrue("se preguntó por la caja de la apertura, nunca por Barra: $preguntas", preguntas.isNotEmpty() && preguntas.all { it == "PRINCIPAL" })
        assertEquals("se adoptó la de la principal", "OPEN", dao.sessions["srv-P"]?.status)
        assertNull(dao.sessions["srv-P"]?.cajaId)
        assertTrue("la apertura salió de la cola", almacen.laCola().none { it.kind == "OPEN" })
        assertTrue("la provisional se fundió en la principal", dao.sessions[prov.id]?.status != "OPEN")
        assertEquals("la de Barra no se tocó", "OPEN", dao.sessions["srv-B"]?.status)
        assertEquals(barra, dao.sessions["srv-B"]?.cajaId)
        assertEquals("srv-B", dao.events["ev-B"]?.sessionId)
    }
}
