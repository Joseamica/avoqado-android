package com.avoqado.pos.articles

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.ArticlesRepository.Lectura
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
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
 * IVA por producto, plan 7 (D2, spec §10; r1 #10): abrir Artículos SIN red después de matar la app enseña el catálogo guardado
 * —el mismo que usa el cobro— con el IVA de cada producto. El repositorio es NUEVO (como tras reiniciar el proceso) y el DAO es
 * el almacenamiento durable (Room en producción); encima va el `PayloadCache` real.
 */
class CatalogoGuardadoEnArticulosTest {

    /** Lo que Room tendría en disco, con el mismo contrato que `CachedPayloadDao` para las llaves que usa `PayloadCache`. */
    private fun disco(): CachedPayloadDao {
        val filas = mutableMapOf<String, CachedPayloadEntity>()
        val dao = mockk<CachedPayloadDao>()
        coEvery { dao.get(any()) } answers { filas[firstArg()] }
        coEvery { dao.upsert(any()) } answers { firstArg<CachedPayloadEntity>().let { filas[it.cacheKey] = it } }
        coEvery { dao.delete(any()) } answers { filas.remove(firstArg<String>()); Unit }
        coEvery { dao.deleteOtherVenues(any()) } answers { filas.values.removeAll { it.venueId != firstArg<String>() }; Unit }
        return dao
    }

    private val secureStorage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }
    private val sinRed = mockk<OkHttpClient> {
        every { newCall(any()) } returns mockk<Call> { every { execute() } throws IOException("sin red") }
    }

    private suspend fun guardarCatalogo(disco: CachedPayloadDao, vararg productos: Product) {
        // Lo que guardó `ProductsRepository` la última vez que hubo red (mismo serializador).
        PayloadCache(disco).save(
            PayloadCache.TYPE_PRODUCTS, "venue-1",
            Json.encodeToString(ListSerializer(Product.serializer()), productos.toList()),
        )
    }

    @Test
    fun `P1 sin red tras reiniciar - Articulos muestra el catalogo guardado con su IVA y lo dice`() = runTest {
        val disco = disco()
        guardarCatalogo(
            disco,
            Product(id = "p1", name = "GRN TURISMO 2 KG", priceValue = 520.0, ivaTratamiento = "IVA_0", category = ProductCategory(id = "c1", name = "Café")),
        )

        val repo = ArticlesRepository(secureStorage, sinRed, PayloadCache(disco))
        repo.fetchProducts()

        assertEquals("sin red, Artículos enseña el catálogo guardado", 1, repo.products.value.size)
        assertEquals("la lectura falló: no se vuelve a pedir en cada refresco", Lectura.Fallida(FalloDeLectura.SIN_RED), repo.lecturas.value[ArticleSection.PRODUCTS])
        val producto = repo.products.value.single()
        assertEquals("GRN TURISMO 2 KG", producto.name)
        assertEquals(520.0, producto.price)
        assertEquals("IVA_0", producto.ivaTratamiento)
        assertTrue("la ficha que se abra de aquí es de sólo lectura", producto.desdeCatalogoGuardado)
        assertTrue(repo.vistaSinConexion.value)
        assertNull("no es un error: es el catálogo guardado", repo.errorMessage.value)

        // Las categorías tampoco bajan sin red: la banda ámbar ya lo dice, sin un aviso rojo encima (como iOS).
        repo.fetchCategories()
        assertNull(repo.errorMessage.value)
        assertEquals("con su categoría aunque las categorías no bajen", "Café", repo.products.value.single().category?.name)
    }

    private fun servidorQueContesta(vararg respuestas: Pair<Int, String>): OkHttpClient {
        val cola = ArrayDeque(respuestas.toList())
        return mockk {
            every { newCall(any()) } answers {
                mockk<Call> {
                    every { execute() } answers {
                        val (codigo, cuerpo) = cola.removeFirstOrNull() ?: throw IOException("sin red")
                        if (codigo == 0) throw IOException("sin red")
                        Response.Builder()
                            .request(Request.Builder().url("http://localhost/").build())
                            .protocol(Protocol.HTTP_1_1).code(codigo).message("")
                            .body(cuerpo.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }
            }
        }
    }

    @Test
    fun `hz-4e87da3e-D4 un 401 de relevo no vacia la lista de quien esta - un 401 sin marca si`() = runTest {
        // El caso: GERENTE A tiene «Artículos» abierto → CAJERA B teclea su PIN → una carga de productos de A llega tarde y el
        // SERVIDOR contesta 401 «fue un relevo» → ⚠️ antes vaciaba la lista y podía salir «Error al cargar productos».
        val repo = ArticlesRepository(
            secureStorage,
            servidorQueContesta(
                200 to """{"success":true,"data":[{"id":"p1","name":"GRN TURISMO 2 KG","price":480.0}]}""",
                401 to """{"message":"Sesión cerrada. Inicia sesión de nuevo.","code":"SESSION_SWITCHED_USER"}""",
                401 to """{"message":"Sesión cerrada. Inicia sesión de nuevo.","code":"SESSION_CLOSED"}""",
            ),
            PayloadCache(disco()),
        )

        repo.fetchProducts()
        repo.fetchProducts()
        assertEquals("el 401 de relevo no vacía nada", 1, repo.products.value.size)

        repo.fetchProducts()
        assertTrue("un 401 sin la marca de relevo sigue siendo un «no»", repo.products.value.isEmpty())
    }

    /** El 403 EXACTO de `checkPermission` (`checkPermission.middleware.ts`): trae `required` (D7, Codex r2). */
    private val negadoPorAvoqado =
        403 to """{"error":"Forbidden","message":"Permission 'menu:read' required","required":"menu:read","userRole":"MANAGER"}"""

    @Test
    fun `un 403 de Avoqado no es sin red - a quien el servidor le niega la lista no se le ensena el catalogo guardado`() = runTest {
        // hz:5fad4f26:D4 (Codex r1): con `tpv-products:write` y sin `menu:read` la lectura contesta 403; antes la pantalla
        // sacaba del disco el catálogo que guardó otra persona y lo presentaba como «sin conexión».
        val disco = disco()
        guardarCatalogo(disco, Product(id = "p1", name = "GRN TURISMO 2 KG", priceValue = 520.0))
        val repo = ArticlesRepository(secureStorage, servidorQueContesta(negadoPorAvoqado), PayloadCache(disco))

        repo.fetchProducts()

        assertTrue(repo.products.value.isEmpty())
        assertFalse(repo.vistaSinConexion.value)
    }

    @Test
    fun `un 403 de Avoqado vacia la lista ya cargada y despues sin red tampoco ensena la copia guardada`() = runTest {
        // Codex r2: la lista que ya estaba en pantalla se quedaba visible tras el «no»; y al fallar la red después, volvía la copia.
        val disco = disco()
        guardarCatalogo(disco, Product(id = "p1", name = "GRN TURISMO 2 KG", priceValue = 520.0))
        val repo = ArticlesRepository(
            secureStorage,
            servidorQueContesta(200 to """{"success":true,"data":[{"id":"p1","name":"GRN TURISMO 2 KG","price":480.0}]}""", negadoPorAvoqado, 0 to ""),
            PayloadCache(disco),
        )

        repo.fetchProducts()
        assertEquals(1, repo.products.value.size)

        repo.fetchProducts()
        assertTrue("el «no» vacía lo que ya se veía", repo.products.value.isEmpty())

        repo.fetchProducts()
        assertTrue("sin red después del «no» no vuelve la copia guardada", repo.products.value.isEmpty())
        assertFalse(repo.vistaSinConexion.value)
    }

    @Test
    fun `un 403 de un intermediario sin nuestro JSON si cuenta como sin red`() = runTest {
        // Codex r2: el portal de un WiFi o un proxy contesta 403 en HTML; ahí la copia guardada sí sirve.
        val disco = disco()
        guardarCatalogo(disco, Product(id = "p1", name = "GRN TURISMO 2 KG", priceValue = 520.0))
        val repo = ArticlesRepository(secureStorage, servidorQueContesta(403 to "<html>Acceso restringido</html>"), PayloadCache(disco))

        repo.fetchProducts()

        assertEquals(listOf("GRN TURISMO 2 KG"), repo.products.value.map { it.name })
        assertTrue(repo.vistaSinConexion.value)
    }

    @Test
    fun `sin permiso de leer el menu tampoco se ensena la copia guardada aunque falle la red`() = runTest {
        // Codex r3: una gerente con `tpv-products:write` y sin `menu:read`; la primera consulta falla por red.
        val sinLeerMenu = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "venue-1"
            every { userRole } returns "MANAGER"
            every { venuePermissions } returns listOf("tpv-products:write", "orders:read")
            every { listaDePermisosVigente } returns true
        }
        val disco = disco()
        guardarCatalogo(disco, Product(id = "p1", name = "GRN TURISMO 2 KG", priceValue = 520.0))
        val repo = ArticlesRepository(sinLeerMenu, sinRed, PayloadCache(disco))

        repo.fetchProducts()

        assertTrue(repo.products.value.isEmpty())
        assertFalse(repo.vistaSinConexion.value)
    }

    @Test
    fun `si entra otra persona mientras se lee el disco la copia guardada no se publica`() = runTest {
        // Codex r2: la lectura del disco suspende; la respuesta de quien salió volvía a llenar la lista ya vaciada.
        var generacion = 7L
        val sesion = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "venue-1"
            every { this@mockk.generacion } answers { generacion }
        }
        val disco = disco()
        guardarCatalogo(disco, Product(id = "p1", name = "GRN TURISMO 2 KG", priceValue = 520.0))
        val lento = mockk<CachedPayloadDao>()
        coEvery { lento.get(any()) } coAnswers {
            generacion = 8L // «Cambiar usuario» mientras se lee el disco
            disco.get(firstArg())
        }
        val repo = ArticlesRepository(sesion, sinRed, PayloadCache(lento))

        repo.fetchProducts()

        assertTrue(repo.products.value.isEmpty())
        assertFalse(repo.vistaSinConexion.value)
    }

    /** hz:212e7ce1:D2 (Codex r3 #5): al abrir un descuento se vuelve a pedir la lista; la copia vieja del disco no la pisa. */
    @Test
    fun `si la lista del servidor llega mientras se lee el disco, la copia guardada no la pisa`() = runTest {
        val disco = disco()
        guardarCatalogo(disco, Product(id = "p1", name = "Copia vieja", priceValue = 520.0))
        val lento = mockk<CachedPayloadDao>()
        lateinit var repo: ArticlesRepository
        coEvery { lento.get(any()) } coAnswers {
            repo.fetchProducts()
            disco.get(firstArg())
        }
        repo = ArticlesRepository(secureStorage, servidorQueContesta(0 to "", 200 to """[{"id":"p1","name":"Al día","price":480.0}]"""), PayloadCache(lento))

        repo.fetchProducts()

        assertEquals("Al día", repo.products.value.single().name)
        assertFalse(repo.vistaSinConexion.value)
    }

    /** hz:212e7ce1:D2 (Codex r4 #5): dos lecturas a la vez; la segunda falla y enseña el disco, y luego contesta la primera. */
    @Test
    fun `la copia guardada no descarta la respuesta del servidor que venia en camino`() = runBlocking<Unit> {
        val disco = disco()
        guardarCatalogo(disco, Product(id = "p1", name = "Copia vieja", priceValue = 520.0))
        val salio = CountDownLatch(1)
        val yaPaso = CountDownLatch(1)
        val lecturas = AtomicInteger()
        val cliente = OkHttpClient.Builder().addInterceptor { chain ->
            if (lecturas.incrementAndGet() > 1) throw IOException("sin red")
            salio.countDown()
            yaPaso.await(5, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("-")
                .body("""[{"id":"p1","name":"Al día","price":480.0}]""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val repo = ArticlesRepository(secureStorage, cliente, PayloadCache(disco))

        val primera = async(Dispatchers.IO) { repo.fetchProducts() }
        salio.await(5, TimeUnit.SECONDS)
        repo.fetchProducts()
        assertEquals("Copia vieja", repo.products.value.single().name)
        yaPaso.countDown()
        primera.await()

        assertEquals("Al día", repo.products.value.single().name)
        assertFalse(repo.vistaSinConexion.value)
    }

    @Test
    fun `sin red y sin catalogo guardado - la seccion dice que no hay conexion`() = runTest {
        val repo = ArticlesRepository(secureStorage, sinRed, PayloadCache(disco()))
        repo.fetchProducts()
        assertTrue(repo.products.value.isEmpty())
        assertFalse(repo.vistaSinConexion.value)
        assertEquals(Lectura.Fallida(FalloDeLectura.SIN_RED), repo.lecturas.value[ArticleSection.PRODUCTS])
    }

    @Test
    fun `al volver la red el aviso se quita y la lista nueva ya no es de lectura`() = runTest {
        val disco = disco()
        guardarCatalogo(disco, Product(id = "p1", name = "GRN TURISMO 2 KG", priceValue = 520.0, ivaTratamiento = "IVA_0"))
        var conRed = false
        val cliente = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                mockk<Call> {
                    if (conRed) {
                        every { execute() } returns Response.Builder()
                            .request(Request.Builder().url("https://api.avoqado.io/test").build())
                            .protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("""{"success":true,"data":[{"id":"p1","name":"GRN TURISMO 2 KG","price":480.0,"ivaTratamiento":"IVA_0"}]}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    } else {
                        every { execute() } throws IOException("sin red")
                    }
                }
            }
        }
        val repo = ArticlesRepository(secureStorage, cliente, PayloadCache(disco))
        repo.fetchProducts()
        assertTrue(repo.vistaSinConexion.value)

        conRed = true
        repo.fetchProducts()

        assertFalse(repo.vistaSinConexion.value)
        assertEquals(480.0, repo.products.value.single().price)
        assertFalse(repo.products.value.single().desdeCatalogoGuardado)
    }

    @Test
    fun `el catalogo guardado de una version anterior (sin ivaTratamiento) abre igual y dice consultalo`() {
        val viejo = Json { ignoreUnknownKeys = true }.decodeFromString(ListSerializer(Product.serializer()), """[{"id":"p1","name":"Café","price":50.0}]""")
        assertNull(viejo.single().ivaTratamiento)
        assertEquals("IVA: consúltalo en el dashboard", com.avoqado.pos.articles.data.model.IvaEnLectura.titulo(viejo.single().ivaTratamiento))
    }
}
