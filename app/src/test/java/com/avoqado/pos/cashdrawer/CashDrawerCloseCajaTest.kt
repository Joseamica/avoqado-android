package com.avoqado.pos.cashdrawer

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
            val configurada = rutas().entries.firstOrNull { path.endsWith(it.key) }?.value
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

        assertEquals(barra, cerrada?.id)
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

        assertEquals("se cerró la caja contada, por su alias", "srv-1", cerrada?.id)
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
        val repo = repo(almacen, cliente(llamadas) { if (hayRed) mapOf("/cash-drawer/close" to noHayCaja) else emptyMap() }, dao)

        val cerrada = repo.closeSession(barra, 480_000, "conteo")
        assertEquals("sin red se cierra en local", "CLOSED", cerrada?.status)
        assertTrue(repo.tieneCierrePendiente(barra))
        assertFalse("sin red todavía no se sabe", repo.laCerroOtroAparato(barra))

        hayRed = true
        repo.reproducirPendientes()

        assertFalse("el cierre sale de la cola", repo.tieneCierrePendiente(barra))
        assertTrue(repo.operacionesRechazadas().isEmpty())
        val fila = dao.getSession(barra)!!
        assertEquals("CLOSED", fila.status)
        assertNull("este conteo no quedó firmado", fila.actualAmountCents)
        assertNull(fila.overShortCents)
        assertTrue("la pantalla lo puede leer", repo.laCerroOtroAparato(barra))

        val antes = cierres(llamadas).size
        repo.reproducirPendientes()
        assertEquals("no se reintenta para siempre", antes, cierres(llamadas).size)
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

        assertNull(repo.closeSession(barra, 480_000, null))

        assertTrue(almacen.laCola().none { it.kind == "CLOSE" })
        assertEquals("OPEN", dao.getSession(principal)?.status)
        assertTrue(repo.laCerroOtroAparato(barra))
    }
}
