package com.avoqado.pos.cashdrawer

import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:054be7fb:D1: con «Caja» a la vista, cada 30 s se bajaban las últimas 20 cajas cerradas con todos sus movimientos (2,309 cobros por
 * vuelta en un negocio; en otro, 2,836 lecturas en 46 h). Ahora la vuelta pregunta sólo por la última cerrada, y baja las 20 si algo cambió.
 */
class HistorialSoloSiCambioTest {

    private class Cerrada(val id: String, val tardio: String = "[]", val sinLlaves: Boolean = false)

    /** Lo que tiene el SERVIDOR, de la más nueva a la más vieja. */
    private val cerradas = (20 downTo 1).map { Cerrada("srv-$it") }.toMutableList()
    private val pedidos = mutableListOf<String>()
    private var estado = 200
    private var conPaginacion = true
    private var cuerpoRoto = false
    private var alPedir: (String) -> Unit = {}

    private fun json(c: Cerrada) = """{"id":"${c.id}","venueId":"$VENUE_ID","deviceName":"Sunmi D3","status":"CLOSED",
        "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(600))}","startingAmount":5000,
        "closedByStaffId":"staff-1","closedByName":"Ana Ruiz","closedAt":"${isoDe(haceMinutos(60))}","actualAmount":5000,"expectedAmount":5000,
        "overShort":0,"closingNote":null,"events":[${eventoJson("${c.id}-open", "OPEN", "5000", createdAt = haceMinutos(600))}],
        ${if (c.sinLlaves) "\"paymentKeysUnavailable\":true," else ""}
        "llegoDespues":${c.tardio},"llegoDespuesSiguiente":null,"totalLlegoDespues":0,"diferenciaConLoQueLlego":0}"""

