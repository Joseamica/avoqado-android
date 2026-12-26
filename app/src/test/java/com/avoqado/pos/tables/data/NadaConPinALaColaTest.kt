package com.avoqado.pos.tables.data

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.EnviadoConAutorizacion
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.io.IOException

/**
 * hz:a3cf9914:D28: lo que el `ForbiddenInterceptor` reenvió con el PIN del gerente y perdió la respuesta NUNCA va a la cola de Mesas: la
 * cola lo subiría sin el PIN (o el SERVIDOR ya lo hizo). El mismo corte SIN el PIN se encola como siempre. Liberar la mesa
 * (`CLEAR_TABLE`) no cambia (Dudas #12).
 */
class NadaConPinALaColaTest {

    /** Cola REAL sobre un DAO de prueba que anota cada intent que entra. */
    private class Disco {
        val intents = mutableListOf<String>()
        val filas = mutableMapOf<String, CachedPayloadEntity>()
        val dao = mockk<SyncIntentDao>(relaxed = true)
        val cache = mockk<CachedPayloadDao>()
        init {
            coEvery { dao.insertWithNextSeq(any()) } answers { intents += firstArg<SyncIntentEntity>().type; 1L }
            coEvery { dao.insertWithNextSeqYTarjeta(any(), any()) } answers { intents += firstArg<SyncIntentEntity>().type; 1L }
            coEvery { dao.descartar(any()) } answers { if (intents.isEmpty()) 0 else { intents.removeAt(intents.lastIndex); 1 } }
            coEvery { cache.get(any()) } answers { filas[firstArg()] }
            coEvery { cache.upsert(any()) } answers { val r = firstArg<CachedPayloadEntity>(); filas[r.cacheKey] = r }
        }
        fun cola(): SyncOutbox {
            val red = mockk<ConnectivityMonitor>()
            every { red.isConnected } returns MutableStateFlow(true)
            every { red.isServerReachable } returns MutableStateFlow(true)
            val prefs = mockk<SharedPreferences>(relaxed = true)
            every { prefs.getString(any(), any()) } returns "d1"
            val context = mockk<Context>(relaxed = true)
            every { context.getSharedPreferences(any(), any()) } returns prefs
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.venueId } returns "v"
            every { storage.userId } returns "mesero-A"
            return SyncOutbox(dao, mockk<ApiService>(relaxed = true), red, storage, mockk(relaxed = true), context, cache)
        }
    }

    private class Gerente(private val token: String?) : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? = token
    }

    private val prohibido = """{"error":"Forbidden","message":"Permission 'discounts:apply' required","required":"discounts:apply","userRole":"WAITER","overridable":true}"""

    private fun repo(disco: Disco, api: ApiService): TableServiceRepository =
        TableServiceRepository(api, PayloadCache(disco.cache), disco.cola(), TableSession(),
            mockk(relaxed = true) { every { canUpdateTables } returns true },
            TableRoundDraftStore(File(System.getProperty("java.io.tmpdir"), "nada-con-pin-${System.nanoTime()}")),
            coloresDeMesaEnMemoria().also { every { it.userId } returns "mesero-A" }) // la misma persona que en la cola

    /** El ApiService de verdad (Retrofit + OkHttp) contra un servidor en 127.0.0.1, con el teclado del PIN en el camino. */
    private fun <T> conServidor(block: (MockWebServer, ApiService) -> T): T {
        val server = MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        try {
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.selloYAccess() } returns (1L to "access")
            val cliente = OkHttpClient.Builder()
                .addInterceptor(AuthInterceptor(storage))
                .addInterceptor(ForbiddenInterceptor(ErrorNotifier(), Gerente("tok")))
                .build()
            val api = Retrofit.Builder()
                .baseUrl(server.url("/api/v1/").newBuilder().host("127.0.0.1").build())
                .client(cliente)
                .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
                .build()
                .create(ApiService::class.java)
            return block(server, api)
        } finally {
            server.shutdown()
        }
    }

    private fun prohibidoConPin() = MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody(prohibido)
    private fun corte() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    private fun cuerpoCortado() = MockResponse().setBody("""{"success":true,"relleno":"${"x".repeat(2000)}"}""")
        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
    private fun puerta504() = MockResponse().setResponseCode(504).setBody("""{"error":"Gateway Timeout"}""")

    /** Las tres maneras de perder la respuesta. El corte antes de los encabezados va dos veces: OkHttp lo repite una vez (Dudas #14). */
    private val perdidas: List<Pair<String, List<MockResponse>>>
        get() = listOf(
            "corte antes de los encabezados" to listOf(corte(), corte()),
            "cuerpo cortado" to listOf(cuerpoCortado()),
            "504" to listOf(puerta504()),
        )

    @Test
    fun `descuento con PIN que pierde la respuesta - falla y no entra nada a la cola`() = runBlocking {
        for ((nombre, respuestas) in perdidas) {
            conServidor { server, api ->
                val disco = Disco()
                server.enqueue(prohibidoConPin())
                respuestas.forEach(server::enqueue)
                val r = runBlocking { repo(disco, api).applyOrderDiscount("v", "o1", "d1") }
                assertTrue("$nombre: falla (fue $r)", r.isFailure)
                assertEquals("$nombre: nada a la cola", emptyList<String>(), disco.intents)
            }
        }
    }

    @Test
    fun `descuento sin PIN que pierde la respuesta - se encola como siempre`() = runBlocking {
        for ((nombre, respuestas) in perdidas) {
            conServidor { server, api ->
                val disco = Disco()
                // Sin 403: la primera petición ya pierde la respuesta (si OkHttp repitiera el corte, el segundo también se corta).
                respuestas.forEach(server::enqueue)
                val r = runBlocking { repo(disco, api).applyOrderDiscount("v", "o1", "d1") }
                assertTrue("$nombre: se da por bueno (fue $r)", r.isSuccess)
                assertEquals("$nombre: a la cola", listOf("APPLY_DISCOUNT"), disco.intents)
            }
        }
    }

    @Test
    fun `liberar la mesa con PIN y corte - CLEAR_TABLE se encola como hoy`() = runBlocking {
        conServidor { server, api ->
            val disco = Disco()
            server.enqueue(prohibidoConPin())
            server.enqueue(corte())
            server.enqueue(corte())
            val r = runBlocking { repo(disco, api).clearTable("v", "t1", "o1") }
            assertTrue("$r", r.isSuccess)
            assertEquals(listOf("CLEAR_TABLE"), disco.intents)
        }
    }

    private fun marcada(): IOException = IOException("unexpected end of stream").apply { addSuppressed(EnviadoConAutorizacion) }

    @Test
    fun `cada accion que se encola sin red - con la marca no encola nada y sigue siendo fallo de red`() = runBlocking {
        val api = mockk<ApiService>()
        coEvery { api.moveOrder(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.assignOrder(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.applyServiceCharge(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.mergeOrders(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.splitOrderBySeat(any(), any()) } answers { throw marcada() }
        coEvery { api.splitOrder(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.applyOrderDiscount(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.applyManualOrderDiscount(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.compWholeOrder(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.updateOrderDetails(any(), any(), any()) } answers { throw marcada() }
        coEvery { api.cancelOrder(any(), any(), any()) } answers { throw marcada() }
        val manual = DescuentoManualDeMesa("PERCENTAGE", 10.0, "", "llave-1")
        val acciones: List<Pair<String, suspend (TableServiceRepository) -> Result<*>>> = listOf(
            "MOVE_ORDER" to { r -> r.moveOrder("v", "o1", "t2") },
            "ASSIGN_ORDER" to { r -> r.assignOrder("v", "o1", "s1") },
            "APPLY_SERVICE_CHARGE" to { r -> r.applyServiceCharge("v", "o1", "sc1") },
            "MERGE_ORDERS" to { r -> r.mergeOrders("v", "o1", "o2") },
            "SPLIT_BY_SEAT" to { r -> r.splitOrderBySeat("v", "o1", listOf(1, 2)) },
            "SPLIT_ORDER" to { r -> r.splitOrder("v", "o1", listOf(OrderDetailItem("i1")), "k1") },
            "APPLY_DISCOUNT" to { r -> r.applyOrderDiscount("v", "o1", "d1") },
            "APPLY_DISCOUNT manual" to { r -> r.applyManualOrderDiscount("v", "o1", manual, null, encolarSinRed = true, provisional = false) },
            "COMP_ORDER" to { r -> r.compWholeOrder("v", "o1", "cortesía") },
            "UPDATE_DETAILS" to { r -> r.updateOrderDetails("v", "o1", OrderDetailsRequest(name = "x")) },
            "UPDATE_DETAILS del tipo de pedido" to { r -> r.updateOrderDetails("v", "o1", OrderDetailsRequest(orderType = "PICKUP")) },
            "CANCEL_ORDER" to { r -> r.cancelOrder("v", "o1", "error") },
        )
        for ((nombre, accion) in acciones) {
            val disco = Disco()
            val repositorio = repo(disco, api)
            val r = accion(repositorio)
            assertTrue("$nombre: falla (fue $r)", r.isFailure)
            assertEquals("$nombre: nada a la cola", emptyList<String>(), disco.intents)
            assertTrue("$nombre: sigue siendo fallo de red para los demás", repositorio.esFalloDeRed(r.exceptionOrNull()!!))
        }
    }
}
