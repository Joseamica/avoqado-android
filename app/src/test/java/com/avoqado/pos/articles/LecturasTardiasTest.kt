package com.avoqado.pos.articles

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** hz:212e7ce1:D2: las listas de «Artículos» enseñan lo último que se supo, aunque una respuesta vieja llegue después. */
class LecturasTardiasTest {
    /** Una lista de Artículos: su permiso, cómo se lee, cómo se guarda uno de sus datos y qué enseña. */
    private class Lista(
        val seccion: ArticleSection,
        val permiso: String,
        val leer: suspend (ArticlesRepository) -> Result<Unit>,
        val guardar: suspend (ArticlesRepository) -> Boolean,
        val ids: (ArticlesRepository) -> List<String>,
    )

    private val listas = listOf(
        Lista(ArticleSection.PRODUCTS, "menu:read", { it.fetchProducts() }, { it.updateProduct("x", "{}") }) { r -> r.products.value.map { it.id } },
        Lista(ArticleSection.CATEGORIES, "menu:read", { it.fetchCategories() }, { it.updateCategory("x", "{}") }) { r -> r.categories.value.map { it.id } },
        Lista(ArticleSection.MODIFIERS, "menu:read", { it.fetchModifierGroups() }, { it.updateModifierGroup("x", "{}") }) { r ->
            r.modifierGroups.value.map { it.id }
        },
        Lista(ArticleSection.DISCOUNTS, "discounts:read", { it.fetchDiscounts() }, { it.updateDiscount("x", "{}") }) { r -> r.discounts.value.map { it.id } },
        Lista(ArticleSection.COUPONS, "coupons:read", { it.fetchCoupons() }, { it.updateCoupon("x", "{}") }) { r -> r.coupons.value.map { it.id } },
        Lista(ArticleSection.CREDIT_PACKS, "creditPacks:read", { it.fetchCreditPacks() }, { it.updateCreditPack("x", "{}") }) { r ->
            r.creditPacks.value.map { it.id }
        },
    )

    /** La primera lectura de cada lista contesta [primera], pero hasta después de [mientras]; las demás, [siguientes]. Los guardados entran. */
    private fun conLaPrimeraLecturaTarde(
        primera: (Lista) -> Pair<Int, String>,
        siguientes: Pair<Int, String>,
        mientras: suspend (Lista, ArticlesRepository) -> Unit,
        alFinal: (Lista, ArticlesRepository, Result<Unit>) -> Unit,
    ) = runBlocking {
        listas.forEach { lista ->
            val salio = CountDownLatch(1)
            val yaPaso = CountDownLatch(1)
            val lecturas = AtomicInteger()
            val repository = repositorio(
                OkHttpClient.Builder().addInterceptor { chain ->
                    val (codigo, cuerpo) = when {
                        chain.request().method != "GET" -> 200 to """{"success":true}"""
                        lecturas.incrementAndGet() > 1 -> siguientes
                        else -> {
                            salio.countDown()
                            yaPaso.await(5, TimeUnit.SECONDS)
                            primera(lista)
                        }
                    }
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(codigo).message("-")
                        .body(cuerpo.toResponseBody("application/json".toMediaType())).build()
                }.build(),
            )

            val tardia = async(Dispatchers.IO) { lista.leer(repository) }
            salio.await(5, TimeUnit.SECONDS)
            mientras(lista, repository)
            yaPaso.countDown()
            alFinal(lista, repository, tardia.await())
        }
    }

    private fun conUno(id: String) =
        """[{"id":"$id","name":"N","code":"C","type":"PERCENTAGE","value":1,"price":1,"discountId":"d","scope":"ORDER"}]"""

    /**
     * Codex r1 #2: tras un corte se relee la lista; si esa respuesta llega después de la que confirmó el siguiente guardado,
     * enseñaría lo viejo y guardar sin tocar ya no lo corregiría. Cuenta como fallo: quien insiste vuelve a leer (Codex r2 #8).
     */
    @Test
    fun `una lectura que llega tarde no pisa a la mas nueva`() = conLaPrimeraLecturaTarde(
        primera = { 200 to conUno("vieja") },
        siguientes = 200 to conUno("nueva"),
        mientras = { lista, repository -> lista.leer(repository) },
    ) { lista, repository, tardia ->
        assertEquals("${lista.seccion}", listOf("nueva"), lista.ids(repository))
        assertTrue("${lista.seccion}", tardia.isFailure)
    }

    /** Codex r2 #5: el guardado entró y su recarga no; la que salió antes de él trae lo de antes. */
    @Test
    fun `una lectura que salio antes de un guardado confirmado ya no se pone`() = conLaPrimeraLecturaTarde(
        primera = { 200 to conUno("vieja") },
        siguientes = 500 to "{}",
        mientras = { lista, repository -> assertTrue("${lista.seccion}", lista.guardar(repository)) },
    ) { lista, repository, tardia ->
        assertEquals("${lista.seccion}", emptyList<String>(), lista.ids(repository))
        assertTrue("${lista.seccion}", tardia.isFailure)
    }

    /** Codex r2 #7: vaciar la lista le borraba al cupón a medio escribir el descuento que ya había elegido. */
    @Test
    fun `un no que llega tarde no vacia la lista que ya se pudo leer`() = conLaPrimeraLecturaTarde(
        primera = { 403 to """{"error":"Forbidden","message":"Sin permiso","required":"${it.permiso}"}""" },
        siguientes = 200 to conUno("nueva"),
        mientras = { lista, repository -> lista.leer(repository) },
    ) { lista, repository, tardia ->
        assertEquals("${lista.seccion}", listOf("nueva"), lista.ids(repository))
        assertFalse("${lista.seccion}", lista.seccion in repository.listasNegadas.value)
        assertTrue("${lista.seccion}", tardia.isFailure)
    }

    private fun repositorio(client: OkHttpClient) = ArticlesRepository(
        mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "venue-1"
            every { generacion } returns 0L
        },
        client,
        mockk(relaxed = true),
    )
}
