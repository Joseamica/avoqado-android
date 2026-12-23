package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * hz:7dc9092c:D8 — el SERVIDOR pagina `stock-overview` (50 por defecto, tope 100) y la app pedía sólo la primera página:
 * con más de 50 productos con inventario, la lista, el buscador y «Agregar artículos» del cíclico no veían el resto.
 * La app ahora recorre todas las páginas y publica la lista completa de una sola vez.
 */
class InventoryRepositoryTodasLasPaginasTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository

    /** Un catálogo de [total] productos que el servidor falso sirve por páginas, como el real (tope 100). */
    private fun servirCatalogo(total: Int, fallaLaPagina: Int? = null, repetirEnLaSiguiente: Boolean = false) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val page = url.queryParameter("page")?.toIntOrNull() ?: 1
                val pageSize = minOf(url.queryParameter("pageSize")?.toIntOrNull() ?: 50, 100)
                if (page == fallaLaPagina) return MockResponse().setResponseCode(500)
                // Un empate de nombre entre páginas puede repetir un renglón (orden sin desempate en un servidor viejo).
                val desde = (page - 1) * pageSize - if (repetirEnLaSiguiente && page > 1) 1 else 0
                val ids = (desde until minOf(page * pageSize, total))
                val items = ids.joinToString(",") { """{"id":"p-$it","name":"Producto $it","onHand":1}""" }
                val totalPages = (total + pageSize - 1) / pageSize
                return MockResponse().setBody(
                    """{"success":true,"items":[$items],"pagination":{"page":$page,"pageSize":$pageSize,"total":$total,"totalPages":$totalPages}}""",
                )
            }
        }
    }

    /** Una página de [ids] como la arma el servidor (offset por página, con el total del momento). */
    private fun pagina(request: RecordedRequest, ids: List<String>): MockResponse {
        val url = request.requestUrl!!
        val page = url.queryParameter("page")!!.toInt()
        val pageSize = url.queryParameter("pageSize")!!.toInt()
        val items = ids.drop((page - 1) * pageSize).take(pageSize)
            .joinToString(",") { """{"id":"$it","name":"$it","onHand":1}""" }
        val totalPages = (ids.size + pageSize - 1) / pageSize
        return MockResponse().setBody(
            """{"success":true,"items":[$items],"pagination":{"page":$page,"pageSize":$pageSize,"total":${ids.size},"totalPages":$totalPages}}""",
        )
    }

    @Before
    fun setUp() {
        server.start()
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        val secure = mockk<SecureStorage>(relaxed = true)
        every { secure.venueId } returns "venue-1"
        val client = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
        repo = InventoryRepository(secure, client, mockk(relaxed = true), mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    @Test
    fun `P1 con 230 productos llegan los 230 en el orden del servidor`() = runBlocking {
        servirCatalogo(total = 230)

        assertTrue(repo.fetchStockOverview().isSuccess)

        val ids = repo.stockItems.value.map { it.id }
        assertEquals((0 until 230).map { "p-$it" }, ids)
        // Páginas del tamaño máximo que acepta el servidor: 3 peticiones, no 5.
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `P1 si una pagina falla a medio recorrido queda la lista anterior completa`() = runBlocking {
        servirCatalogo(total = 30)
        assertTrue(repo.fetchStockOverview().isSuccess)
        assertEquals(30, repo.stockItems.value.size)

        servirCatalogo(total = 230, fallaLaPagina = 2)
        assertTrue(repo.fetchStockOverview().isFailure)

        // Nunca media lista: una lista a medias haría creer que lo demás ya no se puede contar.
        assertEquals((0 until 30).map { "p-$it" }, repo.stockItems.value.map { it.id })
    }

    @Test
    fun `P2 un renglon repetido entre paginas sale una sola vez`() = runBlocking {
        servirCatalogo(total = 150, repetirEnLaSiguiente = true)

        assertTrue(repo.fetchStockOverview().isSuccess)

        assertEquals((0 until 150).map { "p-$it" }, repo.stockItems.value.map { it.id })
    }

    /** Codex r1 #1: el DUEÑO archiva un producto en el DASHBOARD mientras la tablet va por la página 2. */
    @Test
    fun `P1 si archivan un producto a media descarga se vuelve a empezar y no falta ninguno`() = runBlocking {
        val catalogo = (0 until 230).map { "p-$it" }.toMutableList()
        val pedidas = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Justo después de la primera página, «p-0» se archiva: las páginas siguientes se recorren uno.
                if (pedidas.incrementAndGet() == 2) synchronized(catalogo) { catalogo.remove("p-0") }
                return pagina(request, synchronized(catalogo) { catalogo.toList() })
            }
        }

        assertTrue(repo.fetchStockOverview().isSuccess)

        // Sin volver a empezar quedaba «p-0» (ya archivado) y faltaba «p-100» (activo).
        assertEquals((1 until 230).map { "p-$it" }, repo.stockItems.value.map { it.id })
    }

    /** Codex r1 #4: entrar al cíclico y abrir «Agregar artículos» enseguida lanzaba dos descargas completas. */
    @Test
    fun `P2 una descarga superada por otra deja de pedir paginas`() = runBlocking {
        val ids = (0 until 230).map { "p-$it" }
        val pedidas = AtomicInteger(0)
        val primeraEnCamino = CountDownLatch(1)
        val soltarPrimera = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (pedidas.incrementAndGet() == 1) {
                    primeraEnCamino.countDown()
                    soltarPrimera.await(5, TimeUnit.SECONDS)
                }
                return pagina(request, ids)
            }
        }

        val vieja = async(Dispatchers.IO) { repo.fetchStockOverview() }
        assertTrue(primeraEnCamino.await(5, TimeUnit.SECONDS))
        assertTrue(repo.fetchStockOverview().isSuccess) // la nueva: sus 3 páginas
        soltarPrimera.countDown()
        assertTrue(vieja.await().isSuccess)

        assertEquals(ids, repo.stockItems.value.map { it.id })
        // 3 de la nueva + la primera de la vieja, que ya no sigue. Antes eran 6.
        assertEquals(4, pedidas.get())
    }
}
