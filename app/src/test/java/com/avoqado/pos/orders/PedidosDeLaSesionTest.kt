package com.avoqado.pos.orders

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.lan.DuenoDeCuentas
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.orders.data.CopiaDeCuentas
import com.avoqado.pos.orders.data.PedidosDeLaSesion
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Un «Pedidos» por persona ([PedidosDeLaSesion]). En una PC compartida, quien entra con su PIN no hereda la lista, el pedido
 * abierto ni la espera de red de quien salió: estrena repositorio, como un POS recién abierto. Lo que quedó en vuelo de quien
 * salió termina en SU repositorio y sigue llegando a la copia sin red y a los avisos de cierre, que son de la sucursal.
 *
 * El servidor es un interceptor de OkHttp: el repositorio corre entero, sin dobles encima.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PedidosDeLaSesionTest {
    @get:Rule val main = MainDispatcherRule()

    private val disco = mutableMapOf<String, PayloadCache.Cached>()
    private val cache = mockk<PayloadCache> {
        coEvery { loadDurable(any(), any()) } answers { disco["${firstArg<String>()}|${secondArg<String>()}"] }
        coEvery { saveDurable(any(), any(), any()) } answers {
            disco["${firstArg<String>()}|${secondArg<String>()}"] = PayloadCache.Cached(thirdArg(), 0)
        }
    }
    private val dueno = mockk<DuenoDeCuentas>(relaxed = true)
    private val copia = CopiaDeCuentas(cache, null, javax.inject.Provider { dueno })
        .also { it.ahora = { 1_000_000_000L }; it.io = Dispatchers.Unconfined }

    private var gen = 1L
    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } returns "v1"
        every { it.generacion } answers { gen }
    }
    private fun entra() { gen++ }

    /** Lo que contesta el servidor a cada petición: (código, cuerpo), o lanza si no hay red. */
    @Volatile private var servidor: (Request) -> Pair<Int, String> = { 200 to lista(cuenta("X")) }
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val (codigo, cuerpo) = servidor(chain.request())
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(codigo).message("prueba")
            .body(cuerpo.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private val pedidos = PedidosDeLaSesion(storage, client, copia)

    private fun cuenta(id: String, status: String = "PENDING", pago: String = "PENDING") =
        """{"id":"$id","status":"$status","paymentStatus":"$pago","source":"AVOQADO_ANDROID","esDeMesa":false,""" +
            """"createdAt":"2026-11-10T18:00:00Z","pagosCompletados":0,"saldoPendienteCents":6000}"""
    private fun lista(vararg cuentas: String) = """{"data":[${cuentas.joinToString(",")}],"meta":{"total":${cuentas.size},"page":1,"pageCount":1}}"""
    private suspend fun enLaCopia() = copia.cuentas("v1").map { it.cuenta.id }

    @Test fun `la misma persona recibe siempre su mismo Pedidos`() {
        assertSame(pedidos.actual(), pedidos.actual())
    }

    @Test fun `quien entra con su PIN estrena Pedidos - ni la lista ni la espera de red de quien salio`() = runTest {
        val gerente = pedidos.actual()
        gerente.loadOrders(page = 1, search = null, status = null)
        assertEquals("la gerente ve su lista", listOf("X"), gerente.orders.value.map { it.id })
        servidor = { throw UnknownHostException("sin red") }
        gerente.loadOrders(page = 1, search = null, status = null) // se va la red: ve la copia y espera la red
        assertTrue(gerente.listaEsperaLaRed)

        entra() // «Cambiar usuario»: la cajera teclea su PIN
        val cajera = pedidos.actual()

        assertNotSame("es otro repositorio", gerente, cajera)
        assertEquals("sin la lista de la gerente", emptyList<String>(), cajera.orders.value.map { it.id })
        assertNull("sin su aviso", cajera.avisoDeLaLista.value)
        assertEquals("sin su espera de red: «Usar puntos» no pide la lista de más (Codex código r10 y r11)", false, cajera.listaEsperaLaRed)
        assertSame("y sigue siendo el suyo mientras no entre nadie más", cajera, pedidos.actual())
        assertEquals("la copia sin red es de la sucursal: sigue ahí", listOf("X"), enLaCopia())
    }

    @Test fun `lo que la gerente dejo en vuelo llega a la copia y al aviso de cierre pero no se le pinta a la cajera`() = runTest {
        val gerente = pedidos.actual()
        gerente.loadOrders(page = 1, search = null, status = null) // X pendiente queda en la copia
        assertEquals(listOf("X"), enLaCopia())

        val llego = CountDownLatch(1)
        val suelta = CountDownLatch(1)
        servidor = {
            llego.countDown()
            suelta.await(10, TimeUnit.SECONDS) // la respuesta tarda; mientras, otra caja cobra X
            200 to lista(cuenta("X", "COMPLETED", "PAID"))
        }
        val recarga = async { gerente.loadOrders(page = 1, search = null, status = null) }
        runCurrent()
        assertTrue("la petición de la gerente salió", llego.await(10, TimeUnit.SECONDS))

        entra() // la cajera entra con su PIN con esa petición en vuelo
        val cajera = pedidos.actual()
        suelta.countDown()
        recarga.await()

        assertEquals("a la cajera no se le pinta nada de la gerente", emptyList<String>(), cajera.orders.value.map { it.id })
        assertEquals("la copia ya no ofrece X para cobrar sin red", emptyList<String>(), enLaCopia())
        coVerify(exactly = 1) { dueno.alSaberCerradas("v1", match { "X" in it }, any(), any(), any()) }
    }

    @Test fun `tras volver la persona anterior tambien estrena - A entra B entra A`() = runTest {
        val a = pedidos.actual()
        a.loadOrders(page = 1, search = null, status = null)
        entra()
        val b = pedidos.actual()
        entra()
        val aOtraVez = pedidos.actual()

        assertNotSame(a, aOtraVez)
        assertNotSame(b, aOtraVez)
        assertEquals(emptyList<String>(), aOtraVez.orders.value.map { it.id })
    }
}
