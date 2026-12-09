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
            val call = llamadaFalsa()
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
        assertTrue("el historial de B no enseña cajas de A", repositorio(dao, servidor()).cajasCerradas().isEmpty())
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
        assertEquals("srv-A9", dao.getOpenSession(a, null)?.id)
    }

    @Test
    fun `P1 la caja abierta que llega cuando el usuario ya cambio de sucursal no se adopta`() = runTest {
        val dao = FakeCashDrawerDao()
        val servidor = servidor(current = """{"success":true,"data":${caja("srv-A9", a, false, aperturaDelServer)}}""") { path ->
            if (path.endsWith("/current")) activa = b
        }

        val supo = repositorio(dao, servidor).syncFromApi()

        assertFalse("una respuesta de otra sucursal no confirma nada de la actual", supo)
        assertNull("la caja abierta de A no aparece abierta en B", dao.getOpenSession(b, null))
        assertTrue("ni queda guardada: ${dao.sessions.values.map { it.id to it.venueId }}", dao.sessions.isEmpty())
    }

    @Test
    fun `P1 la caja abierta que el servidor dice de otra sucursal no se adopta`() = runTest {
        val dao = FakeCashDrawerDao()

        val supo = repositorio(dao, servidor(current = """{"success":true,"data":${caja("srv-B9", b, false, aperturaDelServer)}}""")).syncFromApi()

        assertFalse(supo)
        assertNull(dao.getOpenSession(a, null))
        assertTrue(dao.sessions.isEmpty())
    }

    // MARK: - El cambio de sucursal puede caer en CUALQUIER instante, también después de validar la respuesta

    /** Cuántas veces se ha leído la sucursal activa, y desde cuál lectura el usuario ya está en B. */
    private var lecturas = 0
    private var cambiaEnLaLectura = Int.MAX_VALUE
    private fun almacenQueCambia() = cashDrawerSecureStorage().also {
        every { it.venueId } answers { lecturas++; if (lecturas >= cambiaEnLaLectura) b else a }
    }

    /** B tiene su propia caja abierta en el aparato, con un retiro. Llega la caja abierta de A. */
    private suspend fun llegaLaCajaDeAConCambioEn(lectura: Int): FakeCashDrawerDao {
        lecturas = 0
        cambiaEnLaLectura = lectura
        val dao = FakeCashDrawerDao()
        dao.sessions["local-B1"] = sesionLocal("local-B1", openedAt = haceMinutos(120)).copy(venueId = b)
        dao.events["ev-B-open"] = eventoLocal("ev-B-open", "local-B1", "OPEN", 50_000, createdAt = haceMinutos(120)).copy(venueId = b)
        dao.events["ev-B-retiro"] = eventoLocal("ev-B-retiro", "local-B1", "PAY_OUT", 10_000, note = "Bajada").copy(venueId = b)
        val servidor = servidor(current = """{"success":true,"data":${caja("srv-A9", a, false, aperturaDelServer)}}""")
        cashDrawerRepo(dao, servidor, secureStorage = almacenQueCambia()).syncFromApi()
        return dao
    }

    /**
     * Codex r3: la respuesta de A pasaba la validación y, ya dentro de la fusión, se volvía a leer la sucursal ACTIVA para
     * buscar «las cajas abiertas a fundir». Si el usuario cambiaba a B justo ahí, la caja abierta de B se fundía en la de A:
     * su retiro se mudaba a la caja de A y B se quedaba «sin turno de caja abierto». La prueba mueve el cambio de sucursal a
     * cada lectura posible, una por una: en ninguna la caja de A puede tocar la de B.
     */
    @Test
    fun `P1 en cualquier instante que el usuario cambie de sucursal, la caja de A que llega no toca la caja abierta de B`() = runTest {
        // Sin cambio de sucursal la caja de A SÍ se adopta (como de A) y la de B ni se entera: el barrido de abajo no pasa «porque
        // A se descarta siempre» (Codex r4).
        val sinCambio = llegaLaCajaDeAConCambioEn(Int.MAX_VALUE)
        val total = lecturas
        assertTrue("la adopción lee la sucursal activa varias veces: $total", total >= 3)
        assertEquals("sin cambio, la caja de A queda abierta en A", "srv-A9", sinCambio.getOpenSession(a, null)?.id)
        assertEquals("y la de B sigue abierta en B", "local-B1", sinCambio.getOpenSession(b, null)?.id)

        for (k in 1..total + 1) {
            val dao = llegaLaCajaDeAConCambioEn(k)
            val enLaLectura = "cambio de sucursal en la lectura $k de $total"
            assertEquals("$enLaLectura: la caja de B sigue abierta y de B", b to "OPEN", dao.getSession("local-B1")?.let { it.venueId to it.status })
            assertEquals(
                "$enLaLectura: el retiro de B sigue en la caja de B",
                listOf("local-B1" to b),
                dao.events.values.filter { it.id == "ev-B-retiro" }.map { it.sessionId to it.venueId },
            )
            assertTrue(
                "$enLaLectura: la caja de A no quedó como de B: ${dao.sessions.values.map { it.id to it.venueId }}",
                dao.sessions.values.none { it.id == "srv-A9" && it.venueId != a },
            )
        }
    }
}
