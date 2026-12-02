package com.avoqado.pos.cashdrawer

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.Call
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
 * Una caja se guarda en el aparato con SU sucursal, no con la que esté activa cuando llega la respuesta (hz:ddfcd1d0:D2).
 *
 * El historial y la caja abierta se piden para una sucursal y tardan en llegar. Si el usuario cambia de A a B mientras
 * tanto, la caja de A quedaba guardada como si fuera de B: el parser le estampaba la sucursal ACTIVA en ese momento.
 * Impresa después desde B, su corte mezclaba los importes de A con los vales sin cobrar de B.
 *
 * La regla: la sucursal se fija al PEDIR; cada caja se guarda con la que dice el servidor (o la pedida, si no la manda); una
 * caja que el servidor dice de otra sucursal no se guarda; y si la sucursal activa ya cambió al llegar la respuesta, de esa
 * respuesta no se guarda nada.
 */
class CashDrawerCajaDeOtraSucursalTest {

    private val a = "venue-A"
    private val b = "venue-B"

    /** La sucursal en la que está el usuario AHORA. */
    private var activa = a
    private fun almacen() = cashDrawerSecureStorage().also { every { it.venueId } answers { activa } }

    private val sinCajaAbierta = """{"success":true,"data":null}"""
    private fun historial(vararg cajas: String) = """{"success":true,"sessions":[${cajas.joinToString(",")}]}"""

    /** Una caja como la manda el servidor. [sucursal] null = el campo `venueId` no viene (servidor de antes). */
    private fun caja(id: String, sucursal: String?, cerrada: Boolean = true, vararg eventos: String) = """
        {"id":"$id",${sucursal?.let { "\"venueId\":\"$it\"," } ?: ""}"deviceName":"PC Caja","status":"${if (cerrada) "CLOSED" else "OPEN"}",
         "openedByStaffId":"staff-1","openedByName":"Ana Ruiz",
         "openedAt":"${isoDe(haceMinutos(600))}","startingAmount":500.00,
         "closedByStaffId":${if (cerrada) "\"staff-1\"" else "null"},"closedByName":${if (cerrada) "\"Ana Ruiz\"" else "null"},
         "closedAt":${if (cerrada) "\"${isoDe(haceMinutos(1))}\"" else "null"},
         "actualAmount":${if (cerrada) "500.00" else "null"},"overShort":${if (cerrada) "0" else "null"},
         "closingNote":null,"events":[${eventos.joinToString(",")}]}
    """.trimIndent()

    private val pedidas = mutableListOf<String>()

    /** El servidor falso. [mientrasViaja] corre justo antes de entregar esa respuesta: lo que pasa en el aparato en medio. */
    private fun servidor(
        current: String = sinCajaAbierta,
        history: String = historial(),
        mientrasViaja: (path: String) -> Unit = {},
    ): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            val path = request.url.encodedPath
            pedidas += path
            val call = mockk<Call>()
            when {
                path.endsWith("/cash-drawer/current") -> every { call.execute() } answers { mientrasViaja(path); respuesta(current, request) }
                path.endsWith("/cash-drawer/history") -> every { call.execute() } answers { mientrasViaja(path); respuesta(history, request) }
                else -> every { call.execute() } throws IOException("sin red: $path")
            }
            call
        }
    }

    private fun respuesta(body: String, request: Request) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(body.toResponseBody("application/json".toMediaType())).build()

    private fun repositorio(dao: FakeCashDrawerDao, servidor: OkHttpClient) = cashDrawerRepo(dao, servidor, secureStorage = almacen())

    // MARK: - El historial

    @Test
    fun `una caja del historial se guarda con la sucursal que dice el servidor, y sus movimientos tambien`() = runTest {
        val dao = FakeCashDrawerDao()
        val retiro = eventoJson("srv-ev-1", "PAY_OUT", "100.00", note = "Bajada")

        repositorio(dao, servidor(history = historial(caja("srv-A1", a, true, retiro)))).syncFromApi()

        assertEquals(a, dao.getSession("srv-A1")?.venueId)
        assertEquals(listOf(a), dao.getSessionEvents("srv-A1").map { it.venueId })
        assertTrue("se pidió el historial de la sucursal activa al pedir", pedidas.any { it.endsWith("/mobile/venues/$a/cash-drawer/history") })
    }

    @Test
    fun `P1 si el usuario cambia de sucursal mientras llega el historial, nada de esa respuesta se guarda`() = runTest {
        val dao = FakeCashDrawerDao()
        val retiro = eventoJson("srv-ev-1", "PAY_OUT", "100.00", note = "Bajada")
        val servidor = servidor(history = historial(caja("srv-A1", a, true, retiro), caja("srv-A2", a))) { path ->
            if (path.endsWith("/history")) activa = b
        }

        repositorio(dao, servidor).syncFromApi()

        assertTrue("ninguna caja de A quedó guardada como de B: ${dao.sessions.values.map { it.id to it.venueId }}", dao.sessions.isEmpty())
        assertTrue(dao.events.isEmpty())
        assertTrue("el historial de B no enseña cajas de A", repositorio(dao, servidor()).getHistory().isEmpty())
    }

    @Test
    fun `P1 una caja que el servidor dice de otra sucursal no se guarda, las de la sucursal pedida si`() = runTest {
        val dao = FakeCashDrawerDao()

        repositorio(dao, servidor(history = historial(caja("srv-B1", b), caja("srv-A1", a)))).syncFromApi()

        assertNull("una caja de B no entra al historial de A", dao.getSession("srv-B1"))
        assertEquals(a, dao.getSession("srv-A1")?.venueId)
    }

    @Test
    fun `un servidor que no manda la sucursal de la caja la deja con la sucursal que se pidio`() = runTest {
        val dao = FakeCashDrawerDao()

        repositorio(dao, servidor(history = historial(caja("srv-A1", null)))).syncFromApi()

        assertEquals(a, dao.getSession("srv-A1")?.venueId)
    }

    // MARK: - La caja abierta (pasa por el mismo parser)

    @Test
    fun `la caja abierta se guarda con la sucursal que dice el servidor`() = runTest {
        val dao = FakeCashDrawerDao()

        val supo = repositorio(dao, servidor(current = """{"success":true,"data":${caja("srv-A9", a, false, aperturaDelServer)}}""")).syncFromApi()

        assertTrue(supo)
        assertEquals("srv-A9", dao.getOpenSession(a)?.id)
    }

    @Test
    fun `P1 la caja abierta que llega cuando el usuario ya cambio de sucursal no se adopta`() = runTest {
        val dao = FakeCashDrawerDao()
        val servidor = servidor(current = """{"success":true,"data":${caja("srv-A9", a, false, aperturaDelServer)}}""") { path ->
            if (path.endsWith("/current")) activa = b
        }

        val supo = repositorio(dao, servidor).syncFromApi()

        assertFalse("una respuesta de otra sucursal no confirma nada de la actual", supo)
        assertNull("la caja abierta de A no aparece abierta en B", dao.getOpenSession(b))
        assertTrue("ni queda guardada: ${dao.sessions.values.map { it.id to it.venueId }}", dao.sessions.isEmpty())
    }

    @Test
    fun `P1 la caja abierta que el servidor dice de otra sucursal no se adopta`() = runTest {
        val dao = FakeCashDrawerDao()

        val supo = repositorio(dao, servidor(current = """{"success":true,"data":${caja("srv-B9", b, false, aperturaDelServer)}}""")).syncFromApi()

        assertFalse(supo)
        assertNull(dao.getOpenSession(a))
        assertTrue(dao.sessions.isEmpty())
    }
}