    private val cliente: OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val r = firstArg<Request>()
            llamadaFalsa().also { call ->
                every { call.execute() } answers {
                    val (codigo, cuerpo) = when {
                        r.url.encodedPath.endsWith("/current") -> 200 to """{"success":true,"data":null}"""
                        r.url.encodedPath.endsWith("/history") -> {
                            val cuantas = r.url.queryParameter("pageSize")?.toInt() ?: 20
                            pedidos += if (cuantas == 1) "la última" else "las 20"
                            alPedir(pedidos.last())
                            val paginacion = if (conPaginacion) ""","pagination":{"page":1,"pageSize":$cuantas,"total":${cerradas.size},"totalPages":1}""" else ""
                            estado to if (cuerpoRoto) "{" else """{"success":true,"sessions":[${cerradas.take(cuantas).joinToString(",", transform = ::json)}]$paginacion}"""
                        }
                        else -> throw IOException("sin red")
                    }
                    Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(codigo).message("x")
                        .body(cuerpo.toResponseBody("application/json".toMediaType())).build()
                }
            }
        }
    }

    private val dao = FakeCashDrawerDao()
    private val almacen = AlmacenDelCierre()
    private var reloj = 1_000_000L
    private val repo = cashDrawerRepo(dao, cliente, secureStorage = almacen.st).also { it.relojMonotonico = { reloj } }

    private suspend fun entra() { repo.syncFromApi(); pedidos.clear() }
    private suspend fun vuelta(): List<String> { pedidos.clear(); reloj += 30_000; repo.syncFromApi(alDia = true); return pedidos.toList() }

    @Test
    fun `sin cambios la vuelta sólo pregunta por la última caja cerrada`() = runTest {
        entra()
        repeat(3) { assertEquals(listOf("la última"), vuelta()) }
    }

    @Test
    fun `entrar a Caja baja las 20 aunque nada haya cambiado`() = runTest {
        entra()
        repo.syncFromApi()
        assertEquals(listOf("las 20"), pedidos)
    }

    @Test
    fun `otro aparato cierra una caja y la vuelta la trae`() = runTest {
        entra()
        cerradas.add(0, Cerrada("srv-21"))
        assertEquals(listOf("la última", "las 20"), vuelta())
        assertEquals("CLOSED", dao.getSession("srv-21")?.status)
        assertEquals("ya la conoce", listOf("la última"), vuelta())
    }

    /** Una caja que se cerró sin red y sube después: no es la más nueva, pero el total sí cambia. */
    @Test
    fun `una caja cerrada antes que llega tarde también se trae`() = runTest {
        entra()
        cerradas.add(5, Cerrada("srv-tarde"))
        assertEquals(listOf("la última", "las 20"), vuelta())
        assertNotNull(dao.getSession("srv-tarde"))
    }

    @Test
    fun `lo que llega tarde a la última caja sale en la misma vuelta`() = runTest {
        entra()
        cerradas[0] = Cerrada(
            "srv-20",
            tardio = """[{"tipo":"PAY_OUT","monto":-50,"hora":"${isoDe(haceMinutos(90))}","horaDeRegistro":"${isoDe(haceMinutos(1))}","llave":"k","aparato":"Barra"}]""",
        )
        assertEquals(listOf("la última"), vuelta())
        assertEquals(1, repo.corteDe("srv-20")!!.llegoDespues!!.movimientos.size)
    }

    @Test
    fun `la vuelta corta no saca del historial a las otras 19`() = runTest {
        entra()
        vuelta()
        assertFalse(repo.corteDe("srv-3")!!.llegoDespuesEnElPanel)
        assertTrue(repo.corteDe("srv-3")!!.firmaDelServidor)
        assertNotNull(dao.getSession("srv-3"))
    }

    @Test
    fun `cada 10 minutos baja las 20 aunque nada haya cambiado`() = runTest {
        entra()
        val largas = (1..41).count { "las 20" in vuelta() } // 20 min 30 s
        assertEquals(2, largas)
    }

    @Test
    fun `si la vuelta corta falla no pide la larga detrás`() = runTest {
        entra()
        estado = 500
        assertEquals(listOf("la última"), vuelta())
        estado = 200
        assertEquals(listOf("la última"), vuelta())
    }

    @Test
    fun `si las 20 no se guardaron, la siguiente vuelta pide las 20`() = runTest {
        cuerpoRoto = true
        entra()
        cuerpoRoto = false
        assertEquals(listOf("las 20"), vuelta())
        assertEquals(listOf("la última"), vuelta())
    }

    @Test
    fun `una caja que llegó sin las llaves de sus cobros se vuelve a pedir`() = runTest {
        cerradas[3] = Cerrada("srv-17", sinLlaves = true)
        entra()
        assertNull(dao.getSession("srv-17"))
        cerradas[3] = Cerrada("srv-17")
        assertEquals(listOf("las 20"), vuelta())
        assertNotNull(dao.getSession("srv-17"))
    }

    @Test
    fun `con un SERVIDOR que no dice el total sigue bajando las 20`() = runTest {
        conPaginacion = false
        entra()
        assertEquals(listOf("las 20"), vuelta())
    }

    @Test
    fun `sin ninguna caja cerrada también basta la vuelta corta`() = runTest {
        cerradas.clear()
        entra()
        assertEquals(listOf("la última"), vuelta())
        cerradas += Cerrada("srv-1")
        assertEquals(listOf("la última", "las 20"), vuelta())
    }

    /** Quien entra a Caja mientras va una vuelta corta no se conforma con ella: pide las 20. */
    @Test
    fun `entrar mientras va una vuelta corta baja las 20`() = runBlocking {
        entra()
        val vaEnCamino = CompletableDeferred<Unit>()
        val sigue = CompletableDeferred<Unit>()
        alPedir = { if (it == "la última") { vaEnCamino.complete(Unit); runBlocking { sigue.await() } } }
        val corta = async(kotlinx.coroutines.Dispatchers.IO) { repo.syncFromApi(alDia = true) }
        vaEnCamino.await()
        val entrada = async(kotlinx.coroutines.Dispatchers.IO) { repo.syncFromApi() }
        kotlinx.coroutines.delay(100)
        sigue.complete(Unit)
        corta.await(); entrada.await()
        assertEquals(listOf("la última", "las 20"), pedidos)
    }
}
