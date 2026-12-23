package com.avoqado.pos.pos.data

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.pos.data.model.CreateProductRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.Collections

/**
 * hz:310453f8:D14: «Crear producto» (Cobrar y Artículos) nunca dice que falló si el SERVIDOR sí lo guardó, y volver a guardar no
 * deja dos. Un SERVIDOR de prueba con la regla del real: la misma `Idempotency-Key` contesta lo que ya hizo. Puede guardar y
 * perder la respuesta.
 */
class ProductoSinRespuestaTest {
    private lateinit var server: MockWebServer
    private val storage = mockk<SecureStorage>(relaxed = true)
    private lateinit var cliente: OkHttpClient

    private val creados = Collections.synchronizedList(mutableListOf<String>())
    private val porLlave = Collections.synchronizedMap(HashMap<String, String>())
    private val llaves = Collections.synchronizedList(mutableListOf<String?>())
    private val cuerpos = Collections.synchronizedList(mutableListOf<String>())

    /** Cuántas respuestas de alta se pierden (después de guardar), en orden. */
    private var perder = 0

    private fun atender(r: RecordedRequest): MockResponse {
        if (r.method != "POST") return MockResponse().setBody("""{"success":true,"data":[]}""")
        val llave = r.getHeader("Idempotency-Key")
        llaves += llave
        cuerpos += r.body.readUtf8()
        val respuesta = llave?.let { porLlave[it] } ?: run {
            val id = "p${creados.size + 1}"
            creados += id
            """{"success":true,"data":{"id":"$id","name":"Café"}}""".also { if (llave != null) porLlave[llave] = it }
        }
        if (perder > 0) {
            perder--
            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        return MockResponse().setResponseCode(201).setBody(respuesta)
    }

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = atender(request)
        }
        // 127.0.0.1 literal: «localhost» tiene dos direcciones en GitHub y, tras un corte, el segundo envío se iba a la otra.
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        every { storage.venueId } returns "venue-1"
        every { storage.generacion } returns 7L
        cliente = OkHttpClient.Builder()
            .addInterceptor { cadena ->
                val original = cadena.request()
                val url = original.url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build()
                cadena.proceed(original.newBuilder().url(url).build())
            }
            .retryOnConnectionFailure(false) // cada envío de la prueba es uno
            .build()
    }

    @After fun tearDown() = server.shutdown()

    private fun caja() = ProductsRepository(storage, cliente, mockk(relaxed = true))
    private fun articulos() = ArticlesRepository(storage, cliente, mockk(relaxed = true))

    private val pedido = CreateProductRequest(name = "Café", price = 25.0, sku = "12345AB")
    private val alta = """{"name":"Café","price":25.0}"""

    @Test fun `Cobrar - se guardo y se perdio la respuesta - sigue con el producto`() = runTest {
        perder = 1
        assertEquals("p1", caja().createProduct(pedido).getOrNull()?.id)
        assertEquals("un solo producto", 1, creados.size)
        assertEquals("la repetición lleva la misma llave", 1, llaves.toSet().size)
    }

    @Test fun `Cobrar - sigue sin respuesta - no se pudo confirmar, y el siguiente Guardar lo encuentra`() = runTest {
        perder = 2
        val repo = caja()
        val fallo = repo.createProduct(pedido).exceptionOrNull()?.message.orEmpty()
        assertTrue(fallo, fallo.startsWith("No se pudo confirmar"))
        assertEquals("p1", repo.createProduct(pedido).getOrNull()?.id)
        assertEquals(1, creados.size)
    }

    @Test fun `Articulos - se guardo y se perdio la respuesta - dice que si`() = runTest {
        perder = 1
        assertTrue(articulos().createProduct(alta))
        assertEquals(1, creados.size)
    }

    @Test fun `Articulos - sigue sin respuesta - no se pudo confirmar, y volver a guardar no duplica`() = runTest {
        perder = 2
        val repo = articulos()
        assertEquals(false, repo.createProduct(alta))
        val aviso = repo.errorMessage.value.orEmpty()
        assertTrue(aviso, aviso.startsWith("No se pudo confirmar"))
        assertTrue(repo.createProduct(alta))
        assertEquals(1, creados.size)
    }

    // El SKU inventado vive en el repositorio (uno por app): la pantalla se rehace al entrar otra persona y uno nuevo dejaba dos.
    @Test fun `Articulos - sin SKU, repetir lo no confirmado manda el mismo SKU, y tras guardarse, otro`() = runTest {
        perder = 2
        val repo = articulos()
        repeat(3) { repo.createProduct(alta) }
        val skus = cuerpos.map { Regex("\"sku\":\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
        assertEquals("todos los envíos llevan SKU: $skus", 0, skus.count { it == null })
        assertEquals("los de la misma alta, el mismo: $skus", 1, skus.dropLast(1).toSet().size)
        assertTrue("la siguiente, otro: $skus", skus.last() != skus.first())
    }

    @Test fun `no salio de la tablet - lo dice`() = runTest {
        server.shutdown()
        val fallo = caja().createProduct(pedido).exceptionOrNull()?.message.orEmpty()
        assertTrue(fallo, fallo.startsWith("Sin conexión"))
        val repo = articulos()
        assertEquals(false, repo.createProduct(alta))
        assertTrue(repo.errorMessage.value.orEmpty().startsWith("Sin conexión"))
    }
}
