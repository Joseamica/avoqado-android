package com.avoqado.pos.pos.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

/**
 * hz:5fad4f26:D16 (resto de D7, Codex r6): en Cobrar, una carga del catálogo que empezó ANTES de un relevo por PIN y todavía
 * estaba leyendo el catálogo guardado en el disco sale de esa lectura DESPUÉS de que la CAJERA nueva empezó (o terminó) la
 * suya. Antes se registraba como la carga más nueva:
 *  - si la de la cajera ya había terminado, volvía a prender «Cargando productos…» mientras la vieja viajaba;
 *  - si la de la cajera seguía en camino, la vieja al terminar apagaba el indicador y Cobrar decía «No hay productos».
 * Ahora la carga revisa la sesión y prende el indicador bajo el mismo candado del relevo ([SecureStorage.siSigueLaGeneracion]):
 * la de una sesión que ya no está no toca el indicador ni el error de quien entró.
 */
class ProductsRepositoryRelevoEnElDiscoTest {

    /** El candado del relevo: el de verdad sube la generación y corre los efectos bajo el mismo `@Synchronized`. */
    private val candado = Any()
    private var sesion = 1L

    private var sucursal = "venue-a"

    private fun relevoPorPin() = synchronized(candado) { sesion++ }

    /** Cerrar sesión y entrar por correo en otra sucursal: sube la sesión y cambia la sucursal, sin `clearCache()` (Codex r2). */
    private fun entrarEnOtraSucursal(otra: String) = synchronized(candado) {
        sesion++
        sucursal = otra
    }

    private val caido = { peticion: Request ->
        Response.Builder().request(peticion).protocol(Protocol.HTTP_1_1).code(503).message("x")
            .body("{}".toResponseBody("application/json".toMediaType())).build()
    }

    private val almacen = mockk<SecureStorage> {
        every { venueId } answers { sucursal }
        every { accessToken } returns "token"
        every { generacion } answers { synchronized(candado) { sesion } }
        every { siSigueLaGeneracion(any(), any()) } answers {
            synchronized(candado) { (sesion == firstArg<Long>()).also { sigue -> if (sigue) secondArg<() -> Unit>()() } }
        }
    }

    /** El disco: la PRIMERA lectura (la de la carga vieja) se queda leyendo hasta que el test la suelta; las demás no hay nada. */
    private val enElDisco = CountDownLatch(1)
    private val soltarDisco = CountDownLatch(1)
    private val lecturas = AtomicInteger(0)
    private val cache = mockk<PayloadCache>(relaxed = true) {
        coEvery { load(any(), any()) } answers {
            if (lecturas.incrementAndGet() == 1) {
                enElDisco.countDown()
                soltarDisco.await(10, TimeUnit.SECONDS)
            }
            null
        }
    }

    private fun conProductos(peticion: Request): Response = Response.Builder()
        .request(peticion).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(
            """{"catalogAt":"2026-12-02T15:00:00.000Z","data":[{"id":"pa","name":"Pan","price":12.5}]}"""
                .toResponseBody("application/json".toMediaType()),
        )
        .build()

