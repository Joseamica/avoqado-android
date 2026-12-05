package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.NOTA_SE_CERRO_SOLA
import com.avoqado.pos.cashdrawer.data.DestinoDeLaOperacion
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.cashdrawer.data.clasificarRespuestaDelServer
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Task 14 (hz:de3ca3e4:D1): el cierre cierra la caja que se está CONTANDO, por su id, nunca «la abierta de la sucursal».
 *
 * - Con dos cajas abiertas en la sucursal (la principal y la de Barra), la tablet de Barra cierra la suya y la principal sigue.
 * - Si la caja contada nació sin red y a media hoja recibe su id del SERVIDOR (alias), se cierra ESA caja, no la que adopte una
 *   recarga.
 * - El cierre lleva su llave (`localId`) y el SERVIDOR dice quién cerró la caja: 200 = este cierre (también su reintento), 409
 *   `CAJA_YA_CERRADA` = otro aparato, el panel o el cierre automático, 404 = no existe. 409 y 404 son `YA_CERRADA`: la caja queda
 *   cerrada aquí sin firmar este conteo, y la cola no se atora ni reintenta para siempre.
 */
class CashDrawerCloseCajaTest {

    private val principal = "cmsrvcajaprincipal00000001"
    private val barra = "cmsrvcajabarra000000000001"

    /** Cola, avisos y alias guardados en memoria, como el `SecureStorage` real. */
    private class Almacen {
        var cola: String? = null
        var avisos: String? = null
        var alias: String? = null
        var yaCerradas: String? = null
        var porVerificar: String? = null
        val st: SecureStorage = mockk<SecureStorage>(relaxed = true).also { st ->
            every { st.venueId } returns VENUE_ID
            every { st.userId } returns "staff-1"
            every { st.userFirstName } returns "Ana"
            every { st.userLastName } returns "Ruiz"
            every { st.pendingDrawerOpsJson(any()) } answers { cola }
            every { st.setPendingDrawerOpsJson(any(), any()) } answers { cola = secondArg() }
            every { st.drawerAdoptionNoticesJson(any()) } answers { avisos }
            every { st.setDrawerAdoptionNoticesJson(any(), any()) } answers { avisos = secondArg() }
            every { st.drawerSessionAliasesJson(any()) } answers { alias }
            every { st.setDrawerSessionAliasesJson(any(), any()) } answers { alias = secondArg() }
            every { st.drawerClosedElsewhereJson(any()) } answers { yaCerradas }
            every { st.setDrawerClosedElsewhereJson(any(), any()) } answers { yaCerradas = secondArg() }
            every { st.drawerCortesPorVerificarJson(any()) } answers { porVerificar }
            every { st.setDrawerCortesPorVerificarJson(any(), any()) } answers { porVerificar = secondArg() }
        }
        fun laCola(): List<PendingDrawerOp> = cola
            ?.let { Json { ignoreUnknownKeys = true }.decodeFromString(ListSerializer(PendingDrawerOp.serializer()), it) } ?: emptyList()
    }

