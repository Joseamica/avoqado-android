package com.avoqado.pos.articles

import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.NO_SABEMOS_SI_SE_CREO
import com.avoqado.pos.articles.data.NO_SABEMOS_SI_SE_GUARDO
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * D23: la hoja de cupón o de descuento enseña lo que tenga `errorMessage`. Tiene que ser el motivo real del rechazo del
 * SERVIDOR; sin red, decirlo; y una página que no es nuestra API (502 de Render) nunca llega a la pantalla.
 */
class CuponesYDescuentosMotivoDelRechazoTest {
    private val guardados: List<Pair<String, suspend (ArticlesRepository) -> Boolean>> = listOf(
        "Error al crear cupón" to { it.createCoupon("{}") },
        "Error al actualizar cupón" to { it.updateCoupon("cupon-1", "{}") },
        "Error al crear descuento" to { it.createDiscount("{}") },
        "Error al actualizar descuento" to { it.updateDiscount("descuento-1", "{}") },
    )

    @Test
    fun `un 400 deja el motivo que mando el servidor`() = runTest {
        val motivo = "Los límites de uso van de 1 en adelante; déjalo vacío para que sea ilimitado"
        guardados.forEach { (_, guardar) ->
            val repository = repositorio(clientQueResponde(400, """{"success":false,"message":"$motivo"}"""))

            assertFalse(guardar(repository))
            assertEquals(motivo, repository.errorMessage.value)
        }
    }

    @Test
    fun `sin red dice que no hay conexion`() = runTest {
        guardados.forEach { (_, guardar) ->
            val call = mockk<Call>()
            every { call.execute() } throws java.net.UnknownHostException("Unable to resolve host")
            val repository = repositorio(mockk { every { newCall(any()) } returns call })

            assertFalse(guardar(repository))
            assertEquals("Sin conexión. Revisa la red e inténtalo de nuevo.", repository.errorMessage.value)
        }
    }

    @Test
    fun `una conexion que se corta a media peticion dice que no sabemos, sin texto tecnico`() = runTest {
        for (corte in listOf(java.net.SocketException("Connection reset"), java.io.IOException("unexpected end of stream on http://127.0.0.1:3079/..."))) {
            guardados.forEach { (respaldo, guardar) ->
                val call = mockk<Call>()
                every { call.execute() } throws corte
                val repository = repositorio(mockk { every { newCall(any()) } returns call })

                assertFalse(guardar(repository))
                assertEquals(if ("crear" in respaldo) NO_SABEMOS_SI_SE_CREO else NO_SABEMOS_SI_SE_GUARDO, repository.errorMessage.value)
            }
        }
    }

    @Test
    fun `una respuesta que no es de la API cae al texto propio`() = runTest {
        guardados.forEach { (respaldo, guardar) ->
            val repository = repositorio(clientQueResponde(500, "<html>Internal Server Error</html>"))

            assertFalse(guardar(repository))
            assertEquals(respaldo, repository.errorMessage.value)
        }
    }

    /** hz:212e7ce1:D2 (Codex r1 #3): el intermediario perdió la respuesta; el SERVIDOR pudo haber guardado. Con su propio motivo, sí se sabe. */
    @Test
    fun `un 502 a 504 del intermediario dice que no sabemos`() = runTest {
        for (code in 502..504) guardados.forEach { (respaldo, guardar) ->
            val intermediario = repositorio(clientQueResponde(code, "<html>$code</html>"))
            assertFalse(guardar(intermediario))
            assertEquals(respaldo, if ("crear" in respaldo) NO_SABEMOS_SI_SE_CREO else NO_SABEMOS_SI_SE_GUARDO, intermediario.errorMessage.value)

            val nuestro = repositorio(clientQueResponde(code, """{"message":"Estamos en mantenimiento"}"""))
            assertFalse(guardar(nuestro))
            assertEquals("Estamos en mantenimiento", nuestro.errorMessage.value)
        }
    }

    /**
     * Codex r1 #2: tras un corte se relee la lista; si esa respuesta llega después de la que confirmó el siguiente guardado, enseñaría lo viejo
     * y guardar sin tocar ya no lo corregiría.
     */
    @Test
    fun `una lectura que llega tarde no pisa a la mas nueva`() = runBlocking {
        val listas: List<Pair<suspend (ArticlesRepository) -> Result<Unit>, (ArticlesRepository) -> List<String>>> = listOf(
            Pair({ it.fetchCategories() }, { r -> r.categories.value.map { it.id } }),
            Pair({ it.fetchModifierGroups() }, { r -> r.modifierGroups.value.map { it.id } }),
            Pair({ it.fetchDiscounts() }, { r -> r.discounts.value.map { it.id } }),
            Pair({ it.fetchCoupons() }, { r -> r.coupons.value.map { it.id } }),
            Pair({ it.fetchCreditPacks() }, { r -> r.creditPacks.value.map { it.id } }),
        )
        listas.forEach { (leer, ids) ->
            val salio = CountDownLatch(1)
            val yaEstaLaNueva = CountDownLatch(1)
            val lecturas = AtomicInteger()
            val cliente = OkHttpClient.Builder().addInterceptor { chain ->
                val cual = lecturas.incrementAndGet()
                if (cual == 1) {
                    salio.countDown()
                    yaEstaLaNueva.await(5, TimeUnit.SECONDS)
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("-").body(
                    """[{"id":"${if (cual == 1) "vieja" else "nueva"}","name":"N","code":"C","type":"PERCENTAGE","value":1,"price":1,"discountId":"d","scope":"ORDER"}]"""
                        .toResponseBody("application/json".toMediaType()),
                ).build()
            }.build()
            val repository = repositorio(cliente)

            val tardia = async(Dispatchers.IO) { leer(repository) }
            salio.await(5, TimeUnit.SECONDS)
            leer(repository)
            assertEquals(listOf("nueva"), ids(repository))
            yaEstaLaNueva.countDown()
            tardia.await()
            assertEquals(listOf("nueva"), ids(repository))
        }
    }

    private fun repositorio(client: OkHttpClient) = ArticlesRepository(
        mockk<SecureStorage> { every { venueId } returns "venue-1"; every { generacion } returns 0L },
        client,
        mockk(relaxed = true),
    )

    private fun clientQueResponde(status: Int, body: String): OkHttpClient {
        val call = mockk<Call>()
        every { call.execute() } returns Response.Builder()
            .request(Request.Builder().url("https://api.avoqado.io/test").build())
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("Rechazo")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
        return mockk { every { newCall(any()) } returns call }
    }
}