    /** Un cliente cuya petición número [colgada] (1 = la primera) espera a [soltar]; las demás contestan con [otras]. */
    private class Cliente(colgada: Int, otras: (Request) -> Response, ok: (Request) -> Response) {
        val enVuelo = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        private val n = AtomicInteger(0)
        val http: OkHttpClient = mockk {
            every { newCall(any()) } answers {
                val peticion = firstArg<Request>()
                val esLaColgada = n.incrementAndGet() == colgada
                mockk<Call> {
                    every { execute() } answers {
                        if (esLaColgada) {
                            enVuelo.countDown()
                            soltar.await(10, TimeUnit.SECONDS)
                            ok(peticion)
                        } else {
                            otras(peticion)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `la carga de quien salio no vuelve a prender Cargando productos cuando la de la cajera ya termino`() = runBlocking {
        // La 1.ª petición es la de la cajera (contesta al momento); la 2.ª, la vieja, se queda viajando.
        val cliente = Cliente(colgada = 2, otras = ::conProductos, ok = ::conProductos)
        val repo = ProductsRepository(almacen, cliente.http, cache)

        val vieja = launch(Dispatchers.Default) { repo.fetchProducts() }
        assertTrue(enElDisco.await(10, TimeUnit.SECONDS))
        relevoPorPin()
        repo.fetchProducts() // la cajera entra y Cobrar carga su catálogo: termina antes de que la vieja salga del disco
        assertFalse(repo.isLoading.value)

        soltarDisco.countDown()
        assertTrue(cliente.enVuelo.await(10, TimeUnit.SECONDS))
        assertFalse("la cajera ya tiene su catálogo: no vuelve a decir «Cargando productos…»", repo.isLoading.value)
        assertNull(repo.error.value)

        cliente.soltar.countDown()
        vieja.join()
        assertFalse(repo.isLoading.value)
        assertNull(repo.error.value)
    }

    @Test
    fun `la carga de quien salio no apaga el Cargando de la cajera mientras su catalogo viaja`() = runBlocking {
        // La 1.ª petición es la de la cajera (se queda viajando); la 2.ª, la vieja, falla como sin red.
        val cliente = Cliente(colgada = 1, otras = { throw IOException("sin red") }, ok = ::conProductos)
        val repo = ProductsRepository(almacen, cliente.http, cache)

        val vieja = launch(Dispatchers.Default) { repo.fetchProducts() }
        assertTrue(enElDisco.await(10, TimeUnit.SECONDS))
        relevoPorPin()
        val nueva = launch(Dispatchers.Default) { repo.fetchProducts() }
        assertTrue(cliente.enVuelo.await(10, TimeUnit.SECONDS))

        soltarDisco.countDown()
        vieja.join()
        assertTrue("Cobrar sigue diciendo «Cargando productos…», no «No hay productos»", repo.isLoading.value)
        assertNull("y sin el error de la carga de quien salió", repo.error.value)

        cliente.soltar.countDown()
        nueva.join()
        assertFalse(repo.isLoading.value)
        assertTrue(repo.products.value.isNotEmpty())
    }

    @Test
    fun `sin relevo dos cargas de la misma cajera dejan el indicador apagado al terminar`() = runBlocking {
        soltarDisco.countDown()
        val cliente = Cliente(colgada = 1, otras = ::conProductos, ok = ::conProductos)
        val repo = ProductsRepository(almacen, cliente.http, cache)

        val primera = launch(Dispatchers.Default) { repo.fetchProducts() }
        assertTrue(cliente.enVuelo.await(10, TimeUnit.SECONDS))
        assertTrue(repo.isLoading.value)
        repo.fetchProducts()
        cliente.soltar.countDown()
        primera.join()
        assertFalse(repo.isLoading.value)
        assertNull(repo.error.value)
    }

    /**
     * Codex r1 de D16: con el catálogo vacío, el refresco automático tomó la sesión de la cajera justo en el relevo (o
     * simplemente coincidió con su carga) y su servidor contestó 503 antes que el de Cobrar. Antes apagaba «Cargando
     * productos…» y dejaba «Error al cargar productos (503)» mientras el catálogo de Cobrar seguía en camino. Ahora decide la
     * última carga en terminar.
     */
    @Test
    fun `un refresco que falla primero no apaga ni deja error mientras la carga de Cobrar sigue en camino`() = runBlocking {
        soltarDisco.countDown()
        // La 1.ª petición es la de Cobrar (se queda viajando); la 2.ª, la del refresco automático, contesta 503.
        val cliente = Cliente(colgada = 1, otras = caido, ok = ::conProductos)
        val repo = ProductsRepository(almacen, cliente.http, cache)

        val cobrar = launch(Dispatchers.Default) { repo.fetchProducts() }
        assertTrue(cliente.enVuelo.await(10, TimeUnit.SECONDS))
        repo.fetchProducts(enSegundoPlano = true)
        assertTrue("Cobrar sigue diciendo «Cargando productos…»", repo.isLoading.value)
        assertNull("sin el error del refresco", repo.error.value)

        cliente.soltar.countDown()
        cobrar.join()
        assertFalse(repo.isLoading.value)
        assertNull(repo.error.value)
        assertTrue(repo.products.value.isNotEmpty())
    }

    @Test
    fun `si la ultima carga en terminar falla su error si se ve`() = runBlocking {
        soltarDisco.countDown()
        val cliente = Cliente(colgada = 1, otras = caido, ok = caido)
        val repo = ProductsRepository(almacen, cliente.http, cache)

        val primera = launch(Dispatchers.Default) { repo.fetchProducts() }
        assertTrue(cliente.enVuelo.await(10, TimeUnit.SECONDS))
        repo.fetchProducts(enSegundoPlano = true)
        cliente.soltar.countDown()
        primera.join()
        assertFalse(repo.isLoading.value)
        assertEquals("Error al cargar productos (503)", repo.error.value)
    }

    /**
     * Codex r2 de D16: la carga de quien salió sigue en camino y la de la CAJERA falla primero. Su error se ve («Error al cargar
     * productos (503)», para que reintente): la carga de quien salió no se lo esconde al terminar después.
     */
    @Test
    fun `la carga de quien salio no le esconde a la cajera el error de la suya`() = runBlocking {
        soltarDisco.countDown()
        val cliente = Cliente(colgada = 1, otras = caido, ok = { throw IOException("sin red") })
        val repo = ProductsRepository(almacen, cliente.http, cache)

        val vieja = launch(Dispatchers.Default) { repo.fetchProducts() }
        assertTrue(cliente.enVuelo.await(10, TimeUnit.SECONDS))
        relevoPorPin()
        repo.fetchProducts()
        assertEquals("Error al cargar productos (503)", repo.error.value)
        assertFalse(repo.isLoading.value)

        cliente.soltar.countDown()
        vieja.join()
        assertEquals("la de quien salió no lo borra", "Error al cargar productos (503)", repo.error.value)
        assertFalse(repo.isLoading.value)
    }

    /**
     * Codex r2 de D16: cerrar sesión y entrar por correo en OTRA sucursal no pasa por `clearCache()`. La carga de la sucursal
     * anterior que sigue en camino no deja «Cargando productos…» girando cuando la de la nueva ya terminó.
     */
    @Test
    fun `entrar en otra sucursal con una carga vieja en camino no deja el indicador girando`() = runBlocking {
        soltarDisco.countDown()
        val cliente = Cliente(colgada = 1, otras = ::conProductos, ok = ::conProductos)
        val repo = ProductsRepository(almacen, cliente.http, cache)

        val vieja = launch(Dispatchers.Default) { repo.fetchProducts() }
        assertTrue(cliente.enVuelo.await(10, TimeUnit.SECONDS))
        entrarEnOtraSucursal("venue-b")
        repo.fetchProducts()
        assertFalse(repo.isLoading.value)

        cliente.soltar.countDown()
        vieja.join()
        assertFalse(repo.isLoading.value)
        assertNull(repo.error.value)
    }
}