    /** Responde por sufijo de path con su código; lo que no está configurado truena como «sin red». Anota todo lo que salió. */
    private fun cliente(
        llamadas: MutableList<LlamadaCapturada>,
        rutas: () -> Map<String, Pair<Int, String>>,
    ): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            val path = request.url.encodedPath
            llamadas += LlamadaCapturada(path, request.body?.let { c -> okio.Buffer().also { c.writeTo(it) }.readUtf8() } ?: "")
            // Una ruta con `?query` (una página del historial) gana a la de sólo path.
            val conQuery = request.url.encodedQuery?.let { "$path?$it" } ?: path
            val configurada = (rutas().entries.firstOrNull { conQuery.endsWith(it.key) } ?: rutas().entries.firstOrNull { path.endsWith(it.key) })?.value
            llamadaFalsa().also { call ->
                if (configurada == null) {
                    every { call.execute() } throws IOException("sin red: $path")
                } else {
                    every { call.execute() } answers {
                        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(configurada.first)
                            .message(if (configurada.first in 200..299) "OK" else "Error")
                            .body(configurada.second.toResponseBody("application/json".toMediaType())).build()
                    }
                }
            }
        }
    }

    private fun repo(almacen: Almacen, client: OkHttpClient, dao: FakeCashDrawerDao) = CashDrawerRepository(
        dao = dao, secureStorage = almacen.st, client = client, pendingCashSales = sinCobrosEnCola(), conectividad = conectividadDePrueba(),
    )

    /** Una caja como la devuelve el historial: cerrada por OTRO aparato, con SU conteo. */
    private fun cerradaPorOtro(id: String, contado: Double, staff: String = "staff-2") = """
        {"id":"$id","venueId":"$VENUE_ID","deviceName":"Otra caja","status":"CLOSED",
         "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(120))}","startingAmount":1000.00,
         "closedByStaffId":"$staff","closedByName":"Otro","closedAt":"${isoDe(haceMinutos(5))}",
         "actualAmount":$contado,"overShort":0,"closingNote":null,"events":[]}
    """.trimIndent()

    private fun cierres(llamadas: List<LlamadaCapturada>) = llamadas.filter { it.path.endsWith("/cash-drawer/close") }

    // MARK: - El id contado

    @Test
    fun `cierra Barra y la principal sigue abierta`() = runTest {
        val dao = FakeCashDrawerDao()
        // La principal es la más reciente: «la abierta de la sucursal» sería ella.
        dao.insertSession(sesionLocal(principal, openedAt = haceMinutos(60)))
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120), startingAmountCents = 100_000))
        dao.insertEvent(eventoLocal("ev-principal", principal, "PAY_IN", 5_000))
        dao.insertEvent(eventoLocal("ev-barra", barra, "PAY_IN", 2_000))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()

        val cerrada = repo(almacen, cliente(llamadas) { emptyMap() }, dao).closeSession(barra, 102_000, null)

        assertEquals(barra, cerrada?.caja?.id)
        assertFalse(cerrada!!.laCerroOtroAparato)
        assertEquals("CLOSED", dao.getSession(barra)?.status)
        assertEquals(102_000, dao.getSession(barra)?.actualAmountCents)
        assertEquals("la principal sigue abierta", "OPEN", dao.getSession(principal)?.status)
        assertNull(dao.getSession(principal)?.actualAmountCents)
        assertEquals("la principal conserva sus eventos", listOf("ev-principal"), dao.getSessionEvents(principal).map { it.id })
        val cierreEncolado = almacen.laCola().single { it.kind == "CLOSE" }
        assertEquals("el CLOSE encolado es el de Barra", barra, cierreEncolado.sessionId)
        assertTrue("el POST lleva el id de Barra: ${cierres(llamadas)}", cierres(llamadas).single().body.contains("\"sessionId\":\"$barra\""))
    }

    /** Codex r1 #12: a media hoja el sondeo trae OTRA caja abierta; se cierra la que se contó, no la nueva. */
    @Test
    fun `si cambia la caja mostrada mientras se cuenta se cierra la que se conto`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val contada = barra // la hoja fija este id al abrirse
        // Llega por el sondeo otra caja abierta, más reciente.
        dao.insertSession(sesionLocal(principal, openedAt = haceMinutos(1)))
        val almacen = Almacen()

        repo(almacen, cliente(mutableListOf()) { emptyMap() }, dao).closeSession(contada, 450_000, null)

        assertEquals("CLOSED", dao.getSession(barra)?.status)
        assertEquals("OPEN", dao.getSession(principal)?.status)
        assertEquals(listOf(barra), almacen.laCola().filter { it.kind == "CLOSE" }.map { it.sessionId })
    }

    /**
     * Para D6: la caja contada nació sin red (id local) y a media hoja el SERVIDOR confirma su apertura (alias local → servidor).
     * El cierre usa esa MISMA caja por el alias, nunca la abierta que adopte una recarga.
     */
    @Test
    fun `el id contado no cambia aunque la caja nacio sin red`() = runTest {
        val dao = FakeCashDrawerDao()
        val almacen = Almacen()
        var hayRed = false
        val rutas = mutableMapOf<String, Pair<Int, String>>()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, cliente(llamadas) { if (hayRed) rutas else emptyMap() }, dao)
        val contada = repo.openSession(100_000).id // la hoja de cierre se abre aquí: fija el id LOCAL
        val llave = almacen.laCola().first { it.kind == "OPEN" && it.sessionId == contada }.localId!!

        // A media hoja vuelve la red y el servidor confirma ESTA apertura.
        hayRed = true
        rutas["/cash-drawer/open"] = 201 to sesionJson("srv-1", cajaCreada = true, localId = llave, startingAmount = 1000.00)
        repo.reproducirPendientes()
        assertEquals("srv-1", repo.idDeCajaParaElServidor(contada))
        // Y una recarga adopta además otra caja abierta, más reciente.
        dao.insertSession(sesionLocal("srv-OTRA", openedAt = haceMinutos(1)))
        hayRed = false

        val cerrada = repo.closeSession(contada, 100_000, null)

        assertEquals("se cerró la caja contada, por su alias", "srv-1", cerrada?.caja?.id)
        assertEquals("CLOSED", dao.getSession("srv-1")?.status)
        assertEquals("la otra sigue abierta", "OPEN", dao.getSession("srv-OTRA")?.status)
        assertEquals(listOf("srv-1"), almacen.laCola().filter { it.kind == "CLOSE" }.map { it.sessionId })
    }

    // MARK: - Ronda 3: el SERVIDOR dice quién cerró la caja (contrato del cierre con llave, hz:de3ca3e4:D1)

    private val noHayCaja = 404 to """{"success":false,"message":"No hay una caja abierta"}"""

    /** El 409 del contrato (v3): la cerró otro (aparato, panel o cierre automático); sin importes. */
    private fun yaCerrada(id: String, automatico: Boolean = false) = 409 to """
        {"success":false,"code":"CAJA_YA_CERRADA","message":"Esta caja ya se cerró en otro aparato o desde el panel",
         "corte":{"sessionId":"$id","closedAt":"${isoDe(haceMinutos(3))}","cierreAutomatico":$automatico}}
    """.trimIndent()

    /** El 200 del contrato: la caja tal como quedó con NUESTRO conteo (también el reintento idempotente del mismo cierre). */
    private fun cerradaConNuestroConteo(id: String, contado: Double) =
        200 to """{"success":true,"data":${cerradaPorOtro(id, contado, staff = "staff-1")}}"""

    private fun llaveDe(cuerpo: String) = Regex("\"localId\":\"([^\"]+)\"").find(cuerpo)?.groupValues?.get(1)

    @Test
    fun `clasificacion del cierre con llave`() {
        assertEquals(DestinoDeLaOperacion.YA_CERRADA, clasificarRespuestaDelServer("CLOSE", 409, "CAJA_YA_CERRADA"))
        assertEquals("404 = la caja no existe: tampoco se reintenta", DestinoDeLaOperacion.YA_CERRADA, clasificarRespuestaDelServer("CLOSE", 404))
        assertEquals("otro 409 del cierre, como hoy", DestinoDeLaOperacion.RECHAZADA, clasificarRespuestaDelServer("CLOSE", 409, "OTRA_COSA"))
        assertEquals("otro aparato la está cerrando: reintentar", DestinoDeLaOperacion.REINTENTAR, clasificarRespuestaDelServer("CLOSE", 409, "SHIFT_CLOSE_IN_PROGRESS"))
        assertEquals("un movimiento con 409 CAJA_YA_CERRADA no es un cierre", DestinoDeLaOperacion.RECHAZADA, clasificarRespuestaDelServer("PAY_OUT", 409, "CAJA_YA_CERRADA"))
        assertEquals("un movimiento con 404 se sigue reintentando", DestinoDeLaOperacion.REINTENTAR, clasificarRespuestaDelServer("PAY_OUT", 404))
        assertEquals(DestinoDeLaOperacion.CONFIRMADA, clasificarRespuestaDelServer("CLOSE", 200))
    }

    /**
     * Un aparato sin red sigue viendo abierta una caja que otro aparato ya cerró: la cierra aquí (no tiene cómo saberlo). Al
     * volver la red el servidor contesta 409 `CAJA_YA_CERRADA`: la caja queda cerrada SIN firmar este conteo, el cierre sale de la
     * cola (no la atora ni se reintenta) y la pantalla lo puede leer.
     */
    @Test
    fun `sin red se cierra en local y al volver la red recibe YA_CERRADA`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        var hayRed = false
        val llamadas = mutableListOf<LlamadaCapturada>()
        val conRed = mapOf(
            "/cash-drawer/close" to yaCerrada(barra),
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4700.00)}]}"""),
        )
        val repo = repo(almacen, cliente(llamadas) { if (hayRed) conRed else emptyMap() }, dao)

        val cerrada = repo.closeSession(barra, 480_000, "conteo")
        assertEquals("sin red se cierra en local", "CLOSED", cerrada?.caja?.status)
        assertFalse("sin red todavía no se sabe", cerrada!!.laCerroOtroAparato)
        assertTrue(repo.tieneCierrePendiente(barra))
        assertFalse("sin red todavía no se sabe", repo.laCerroOtroAparato(barra))

        // Vuelve la red y la pasada normal reproduce la cola Y trae el historial, que reescribe la fila con el corte del otro aparato.
        hayRed = true
        assertTrue(repo.syncFromApi())

        assertFalse("el cierre sale de la cola", repo.tieneCierrePendiente(barra))
        assertTrue(repo.operacionesRechazadas().isEmpty())
        assertEquals("CLOSED", dao.getSession(barra)!!.status)
        assertEquals("la fila trae el corte del otro aparato", 470_000, dao.getSession(barra)!!.actualAmountCents)
        assertTrue("la marca dura aunque el historial reescriba la fila", repo.laCerroOtroAparato(barra))
        assertTrue("el cierre llevó su llave", llaveDe(cierres(llamadas).first().body) != null)

        val antes = cierres(llamadas).size
        repo.syncFromApi()
        assertEquals("no se reintenta para siempre", antes, cierres(llamadas).size)
        assertTrue("la marca sigue tras otra pasada", repo.laCerroOtroAparato(barra))
        assertEquals("el cajero no estaba en la hoja: el aviso queda por ver", listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
        assertEquals("leerlo no lo marca visto", listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
        repo.marcarAvisoVisto(barra)
        assertTrue("visto sólo al cerrarlo", repo.avisosDeCajaYaCerradaSinVer().isEmpty())
    }

    /**
     * Codex t14 r2 #6: el sondeo (D9) ya marcó cerrada la caja contada. Eso NO es «la cerró otro aparato»: el cierre se manda igual
     * y lo decide el SERVIDOR. Sin red no hay marca; con el 409, sí.
     */
    @Test
    fun `la caja que el sondeo vio cerrada se manda igual y la marca sale del 409`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        dao.insertSession(sesionLocal(principal, openedAt = haceMinutos(1)))
        dao.marcarCerradaEnOtroAparato(barra, haceMinutos(1), "Cerrada en otro aparato")
        val almacen = Almacen()
        var hayRed = false
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, cliente(llamadas) { if (hayRed) mapOf("/cash-drawer/close" to yaCerrada(barra)) else emptyMap() }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)

        assertEquals("devuelve la caja", barra, cierre?.caja?.id)
        assertFalse("la fila diciendo CLOSED no es una marca", cierre!!.laCerroOtroAparato)
        assertFalse(repo.laCerroOtroAparato(barra))
        assertTrue("el cierre queda en la cola para que decida el servidor", repo.tieneCierrePendiente(barra))
        assertEquals("OPEN", dao.getSession(principal)?.status)

        val sinRed = cierres(llamadas).size
        hayRed = true
        repo.reproducirPendientes()

        assertTrue("el servidor dijo 409: ahora sí", repo.laCerroOtroAparato(barra))
        assertFalse(repo.tieneCierrePendiente(barra))
        assertEquals(listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
        assertEquals("un solo POST con red", 1, cierres(llamadas).size - sinRed)
        repo.reproducirPendientes()
        assertEquals("y no se repite", 1, cierres(llamadas).size - sinRed)
    }

    /** D9 por el alias: la caja contada es la LOCAL, el sondeo ya marcó cerrada su caja del servidor y el SERVIDOR dice 409. */
    @Test
    fun `la caja contada que ya cerro otro aparato se encuentra por su alias`() = runTest {
        val dao = FakeCashDrawerDao()
        val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        dao.marcarCerradaEnOtroAparato(barra, haceMinutos(1), "Cerrada en otro aparato")
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, cliente(llamadas) { mapOf("/cash-drawer/close" to yaCerrada(barra)) }, dao)
        repo.guardarAliasDeCaja(local, barra)

        val cierre = repo.closeSession(local, 480_000, null)

        assertEquals(barra, cierre?.caja?.id)
        assertTrue(cierre!!.laCerroOtroAparato)
        assertTrue("también por el id local", repo.laCerroOtroAparato(local))
        assertTrue(cierres(llamadas).single().body.contains("\"sessionId\":\"$barra\""))
        assertTrue(almacen.laCola().none { it.kind == "CLOSE" })
    }

    /** Codex t14 r2 #6: una provisional archivada por la fusión (el servidor nunca la conoció) no es «cerrada por otro aparato». */
    @Test
    fun `una provisional archivada por la fusion no se marca como cierre ajeno`() = runTest {
        val dao = FakeCashDrawerDao()
        val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
        dao.insertSession(sesionLocal(local, openedAt = haceMinutos(30)).copy(
            status = "CLOSED", closedAt = haceMinutos(1), closingNote = "Fusionada con la caja del server $barra",
        ))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, cliente(llamadas) { mapOf("/cash-drawer/close" to yaCerrada(barra)) }, dao)

        val cierre = repo.closeSession(local, 480_000, null)

        assertNull("la pantalla pide revisar y volver a contar", cierre)
        assertFalse(repo.laCerroOtroAparato(local))
        assertTrue(repo.avisosDeCajaYaCerradaSinVer().isEmpty())
        assertTrue("no se manda nada", cierres(llamadas).isEmpty())
        assertTrue(almacen.laCola().none { it.kind == "CLOSE" })
    }

    /** Con red: el 409 sale como desenlace del cierre mismo. */
    @Test
    fun `con red el 409 sale como desenlace del cierre`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val repo = repo(almacen, cliente(mutableListOf()) { mapOf("/cash-drawer/close" to yaCerrada(barra)) }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)!!

        assertTrue(cierre.laCerroOtroAparato)
        assertFalse(repo.tieneCierrePendiente(barra))
        assertFalse(repo.seCerroSola(barra))
        assertEquals("CLOSED", dao.getSession(barra)?.status)
        assertNull("sin conteo inventado", dao.getSession(barra)?.actualAmountCents)
        assertEquals(CorteTicketBuilder.SIN_CONTEO_CERRO_OTRO, CorteTicketBuilder.textoSinConteo(repo.laCerroOtroAparato(barra) && !repo.seCerroSola(barra)))
    }

    /** El 409 con `cierreAutomatico`: la cerró el SERVIDOR solo. «Sin conteo» a secas, nunca «la cerró otro aparato» (Codex t14 r2 #7). */
    @Test
    fun `409 de un cierre automatico se marca como cerrada sola`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val repo = repo(almacen, cliente(mutableListOf()) { mapOf("/cash-drawer/close" to yaCerrada(barra, automatico = true)) }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)!!

        assertTrue("el conteo tampoco se guardó", cierre.laCerroOtroAparato)
        assertTrue(repo.seCerroSola(barra))
        assertEquals(NOTA_SE_CERRO_SOLA, dao.getSession(barra)?.closingNote)
        assertEquals(CorteTicketBuilder.SIN_CONTEO, CorteTicketBuilder.textoSinConteo(repo.laCerroOtroAparato(barra) && !repo.seCerroSola(barra)))
        assertEquals(listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
    }

    /** 404: la caja no existe en la sucursal. YA_CERRADA sin corte, y la cola no la reintenta para siempre. */
    @Test
    fun `404 la caja no existe sale de la cola`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, cliente(llamadas) { mapOf("/cash-drawer/close" to noHayCaja) }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)!!
        repo.reproducirPendientes()

        assertTrue(cierre.laCerroOtroAparato)
        assertFalse(repo.tieneCierrePendiente(barra))
        assertFalse(repo.seCerroSola(barra))
        assertEquals("un solo POST", 1, cierres(llamadas).size)
        assertTrue("sin pedir el historial", llamadas.none { it.path.endsWith("/cash-drawer/history") })
    }

    /** Cualquier otro 409 del cierre se queda como hoy: rechazo visible, sin marca de «ya cerrada». */
    @Test
    fun `otro 409 del cierre se queda como hoy`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val repo = repo(almacen, cliente(mutableListOf()) { mapOf("/cash-drawer/close" to (409 to """{"success":false,"code":"OTRA_COSA"}""")) }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)!!

        assertFalse(cierre.laCerroOtroAparato)
        assertFalse(repo.laCerroOtroAparato(barra))
        assertTrue(repo.operacionesRechazadas().isNotEmpty())
    }

    /** #3: el cierre quedó en la cola con el id PROVISIONAL, pero la caja ya tiene alias: sale con el del servidor (y sin llave, si es viejo). */
    @Test
    fun `el cierre encolado con el id provisional sale con el del servidor`() = runTest {
        val dao = FakeCashDrawerDao()
        val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, cliente(llamadas) { mapOf("/cash-drawer/close" to (200 to "{}")) }, dao)
        repo.guardarAliasDeCaja(local, barra)
        almacen.cola = Json.encodeToString(
            ListSerializer(PendingDrawerOp.serializer()),
            listOf(PendingDrawerOp("CLOSE", local, 480_000, null, null, haceMinutos(1))),
        )

        repo.reproducirPendientes()

        assertTrue("el POST lleva el id del servidor: ${cierres(llamadas)}", cierres(llamadas).single().body.contains("\"sessionId\":\"$barra\""))
        assertNull("un cierre viejo (encolado antes de la llave) sale sin ella", llaveDe(cierres(llamadas).single().body))
        assertFalse(repo.tieneCierrePendiente(local))
    }

    /** Un cierre viejo SIN llave (encolado antes de esta versión) con 404: como en develop, sale de la cola con su conteo, sin marca ni aviso. */
    @Test
    fun `cierre viejo sin llave con 404 sale de la cola sin marca ni aviso`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)).copy(status = "CLOSED", closedAt = haceMinutos(2), actualAmountCents = 480_000))
        val almacen = Almacen()
        val repo = repo(almacen, cliente(mutableListOf()) { mapOf("/cash-drawer/close" to noHayCaja) }, dao)
        almacen.cola = Json.encodeToString(
            ListSerializer(PendingDrawerOp.serializer()),
            listOf(PendingDrawerOp("CLOSE", barra, 480_000, null, null, haceMinutos(1))),
        )

        repo.reproducirPendientes()

        assertFalse("sale de la cola", repo.tieneCierrePendiente(barra))
        assertTrue(repo.operacionesRechazadas().isEmpty())
        assertFalse("sin marca", repo.laCerroOtroAparato(barra))
        assertTrue("sin aviso", repo.avisosDeCajaYaCerradaSinVer().isEmpty())
        assertEquals("se conserva el conteo local", 480_000, dao.getSession(barra)?.actualAmountCents)
    }

    /** Codex t14 r2 #5: un ingreso encolado con el id provisional sale con el del servidor. */
    @Test
    fun `el ingreso encolado con el id provisional sale con el del servidor`() = runTest {
        val dao = FakeCashDrawerDao()
        val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, cliente(llamadas) { mapOf("/cash-drawer/pay-in" to (201 to "{}")) }, dao)
        repo.guardarAliasDeCaja(local, barra)
        almacen.cola = Json.encodeToString(
            ListSerializer(PendingDrawerOp.serializer()),
            listOf(PendingDrawerOp("PAY_IN", local, 5_000, null, "llave-ingreso", haceMinutos(1))),
        )

        repo.reproducirPendientes()

        val ingreso = llamadas.single { it.path.endsWith("/cash-drawer/pay-in") }
        assertTrue("el POST lleva el id del servidor: $ingreso", ingreso.body.contains("\"sessionId\":\"$barra\""))
    }

    /** #4: la caja recibe su id del servidor a media corrida del cierre: el corte se arma con la fila resuelta por alias. */
    @Test
    fun `el corte sale de la fila resuelta por alias`() = runTest {
        val dao = FakeCashDrawerDao()
        val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
        dao.insertSession(sesionLocal(local, openedAt = haceMinutos(30)))
        val almacen = Almacen()
        lateinit var repo: CashDrawerRepository
        repo = repo(almacen, cliente(mutableListOf()) {
            // La sincronización confirma la apertura justo ahora: la fila pasa al id del servidor.
            runBlocking {
                if (dao.getSession(barra) == null) {
                    val fila = dao.getSession(local)!!
                    dao.insertSession(fila.copy(id = barra))
                    repo.guardarAliasDeCaja(local, barra)
                }
            }
            emptyMap()
        }, dao)

        val cierre = repo.closeSession(local, 480_000, null)

        assertEquals("el corte es el de la caja del servidor", barra, cierre?.caja?.id)
    }

    // MARK: - Con un servidor de verdad (MockWebServer) que contesta el contrato

    /** El cliente con la base de la app, reescrita hacia [servidor]. */
    private fun clienteHacia(servidor: MockWebServer): OkHttpClient {
        val destino = servidor.url("/")
        // Sin el reintento propio de OkHttp: aquí se prueba el de la cola (la respuesta perdida la reintenta ella, con la misma llave).
        return OkHttpClient.Builder()
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val url = chain.request().url.newBuilder().scheme(destino.scheme).host(destino.host).port(destino.port).build()
                chain.proceed(chain.request().newBuilder().url(url).build())
            }
            .build()
    }

    /** El servidor de prueba: [cierres] contesta cada `POST /close` en orden; lo demás «sin red». */
    private fun servidorConCierres(vararg cierres: MockResponse) = MockWebServer().apply {
        val fila = java.util.concurrent.LinkedBlockingQueue(cierres.toList())
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path?.substringBefore('?')?.endsWith("/cash-drawer/close") == true) fila.poll() ?: MockResponse().setResponseCode(500)
                else MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
        }
        start()
    }

    private fun respuesta(par: Pair<Int, String>) = MockResponse().setResponseCode(par.first).setBody(par.second)

    private fun cuerposDeCierre(servidor: MockWebServer): List<String> = buildList {
        while (true) {
            val r = servidor.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
            if (r.path?.substringBefore('?')?.endsWith("/cash-drawer/close") == true) add(r.body.readUtf8())
        }
    }

    @Test
    fun `MockWebServer el cierre lleva su llave y el 200 lo confirma con el corte del servidor`() = runBlocking {
        servidorConCierres(respuesta(cerradaConNuestroConteo(barra, 4800.00))).use { servidor ->
            val dao = FakeCashDrawerDao()
            dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
            val repo = repo(Almacen(), clienteHacia(servidor), dao)

            val cierre = repo.closeSession(barra, 480_000, "conteo")!!

            val llave = dao.getSessionEvents(barra).last { it.type == "CLOSE" }.id
            assertEquals("la llave es el id del evento CLOSE", llave, llaveDe(cuerposDeCierre(servidor).single()))
            assertFalse(cierre.laCerroOtroAparato)
            assertFalse(repo.tieneCierrePendiente(barra))
            assertTrue(repo.avisosDeCajaYaCerradaSinVer().isEmpty())
            assertEquals("CLOSED", dao.getSession(barra)?.status)
            assertEquals(480_000, dao.getSession(barra)?.actualAmountCents)
        }
    }

    /** Respuesta perdida: el reintento lleva la MISMA llave y el SERVIDOR contesta 200 (idempotente). Sin aviso, sin adivinar. */
    @Test
    fun `MockWebServer respuesta perdida el reintento con la misma llave recibe 200`() = runBlocking {
        servidorConCierres(
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            respuesta(cerradaConNuestroConteo(barra, 4800.00)),
        ).use { servidor ->
            val dao = FakeCashDrawerDao()
            dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
            val repo = repo(Almacen(), clienteHacia(servidor), dao)

            val cierre = repo.closeSession(barra, 480_000, null)!!
            assertTrue("se perdió la respuesta: sigue en cola", repo.tieneCierrePendiente(barra))
            assertFalse(cierre.laCerroOtroAparato)

            repo.reproducirPendientes()

            val cuerpos = cuerposDeCierre(servidor)
            assertEquals(2, cuerpos.size)
            assertEquals("la misma llave en el reintento", llaveDe(cuerpos[0]), llaveDe(cuerpos[1]))
            assertFalse(repo.tieneCierrePendiente(barra))
            assertFalse(repo.laCerroOtroAparato(barra))
            assertTrue(repo.avisosDeCajaYaCerradaSinVer().isEmpty())
        }
    }

    @Test
    fun `MockWebServer 409 de otro aparato deja la marca y el texto de siempre`() = runBlocking {
        servidorConCierres(respuesta(yaCerrada(barra))).use { servidor ->
            val dao = FakeCashDrawerDao()
            dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
            val repo = repo(Almacen(), clienteHacia(servidor), dao)

            val cierre = repo.closeSession(barra, 480_000, null)!!

            assertTrue(cierre.laCerroOtroAparato)
            assertFalse(repo.seCerroSola(barra))
            assertFalse(repo.tieneCierrePendiente(barra))
            assertEquals(listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
        }
    }

    @Test
    fun `MockWebServer 409 de un cierre automatico dice que se cerro sola`() = runBlocking {
        servidorConCierres(respuesta(yaCerrada(barra, automatico = true))).use { servidor ->
            val dao = FakeCashDrawerDao()
            dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
            val repo = repo(Almacen(), clienteHacia(servidor), dao)

            val cierre = repo.closeSession(barra, 480_000, null)!!

            assertTrue(cierre.laCerroOtroAparato)
            assertTrue(repo.seCerroSola(barra))
            assertEquals(CorteTicketBuilder.SIN_CONTEO, CorteTicketBuilder.textoSinConteo(repo.laCerroOtroAparato(barra) && !repo.seCerroSola(barra)))
        }
    }

    @Test
    fun `MockWebServer 404 es YA_CERRADA sin corte y sale de la cola`() = runBlocking {
        servidorConCierres(respuesta(noHayCaja)).use { servidor ->
            val dao = FakeCashDrawerDao()
            dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
            val repo = repo(Almacen(), clienteHacia(servidor), dao)

            val cierre = repo.closeSession(barra, 480_000, null)!!
            repo.reproducirPendientes()

            assertTrue(cierre.laCerroOtroAparato)
            assertFalse(repo.tieneCierrePendiente(barra))
            assertNull(dao.getSession(barra)?.actualAmountCents)
            assertEquals("un solo POST: no hay reintento eterno", 1, cuerposDeCierre(servidor).size)
        }
    }

    // MARK: - Ronda 3c: contrato v3 del SERVIDOR (409 y 200 de reintento SIN importes ni `shiftId`)

    /** El 409 v3 tal cual: sólo quién/cuándo; la verdad del corte llega después por el historial. */
    @Test
    fun `409 v3 sin importes se cierra sin conteo y sin faltante`() = runBlocking {
        servidorConCierres(respuesta(yaCerrada(barra))).use { servidor ->
            val dao = FakeCashDrawerDao()
            dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
            val repo = repo(Almacen(), clienteHacia(servidor), dao)

            val cierre = repo.closeSession(barra, 480_000, null)!!

            assertTrue(cierre.laCerroOtroAparato)
            assertFalse(repo.tieneCierrePendiente(barra))
            val fila = dao.getSession(barra)!!
            assertEquals("CLOSED", fila.status)
            assertNull("sin conteo", fila.actualAmountCents)
            assertNull("sin faltante inventado", fila.overShortCents)
            assertTrue("el historial dice «Sin conteo»", CorteTicketBuilder.sinConteo(fila))
        }
    }

    /** Un 409 al que le falta hasta `corte`: no truena, sigue siendo YA_CERRADA y no se dice «se cerró sola». */
    @Test
    fun `409 sin corte no truena`() = runBlocking {
        servidorConCierres(respuesta(409 to """{"success":false,"code":"CAJA_YA_CERRADA"}""")).use { servidor ->
            val dao = FakeCashDrawerDao()
            dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
            val repo = repo(Almacen(), clienteHacia(servidor), dao)

            assertTrue(repo.closeSession(barra, 480_000, null)!!.laCerroOtroAparato)
            assertFalse(repo.seCerroSola(barra))
            assertFalse(repo.tieneCierrePendiente(barra))
        }
    }

    /**
     * Respuesta perdida y reintento con la misma llave: el 200 v3 trae sólo `{sessionId, status, closedAt, reintento}`, sin importes
     * ni `shiftId`. La caja queda confirmada con SU conteo local, sin aviso. También si el 200 llega sin el sobre `data`.
     */
    @Test
    fun `200 v3 del reintento confirma el conteo local`() = runBlocking {
        val reintento = """{"sessionId":"$barra","status":"CLOSED","closedAt":"${isoDe(haceMinutos(1))}","reintento":true}"""
        for (cuerpo in listOf("""{"success":true,"data":$reintento}""", reintento)) {
            servidorConCierres(
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
                respuesta(200 to cuerpo),
            ).use { servidor ->
                val dao = FakeCashDrawerDao()
                dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
                val repo = repo(Almacen(), clienteHacia(servidor), dao)

                repo.closeSession(barra, 480_000, "conteo")
                assertTrue(repo.tieneCierrePendiente(barra))
                repo.reproducirPendientes()

                val cuerpos = cuerposDeCierre(servidor)
                assertEquals(2, cuerpos.size)
                assertEquals("la misma llave", llaveDe(cuerpos[0]), llaveDe(cuerpos[1]))
                assertFalse(repo.tieneCierrePendiente(barra))
                assertFalse(repo.laCerroOtroAparato(barra))
                assertTrue(repo.avisosDeCajaYaCerradaSinVer().isEmpty())
                val fila = dao.getSession(barra)!!
                assertEquals("CLOSED", fila.status)
                assertEquals("el conteo local se conserva", 480_000, fila.actualAmountCents)
                assertEquals("conteo", fila.closingNote)
            }
        }
    }

    // MARK: - Ronda 4 (Codex llave r3)

    private fun reintentoCorto(id: String) =
        200 to """{"success":true,"data":{"sessionId":"$id","status":"CLOSED","closedAt":"${isoDe(haceMinutos(1))}","reintento":true}}"""

    /** #2: el 200 corto saca el cierre de la cola, pero el corte sigue «por confirmar» mientras /history no conteste. */
    @Test
    fun `r4 2 el 200 corto deja el corte por confirmar hasta que el historial contesta`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        // `/current` contesta (sin saber): si truena, `syncFromApi` no llega al historial.
        val rutas = mutableMapOf<String, Pair<Int, String>>()
        val repo = repo(Almacen(), cliente(mutableListOf()) { rutas }, dao)

        repo.closeSession(barra, 480_000, null) // se pierde: sin red
        rutas["/cash-drawer/current"] = 503 to ""
        rutas["/cash-drawer/close"] = reintentoCorto(barra)
        repo.syncFromApi() // el reintento recibe el 200 corto; /history no contesta

        assertFalse("el cierre ya salió de la cola", repo.tieneCierrePendiente(barra))
        assertTrue("pero su corte sigue por confirmar", repo.cortePorVerificar(barra))
        assertTrue(barra in repo.cortesPorVerificar())
        assertEquals("el conteo local se conserva", 480_000, dao.getSession(barra)?.actualAmountCents)

        rutas["/cash-drawer/history"] = 200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4800.00, staff = "staff-1")}]}"""
        repo.syncFromApi()

        assertFalse("con el corte oficial deja de estar por confirmar", repo.cortePorVerificar(barra))
    }

    /** Un `FakeCashDrawerDao` cuyo proceso «muere» en la siguiente escritura de una caja. */
    private class DaoQueMuere : FakeCashDrawerDao() {
        var morir = false
        override suspend fun updateSession(session: com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity) {
            if (morir) { morir = false; throw IllegalStateException("el proceso murió") }
            super.updateSession(session)
        }
    }

    /**
     * #4, primer orden: el proceso muere DESPUÉS de encolar el cierre y ANTES de cerrar la caja en Room. Queda algo que mandar; al
     * volver, la cajera cuenta otra vez y la sincronización termina ESE cierre: una sola llave, nunca un segundo cierre.
     */
    @Test
    fun `r4 4 muere entre encolar y cerrar en local y se termina el mismo cierre`() = runTest {
        val dao = DaoQueMuere()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val rutas = mutableMapOf<String, Pair<Int, String>>()
        dao.morir = true

        runCatching { repo(almacen, cliente(llamadas) { rutas }, dao).closeSession(barra, 480_000, null) }

        val encolado = almacen.laCola().single { it.kind == "CLOSE" }
        assertEquals("OPEN", dao.getSession(barra)?.status)
        assertTrue("murió antes de tocar la red", cierres(llamadas).isEmpty())

        // La app vuelve a abrir, sin red: la cajera ve la caja abierta y cuenta otra vez.
        val repo = repo(almacen, cliente(llamadas) { rutas }, dao)
        repo.closeSession(barra, 470_000, null)
        assertEquals("CLOSED", dao.getSession(barra)?.status)
        assertEquals("se termina el cierre que ya estaba encolado", 480_000, dao.getSession(barra)?.actualAmountCents)
        assertEquals(encolado.localId, almacen.laCola().single { it.kind == "CLOSE" }.localId)

        rutas["/cash-drawer/close"] = cerradaConNuestroConteo(barra, 4800.00)
        repo.reproducirPendientes()

        assertEquals("una sola llave en todo el camino", setOf(encolado.localId), cierres(llamadas).map { llaveDe(it.body) }.toSet())
        assertFalse(repo.tieneCierrePendiente(barra))
        assertFalse(repo.laCerroOtroAparato(barra))
        assertEquals(480_000, dao.getSession(barra)?.actualAmountCents)
    }

    /** #4, mismo orden, sin que nadie vuelva a contar: la siguiente sincronización cierra la caja en Room con lo encolado. */
    @Test
    fun `r4 4 muere entre encolar y cerrar en local y la sincronizacion cierra la caja`() = runTest {
        val dao = DaoQueMuere()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val rutas = mutableMapOf<String, Pair<Int, String>>()
        dao.morir = true
        runCatching { repo(almacen, cliente(llamadas) { rutas }, dao).closeSession(barra, 480_000, null) }
        val llave = almacen.laCola().single { it.kind == "CLOSE" }.localId

        // El primer envío sí había llegado (otra corrida) y se perdió la respuesta: el SERVIDOR contesta el 200 corto.
        rutas["/cash-drawer/close"] = reintentoCorto(barra)
        repo(almacen, cliente(llamadas) { rutas }, dao).reproducirPendientes()

        val fila = dao.getSession(barra)!!
        assertEquals("CLOSED", fila.status)
        assertEquals(480_000, fila.actualAmountCents)
        assertTrue("su evento CLOSE lleva la llave", dao.getSessionEvents(barra).any { it.type == "CLOSE" && it.id == llave })
        assertEquals(1, cierres(llamadas).size)
        assertTrue(almacen.laCola().isEmpty())
    }

    /** #4, segundo orden: muere DESPUÉS de cerrar en local y antes de que el POST salga. La cola lo reenvía con la misma llave. */
    @Test
    fun `r4 4 muere tras cerrar en local y la cola lo reenvia`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val rutas = mutableMapOf<String, Pair<Int, String>>()
        repo(almacen, cliente(llamadas) { rutas }, dao).closeSession(barra, 480_000, null) // sin red: el POST no sale

        rutas["/cash-drawer/close"] = cerradaConNuestroConteo(barra, 4800.00)
        repo(almacen, cliente(llamadas) { rutas }, dao).reproducirPendientes()

        assertEquals(1, cierres(llamadas).map { llaveDe(it.body) }.toSet().size)
        assertTrue(almacen.laCola().isEmpty())
        assertEquals(480_000, dao.getSession(barra)?.actualAmountCents)
    }

    /** #5: la marca avisa a quien la observe en cuanto nace (la pantalla de Caja la mira con el corte abierto). */
    @Test
    fun `r4 5 la marca nueva avisa a quien la observa`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val rutas = mutableMapOf<String, Pair<Int, String>>()
        val repo = repo(Almacen(), cliente(mutableListOf()) { rutas }, dao)
        repo.closeSession(barra, 480_000, null) // sin red
        val antes = repo.cambiosEnCajasYaCerradas.value

        rutas["/cash-drawer/close"] = yaCerrada(barra)
        repo.reproducirPendientes()

        assertTrue(repo.cambiosEnCajasYaCerradas.value > antes)
        assertNull("la fila ya no trae el conteo de la cajera", dao.getSession(barra)?.actualAmountCents)
    }

    /** #6: el historial trae el corte oficial de la caja con la marca: se ve el conteo oficial, no «Sin conteo». */
    @Test
    fun `r4 6 el historial trae el conteo oficial de la caja con la marca`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val rutas = mutableMapOf<String, Pair<Int, String>>("/cash-drawer/close" to yaCerrada(barra), "/cash-drawer/current" to (503 to ""))
        val repo = repo(Almacen(), cliente(mutableListOf()) { rutas }, dao)
        repo.closeSession(barra, 480_000, null)

        rutas["/cash-drawer/history"] = 200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4750.00)}]}"""
        repo.syncFromApi()

        assertTrue("la marca sigue", repo.laCerroOtroAparato(barra))
        assertEquals("el conteo oficial", 475_000, dao.getSession(barra)?.actualAmountCents)
        assertFalse(CorteTicketBuilder.sinConteo(dao.getSession(barra)!!))
    }

    /** #4 (Codex t14 r1): la marca durable se guarda ANTES de sacar el cierre de la cola. */
    @Test
    fun `la marca se guarda antes de sacar el cierre de la cola`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        var marcaAlSacarElCierre: String? = "sin sacar"
        every { almacen.st.setPendingDrawerOpsJson(any(), any()) } answers {
            val antes = almacen.laCola().any { it.kind == "CLOSE" }
            almacen.cola = secondArg()
            if (antes && almacen.laCola().none { it.kind == "CLOSE" }) marcaAlSacarElCierre = almacen.yaCerradas
        }
        val repo = repo(almacen, cliente(mutableListOf()) { mapOf("/cash-drawer/close" to yaCerrada(barra)) }, dao)

        repo.closeSession(barra, 480_000, null)

        assertTrue("al sacar el cierre la marca ya estaba guardada: $marcaAlSacarElCierre", marcaAlSacarElCierre?.contains(barra) == true)
    }
}
