package com.avoqado.pos.transactions.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ClaseDeFallo
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.LecturaFallida
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * D22 (diseños r3 y r4): la lista de Ventas con la recarga automática. La paginación sólo cambia con un reemplazo bueno;
 * una sola carga a la vez (también «Cargar más»), que se planea sobre la lista que hay al tomar el turno; la automática va
 * marcada de fondo y se corta de verdad al cancelarla.
 */
class TransactionRepositoryRecargaSolaTest {
    private val server = MockWebServer()
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "venue"
        every { accessToken } returns "token"
        every { userId } returns "ana"
    }
    private var sinRed = false
    private val pedidas = CopyOnWriteArrayList<RecordedRequest>()
    private val enCurso = AtomicInteger(0)
    private val maximoAlMismoTiempo = AtomicInteger(0)

    private data class Venta(val id: String, val createdAt: String)

    /** La hora del cobro [n]: entre mayor, más viejo. */
    private fun hora(n: Int): String = Instant.parse("2026-12-16T18:00:00.123Z").minusSeconds(60L * n).toString()

    /** Los cobros del negocio, del más nuevo al más viejo; el servidor de prueba los pagina como el de verdad. */
    @Volatile private var ventas: List<Venta> = (1..70).map { Venta("p$it", hora(it)) }

    private fun cobraOtraCaja(cuantos: Int) {
        ventas = (1..cuantos).map { Venta("nueva$it", hora(it - cuantos)) } + ventas
    }
    /** hz:db9d6bcf:D3: el SERVIDOR nuevo entiende `despuesDe`; el de siempre (false) lo ignora, como el que ya está publicado. */
    @Volatile private var servidorConCursor = false
    private var retenerPagina1: CompletableDeferred<Unit>? = null
    private var codigoPagina1 = 200
    private var cuerpoDelError = ""

    private val repo = TransactionRepository(storage, OkHttpClient.Builder()
        .addInterceptor { chain ->
            if (sinRed) throw UnknownHostException("sin red de prueba")
            chain.proceed(chain.request())
        }
        .readTimeout(20, TimeUnit.SECONDS)
        .build()).apply { baseUrl = server.url("/api/v1").toString().trimEnd('/') }

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                pedidas += request
                val ahora = enCurso.incrementAndGet()
                maximoAlMismoTiempo.accumulateAndGet(ahora) { a, b -> maxOf(a, b) }
                try {
                    val url = request.requestUrl!!
                    val hasta = url.queryParameter("dateTo")?.let(Instant::parse)
                    if (hasta == null) {
                        retenerPagina1?.let { runBlocking { it.await() } }
                        if (codigoPagina1 != 200) return MockResponse().setResponseCode(codigoPagina1).setBody(cuerpoDelError)
                    }
                    val tamano = url.queryParameter("pageSize")!!.toInt()
                    val despuesDe = url.queryParameter("despuesDe")
                    if (servidorConCursor && hasta != null && despuesDe != null) {
                        // El orden de `ventas` es (hora, id) desc: lo que sigue es lo que va después de ese renglón.
                        val siguen = ventas.dropWhile { it.id != despuesDe }.drop(1)
                        val datos = siguen.take(tamano).joinToString(",") { """{"id":"${it.id}","createdAt":"${it.createdAt}"}""" }
                        return MockResponse().setBody("""{"success":true,"data":[$datos],"meta":{"total":${siguen.size},"pageCount":1,"porCursor":true}}""")
                    }
                    val encontradas = ventas.filter { hasta == null || !Instant.parse(it.createdAt).isAfter(hasta) }
                    val datos = encontradas.drop((url.queryParameter("page")!!.toInt() - 1) * tamano).take(tamano)
                        .joinToString(",") { """{"id":"${it.id}","createdAt":"${it.createdAt}"}""" }
                    return MockResponse().setBody("""{"success":true,"data":[$datos],"meta":{"pageCount":${(encontradas.size + tamano - 1) / tamano}}}""")
                } finally {
                    enCurso.decrementAndGet()
                }
            }
        }
    }

    @After fun apagar() = server.shutdown()

    private fun esLaPrimera(request: RecordedRequest) = request.requestUrl!!.queryParameter("dateTo") == null

    private suspend fun tresPaginas() {
        assertTrue(repo.fetchTransactions(page = 1).isSuccess)
        assertTrue(repo.fetchTransactions(page = 2).isSuccess)
        assertTrue(repo.fetchTransactions(page = 3).isSuccess)
        assertEquals(3, repo.paginasCargadas.value)
    }

    @Test fun `r2-A - un Actualizar que falla no toca la paginacion`() = runBlocking<Unit> {
        tresPaginas()

        sinRed = true
        assertTrue(repo.fetchTransactions(page = 1).isFailure)

        assertEquals(3, repo.paginasCargadas.value)
        assertEquals(60, repo.transactions.value.size) // cada página trae 20 nuevos, aunque el último renglón vuelva a venir
        assertTrue("sigue pudiendo cargar más", repo.canLoadMore())
        assertEquals(4, repo.getNextPage())
    }

    @Test fun `D3 - si otra caja cobra en medio, ningun cobro sale dos veces ni se salta`() = runBlocking<Unit> {
        assertTrue(repo.fetchTransactions(page = 1).isSuccess)
        cobraOtraCaja(21) // más de una página: por número, la 2 traería una nueva y 19 repetidas

        assertTrue(repo.fetchTransactions(page = 2).isSuccess)
        assertTrue(repo.fetchTransactions(page = 3).isSuccess)

        assertEquals((1..60).map { "p$it" }, repo.transactions.value.map { it.id })
        assertEquals(3, repo.paginasCargadas.value)
    }

    @Test fun `D3 - dos cobros del mismo instante en el corte salen los dos`() = runBlocking<Unit> {
        ventas = (1..30).map { Venta("p$it", if (it == 21) hora(20) else hora(it)) }
        assertTrue(repo.fetchTransactions(page = 1).isSuccess)
        assertTrue(repo.fetchTransactions(page = 2).isSuccess)
        assertEquals((1..30).map { "p$it" }, repo.transactions.value.map { it.id })
        assertEquals("ya no hay más", false, repo.canLoadMore())
    }

    /** «Subir ventas fuera de TPV» le pone la misma hora (mediodía) a todas las ventas de un día y una sucursal. */
    @Test fun `D3 - mas de una pagina de cobros con la misma hora tambien baja entera`() = runBlocking<Unit> {
        ventas = (1..70).map { Venta("p$it", if (it in 11..55) hora(11) else hora(it)) }
        assertTrue(repo.fetchTransactions(page = 1).isSuccess)
        var vueltas = 0
        while (repo.canLoadMore() && vueltas++ < 10) {
            val antes = repo.transactions.value.size
            assertTrue(repo.fetchTransactions(page = repo.getNextPage()).isSuccess)
            assertTrue("cada vuelta trae algo: si no, la pantalla no vuelve a pedir", repo.transactions.value.size > antes)
        }
        assertEquals((1..70).map { "p$it" }, repo.transactions.value.map { it.id })
    }

    @Test fun `Codex r1 4 - con el servidor nuevo, un cobro subido a media lista con la misma hora no salta a nadie`() = runBlocking<Unit> {
        servidorConCursor = true
        ventas = (1..70).map { Venta("p$it", if (it in 11..55) hora(11) else hora(it)) }
        val originales = ventas.map { it.id }
        assertTrue(repo.fetchTransactions(page = 1).isSuccess)
        // «Subir ventas fuera de TPV» agrega otra del mismo día: id más nuevo, va al principio del empate (arriba de lo visto).
        ventas = ventas.take(10) + Venta("subida", hora(11)) + ventas.drop(10)
        var vueltas = 0
        while (repo.canLoadMore() && vueltas++ < 10) assertTrue(repo.fetchTransactions(page = repo.getNextPage()).isSuccess)
        assertEquals(originales, repo.transactions.value.map { it.id })
        assertEquals(originales[19], pedidas[1].requestUrl!!.queryParameter("despuesDe"))
        assertEquals("ya no hay más", false, repo.canLoadMore())
    }

    @Test fun `D3 - con la busqueda puesta, lo que sigue tambien la lleva`() = runBlocking<Unit> {
        assertTrue(repo.fetchTransactions(page = 1, search = "ana").isSuccess)
        assertTrue(repo.fetchTransactions(page = 2, search = "ana").isSuccess)
        assertEquals("ana", pedidas[1].requestUrl!!.queryParameter("search"))
        assertEquals(hora(20), pedidas[1].requestUrl!!.queryParameter("dateTo"))
    }

    @Test fun `un reemplazo bueno de la pagina 1 regresa a una pagina`() = runBlocking<Unit> {
        tresPaginas()
        assertTrue(repo.fetchTransactions(page = 1).isSuccess)
        assertEquals(1, repo.paginasCargadas.value)
        assertEquals(20, repo.transactions.value.size)
    }

    @Test fun `r3-2 - cargar mas tras un reemplazo con los mismos ids si llega`() = runBlocking<Unit> {
        assertTrue(repo.fetchTransactions(page = 1).isSuccess)
        val retenida = CompletableDeferred<Unit>()
        retenerPagina1 = retenida
        val primera = async(Dispatchers.IO) { repo.fetchTransactions(page = 1, enFondo = true) } // la automática, en camino
        while (pedidas.size < 2) delay(10)
        val siguiente = async(Dispatchers.IO) { repo.fetchTransactions(page = repo.getNextPage()) } // llegó al final: espera turno
        delay(100)
        retenerPagina1 = null
        retenida.complete(Unit) // la página 1 se reemplaza con los mismos ids

        assertTrue(primera.await().isSuccess)
        assertTrue(siguiente.await().isSuccess)
        assertEquals(listOf(true, true, false), pedidas.map(::esLaPrimera))
        assertEquals(40, repo.transactions.value.size)
        assertEquals(2, repo.paginasCargadas.value)
    }

    @Test fun `una sola carga de la lista a la vez - cargar mas espera a la pagina 1`() = runBlocking<Unit> {
        assertTrue(repo.fetchTransactions(page = 1).isSuccess)
        val retenida = CompletableDeferred<Unit>()
        retenerPagina1 = retenida
        val primera = async(Dispatchers.IO) { repo.fetchTransactions(page = 1) }
        while (pedidas.size < 2) delay(10)
        val mas = async(Dispatchers.IO) { repo.fetchTransactions(page = 2) }
        delay(200)
        assertEquals("la página 2 no sale mientras va la 1", 2, pedidas.size)
        retenerPagina1 = null
        retenida.complete(Unit)
        primera.await()
        mas.await()
        assertEquals(1, maximoAlMismoTiempo.get())
    }

    @Test fun `la recarga automatica va marcada de fondo y la del cajero no`() = runBlocking<Unit> {
        repo.fetchTransactions(page = 1, enFondo = true)
        repo.fetchTransactions(page = 1)
        assertEquals("1", pedidas[0].getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        assertNull(pedidas[1].getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test fun `r1-8 - cancelar la carga corta la peticion de verdad`() = runBlocking<Unit> {
        val retenida = CompletableDeferred<Unit>()
        retenerPagina1 = retenida
        try {
            val carga = launch(Dispatchers.IO) { repo.fetchTransactions(page = 1, enFondo = true) }
            while (pedidas.isEmpty()) delay(10)
            carga.cancel()
            withTimeout(3_000) { carga.join() } // sin call.cancel() esperaría la respuesta, que nunca llega sola
            assertEquals(false, repo.isLoading.value)
            assertNull("cancelar no es un fallo de lectura", repo.falloDeCarga.value)
        } finally {
            retenida.complete(Unit) // suelta al servidor de prueba para que pueda apagarse
        }
    }

    @Test fun `un 403 de nuestra API detiene y el de un portal reintenta`() = runBlocking<Unit> {
        codigoPagina1 = 403
        cuerpoDelError = """{"error":"Forbidden","message":"Permission 'tpv-payments:read' required"}"""
        val propia = repo.fetchTransactions(page = 1).exceptionOrNull() as LecturaFallida
        assertEquals(listOf(ClaseDeFallo.DENEGACION_PROPIA), propia.clases)

        cuerpoDelError = "<html>Portal del hotel</html>"
        val portal = repo.fetchTransactions(page = 1).exceptionOrNull() as LecturaFallida
        assertEquals(listOf(ClaseDeFallo.REINTENTABLE), portal.clases)
    }
}
