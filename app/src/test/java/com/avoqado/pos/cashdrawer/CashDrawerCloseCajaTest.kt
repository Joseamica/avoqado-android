package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CAJAS_POR_PAGINA_DEL_HISTORIAL
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.DestinoDeLaOperacion
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.cashdrawer.data.clasificarRespuestaDelServer
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
 * - El 404 de un CIERRE es «esa caja ya la cerró otro aparato» (`YA_CERRADA`), no un cierre bueno: la caja queda cerrada aquí sin
 *   firmar este conteo, y la cola no se atora ni reintenta para siempre.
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

    // MARK: - 404: ya estaba cerrada

    @Test
    fun `404 ya estaba cerrada no es un cierre bueno`() {
        assertEquals(DestinoDeLaOperacion.YA_CERRADA, clasificarRespuestaDelServer("CLOSE", 404))
        assertEquals("un movimiento con 404 se sigue reintentando", DestinoDeLaOperacion.REINTENTAR, clasificarRespuestaDelServer("PAY_OUT", 404))
        assertEquals(DestinoDeLaOperacion.CONFIRMADA, clasificarRespuestaDelServer("CLOSE", 200))
    }

    /**
     * Un aparato sin red sigue viendo abierta una caja que otro aparato ya cerró: la cierra aquí (no tiene cómo saberlo). Al
     * volver la red el servidor contesta 404: la caja queda cerrada SIN firmar este conteo, el cierre sale de la cola (no la
     * atora ni se reintenta) y la pantalla lo puede leer.
     */
    @Test
    fun `sin red se cierra en local y al volver la red recibe YA_CERRADA`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        var hayRed = false
        val llamadas = mutableListOf<LlamadaCapturada>()
        val noHayCaja = 404 to """{"success":false,"message":"No hay una caja abierta"}"""
        val conRed = mapOf(
            "/cash-drawer/close" to noHayCaja,
            "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            "/cash-drawer/history" to (200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4700.00)}]}"""),
        )
        val repo = repo(almacen, cliente(llamadas) { if (hayRed) conRed else emptyMap() }, dao)

        val cerrada = repo.closeSession(barra, 480_000, "conteo")
        assertEquals("sin red se cierra en local", "CLOSED", cerrada?.caja?.status)
        assertFalse("sin red todavía no se sabe", cerrada!!.laCerroOtroAparato)
        assertTrue(repo.tieneCierrePendiente(barra))
        assertFalse("sin red todavía no se sabe", repo.laCerroOtroAparato(barra))

        // Vuelve la red y la pasada normal (la de entrar a Caja o la del sincronizador) reproduce la cola Y trae el historial, que
        // reescribe la fila de Room con el corte que firmó el otro aparato. La marca tiene que sobrevivir a eso.
        hayRed = true
        assertTrue(repo.syncFromApi())

        assertFalse("el cierre sale de la cola", repo.tieneCierrePendiente(barra))
        assertTrue(repo.operacionesRechazadas().isEmpty())
        assertEquals("CLOSED", dao.getSession(barra)!!.status)
        assertEquals("la fila trae el corte del otro aparato", 470_000, dao.getSession(barra)!!.actualAmountCents)
        assertTrue("la marca dura aunque el historial reescriba la fila", repo.laCerroOtroAparato(barra))

        val antes = cierres(llamadas).size
        repo.syncFromApi()
        assertEquals("no se reintenta para siempre", antes, cierres(llamadas).size)
        assertTrue("la marca sigue tras otra pasada", repo.laCerroOtroAparato(barra))
        assertEquals("el cajero no estaba en la hoja: el aviso queda por ver", listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
        assertEquals("leerlo no lo marca visto", listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
        repo.marcarAvisoVisto(barra)
        assertTrue("visto sólo al cerrarlo", repo.avisosDeCajaYaCerradaSinVer().isEmpty())
    }

    /** La caja contada ya la había cerrado otro aparato (el sondeo lo supo antes de confirmar): no se cierra nada más. */
    @Test
    fun `la caja contada que ya cerro otro aparato no se vuelve a cerrar`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        dao.insertSession(sesionLocal(principal, openedAt = haceMinutos(1)))
        dao.marcarCerradaEnOtroAparato(barra, haceMinutos(1), "Cerrada en otro aparato")
        val almacen = Almacen()
        val repo = repo(almacen, cliente(mutableListOf()) { emptyMap() }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)

        assertEquals("devuelve la caja, para que la hoja se cierre con el aviso", barra, cierre?.caja?.id)
        assertTrue(cierre!!.laCerroOtroAparato)
        assertTrue(almacen.laCola().none { it.kind == "CLOSE" })
        assertEquals("OPEN", dao.getSession(principal)?.status)
        assertTrue(repo.laCerroOtroAparato(barra))
    }
    /** Con red: el servidor contesta 404 al cierre y el desenlace sale del cierre mismo. */
    @Test
    fun `con red el 404 sale como desenlace del cierre`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val noHayCaja = 404 to """{"success":false,"message":"No hay una caja abierta"}"""
        val historial = 200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4700.00)}]}"""
        val repo = repo(almacen, cliente(mutableListOf()) { mapOf("/cash-drawer/close" to noHayCaja, "/cash-drawer/history" to historial) }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)!!

        assertTrue(cierre.laCerroOtroAparato)
        assertFalse(repo.tieneCierrePendiente(barra))
        assertTrue(repo.laCerroOtroAparato(barra))
    }

    /** D9 por el alias: la caja contada es la LOCAL, y el sondeo ya marcó cerrada su caja del servidor. */
    @Test
    fun `la caja contada que ya cerro otro aparato se encuentra por su alias`() = runTest {
        val dao = FakeCashDrawerDao()
        val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        dao.marcarCerradaEnOtroAparato(barra, haceMinutos(1), "Cerrada en otro aparato")
        val almacen = Almacen()
        val repo = repo(almacen, cliente(mutableListOf()) { emptyMap() }, dao)
        repo.guardarAliasDeCaja(local, barra)

        val cierre = repo.closeSession(local, 480_000, null)

        assertEquals(barra, cierre?.caja?.id)
        assertTrue(cierre!!.laCerroOtroAparato)
        assertTrue("también por el id local", repo.laCerroOtroAparato(local))
        assertTrue(almacen.laCola().none { it.kind == "CLOSE" })
    }
    // MARK: - Ronda 2 (Codex t14 r1)

    private val noHayCaja = 404 to """{"success":false,"message":"No hay una caja abierta"}"""

    /** #1: se perdió la respuesta de NUESTRO cierre; el reintento da 404 y el historial trae nuestro conteo ⇒ confirmado, sin aviso. */
    @Test
    fun `respuesta perdida el reintento da 404 y la caja trae nuestro conteo`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val historial = 200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4800.00, staff = "staff-1")}]}"""
        val repo = repo(almacen, cliente(mutableListOf()) { mapOf("/cash-drawer/close" to noHayCaja, "/cash-drawer/history" to historial) }, dao)

        val cierre = repo.closeSession(barra, 480_000, "conteo")!!

        assertFalse("no fue otro aparato", cierre.laCerroOtroAparato)
        assertFalse("el cierre quedó confirmado", repo.tieneCierrePendiente(barra))
        assertFalse(repo.laCerroOtroAparato(barra))
        assertTrue("sin aviso", repo.avisosDeCajaYaCerradaSinVer().isEmpty())
        assertEquals("se adopta el corte del servidor", 480_000, dao.getSession(barra)?.actualAmountCents)
        assertEquals("CLOSED", dao.getSession(barra)?.status)
    }

    /** #1: con 404, si el historial no se puede leer, nada se decide: el cierre se queda en la cola. */
    @Test
    fun `404 sin historial sigue en cola`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        var historial: Pair<Int, String>? = null
        val repo = repo(almacen, cliente(mutableListOf()) {
            mapOf("/cash-drawer/close" to noHayCaja) + (historial?.let { mapOf("/cash-drawer/history" to it) } ?: emptyMap())
        }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)!!
        assertFalse(cierre.laCerroOtroAparato)
        assertTrue("el historial falla: sigue en cola", repo.tieneCierrePendiente(barra))
        assertEquals("y el conteo se conserva", 480_000, dao.getSession(barra)?.actualAmountCents)

        historial = 500 to "{}"
        repo.reproducirPendientes()
        assertTrue("el historial contesta 500: sigue en cola", repo.tieneCierrePendiente(barra))
        assertFalse(repo.laCerroOtroAparato(barra))
    }

    /** Una página llena del historial: [n] cajas de otros que no son la buscada. */
    private fun paginaLlena(desde: Int) = (desde until desde + CAJAS_POR_PAGINA_DEL_HISTORIAL)
        .joinToString(",") { cerradaPorOtro("ajena-$it", 100.00) }

    private fun pagina(n: Int) = "/cash-drawer/history?page=$n&pageSize=$CAJAS_POR_PAGINA_DEL_HISTORIAL"

    /** 2b: la caja no sale en la página 1 (llena) pero sí en la 2: se aplica la regla de siempre. */
    @Test
    fun `404 y la caja aparece en la pagina 2 del historial`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(almacen, cliente(llamadas) {
            mapOf(
                "/cash-drawer/close" to noHayCaja,
                pagina(1) to (200 to """{"success":true,"sessions":[${paginaLlena(0)}]}"""),
                pagina(2) to (200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4700.00)}]}"""),
            )
        }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)!!

        assertTrue("otro conteo en la página 2: la cerró otro aparato", cierre.laCerroOtroAparato)
        assertFalse(repo.tieneCierrePendiente(barra))
        assertEquals("leyó dos páginas", 2, llamadas.count { it.path.endsWith("/cash-drawer/history") })
    }

    /** 2b: se acaba el historial (última página incompleta) y la caja no aparece: YA_CERRADA con marca y aviso, nunca un reintento eterno. */
    @Test
    fun `404 y se acaba el historial sin la caja es YA_CERRADA`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val repo = repo(almacen, cliente(mutableListOf()) {
            mapOf(
                "/cash-drawer/close" to noHayCaja,
                pagina(1) to (200 to """{"success":true,"sessions":[${paginaLlena(0)}]}"""),
                pagina(2) to (200 to """{"success":true,"sessions":[${cerradaPorOtro(principal, 100.00)}]}"""),
            )
        }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)!!

        assertTrue(cierre.laCerroOtroAparato)
        assertFalse("sale de la cola", repo.tieneCierrePendiente(barra))
        assertTrue("con su marca", repo.laCerroOtroAparato(barra))
        assertEquals("y su aviso", listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
    }

    /** 2b: la página 1 llega llena y la 2 falla: nada se decide, el cierre se queda en la cola. */
    @Test
    fun `404 y falla la pagina 2 del historial sigue en cola`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        var pagina2: Pair<Int, String>? = null
        val repo = repo(almacen, cliente(mutableListOf()) {
            mapOf("/cash-drawer/close" to noHayCaja, pagina(1) to (200 to """{"success":true,"sessions":[${paginaLlena(0)}]}""")) +
                (pagina2?.let { mapOf(pagina(2) to it) } ?: emptyMap())
        }, dao)

        repo.closeSession(barra, 480_000, null)!!
        assertTrue("la página 2 sin red: sigue en cola", repo.tieneCierrePendiente(barra))

        pagina2 = 503 to "{}"
        repo.reproducirPendientes()
        assertTrue("la página 2 contesta 503: sigue en cola", repo.tieneCierrePendiente(barra))
        assertFalse(repo.laCerroOtroAparato(barra))
        assertTrue(repo.avisosDeCajaYaCerradaSinVer().isEmpty())
    }

    /** #3: el cierre quedó en la cola con el id PROVISIONAL, pero la caja ya tiene alias: sale con el id del servidor. */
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
        assertFalse(repo.tieneCierrePendiente(local))
    }

    /** #4: la marca durable se guarda ANTES de sacar el cierre de la cola (si el proceso muere en medio, el cierre sigue ahí). */
    @Test
    fun `la marca se guarda antes de sacar el cierre de la cola`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)))
        val almacen = Almacen()
        val historial = 200 to """{"success":true,"sessions":[${cerradaPorOtro(barra, 4700.00)}]}"""
        var marcaAlSacarElCierre: String? = "sin sacar"
        every { almacen.st.setPendingDrawerOpsJson(any(), any()) } answers {
            val antes = almacen.laCola().any { it.kind == "CLOSE" }
            almacen.cola = secondArg()
            if (antes && almacen.laCola().none { it.kind == "CLOSE" }) marcaAlSacarElCierre = almacen.yaCerradas
        }
        val repo = repo(almacen, cliente(mutableListOf()) { mapOf("/cash-drawer/close" to noHayCaja, "/cash-drawer/history" to historial) }, dao)

        repo.closeSession(barra, 480_000, null)

        assertTrue("al sacar el cierre la marca ya estaba guardada: $marcaAlSacarElCierre", marcaAlSacarElCierre?.contains(barra) == true)
    }

    /** #6: el historial trajo la caja cerrada por otro aparato ANTES de confirmar (reescribió la fila y su nota). */
    @Test
    fun `el historial trajo la caja cerrada antes de confirmar`() = runTest {
        val dao = FakeCashDrawerDao()
        dao.insertSession(sesionLocal(barra, openedAt = haceMinutos(120)).copy(
            status = "CLOSED", closedAt = haceMinutos(2), closedByStaffId = "staff-2", actualAmountCents = 470_000, closingNote = null,
        ))
        val almacen = Almacen()
        val repo = repo(almacen, cliente(mutableListOf()) { emptyMap() }, dao)

        val cierre = repo.closeSession(barra, 480_000, null)

        assertTrue("es de otro aparato aunque la fila ya no traiga la nota", cierre!!.laCerroOtroAparato)
        assertTrue("con marca durable", repo.laCerroOtroAparato(barra))
        assertEquals(listOf(barra), repo.avisosDeCajaYaCerradaSinVer())
        assertTrue(almacen.laCola().none { it.kind == "CLOSE" })
    }
}
