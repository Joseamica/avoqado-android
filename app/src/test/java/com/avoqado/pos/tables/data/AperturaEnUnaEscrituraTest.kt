package com.avoqado.pos.tables.data

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * D16 (hz:0c7658c1:D16): abrir una mesa sin red es UNA escritura. La fila `OPEN_TABLE` y la tarjeta del plano entran en la misma
 * transacción de Room (`SyncIntentDao.insertWithNextSeqYTarjeta`), o no entra ninguna. Si la app muere a la mitad, el plano y la cola
 * siguen como antes del toque: la mesa libre y nada en la cola. Antes eran dos escrituras, y entre ellas la mesa salía libre con su
 * apertura en la cola.
 */
class AperturaEnUnaEscrituraTest {
    private val mesa = DiningTable(id = "m1", number = "1", status = "AVAILABLE")
    private val cuenta = TableSession.Active("m1", "1", null, "l1", "17-001", 1, 0, TableSession.Mode.ORDERING, isProvisional = true,
        localOrderId = "l1")

    /** Cola REAL sobre un DAO de prueba que recuerda qué escrituras hizo, como las haría SQLite: una transacción entra entera o no entra. */
    private class Disco {
        val intents = mutableListOf<String>()
        val filas = mutableMapOf<String, CachedPayloadEntity>()
        /** Simula que el proceso muere dentro de la transacción: ni la fila ni la tarjeta quedan. */
        var muereEnLaTransaccion = false
        /** Quien tiene la sesión del aparato ahora. */
        var quienEsta = "mesero-A"
        val dao = mockk<SyncIntentDao>(relaxed = true)
        val cache = mockk<CachedPayloadDao>()
        init {
            coEvery { dao.insertWithNextSeqYTarjeta(any(), any()) } answers {
                if (muereEnLaTransaccion) throw IllegalStateException("el proceso murió a media transacción")
                intents += firstArg<com.avoqado.pos.core.data.local.database.SyncIntentEntity>().type
                val t = secondArg<CachedPayloadEntity>(); filas[t.cacheKey] = t; 1L
            }
            coEvery { dao.insertWithNextSeq(any()) } answers { intents += firstArg<com.avoqado.pos.core.data.local.database.SyncIntentEntity>().type; 1L }
            coEvery { cache.get(any()) } answers { filas[firstArg()] }
            coEvery { cache.upsert(any()) } answers { val r = firstArg<CachedPayloadEntity>(); filas[r.cacheKey] = r }
        }
        fun cola(): SyncOutbox {
            val red = mockk<ConnectivityMonitor>()
            every { red.isConnected } returns MutableStateFlow(false)
            every { red.isServerReachable } returns MutableStateFlow(false)
            val prefs = mockk<SharedPreferences>(relaxed = true)
            every { prefs.getString(any(), any()) } returns "d1"
            val context = mockk<Context>(relaxed = true)
            every { context.getSharedPreferences(any(), any()) } returns prefs
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.venueId } returns "v"
            every { storage.userId } answers { quienEsta }
            return SyncOutbox(dao, mockk<ApiService>(relaxed = true), red, storage, mockk(relaxed = true), context, cache)
        }
    }

    private suspend fun plano(disco: Disco): TableServiceRepository {
        val api = mockk<ApiService>()
        coEvery { api.getTables("v") } returns TablesResponse(data = listOf(mesa))
        val repo = TableServiceRepository(api, PayloadCache(disco.cache), disco.cola(), TableSession(), mockk(relaxed = true),
            mockk(relaxed = true), coloresDeMesaEnMemoria())
        repo.refresh("v").getOrThrow() // el plano guardado, con la mesa libre
        return repo
    }

    private val payload = Json.parseToJsonElement("""{"tableId":"m1","covers":2,"localOrderId":"l1"}""") as JsonObject
    private fun tarjetaGuardada(disco: Disco) = disco.filas.getValue("tables:v").json

    @Test fun `abrir sin red guarda la fila OPEN_TABLE y la tarjeta en la misma transaccion`() = runTest {
        val disco = Disco(); val repo = plano(disco); val cola = disco.cola()
        repo.markTableOccupiedLocally("m1", 2, "v", cuenta, abiertaEnMillis = 1_795_000_000_000L) { tarjeta ->
            cola.enqueue("v", "OPEN_TABLE", payload, createdAtLocal = 1_795_000_000_000L, tarjetaDelPlano = tarjeta)
        }
        assertEquals(listOf("OPEN_TABLE"), disco.intents)
        coVerify(exactly = 1) { disco.dao.insertWithNextSeqYTarjeta(any(), match { it.cacheKey == "tables:v" }) }
        coVerify(exactly = 0) { disco.dao.insertWithNextSeq(any()) }
        assertTrue("la tarjeta guardada trae la cuenta provisional", tarjetaGuardada(disco).contains("\"l1\""))
        val m1 = repo.tables.value.single()
        assertEquals("OCCUPIED", m1.status)
        assertEquals(listOf("l1"), m1.openOrders.map { it.id })
    }

    // hz:0dc01bdd:D11
    @Test fun `sin comensales la cuenta queda sin numero - no dice 0 personas`() = runTest {
        val disco = Disco(); val repo = plano(disco)
        repo.markTableOccupiedLocally("m1", 0, "v", cuenta, abiertaEnMillis = 1_795_000_000_000L)
        assertEquals(null, repo.tables.value.single().openOrders.single().covers)
    }

    @Test fun `si muere a la mitad no queda nada - ni la fila ni la tarjeta - y la pantalla no cambia`() = runTest {
        val disco = Disco(); val repo = plano(disco); val cola = disco.cola()
        val antes = tarjetaGuardada(disco)
        disco.muereEnLaTransaccion = true
        try {
            repo.markTableOccupiedLocally("m1", 2, "v", cuenta, abiertaEnMillis = 1_795_000_000_000L) { tarjeta ->
                cola.enqueue("v", "OPEN_TABLE", payload, createdAtLocal = 1_795_000_000_000L, tarjetaDelPlano = tarjeta)
            }
            fail("la escritura falló: quien llama tiene que enterarse")
        } catch (_: IllegalStateException) { }
        assertTrue("nada en la cola", disco.intents.isEmpty())
        assertEquals("la tarjeta guardada sigue como antes del toque", antes, tarjetaGuardada(disco))
        assertEquals("la pantalla sigue con la mesa libre", listOf(mesa.status), repo.tables.value.map { it.status })
        // Al reabrir, el plano guardado y la cola dicen lo mismo: libre y sin apertura.
        val reabierto = TableServiceRepository(mockk<ApiService>().also { coEvery { it.getTables("v") } throws java.io.IOException("sin red") },
            PayloadCache(disco.cache), cola, TableSession(), mockk(relaxed = true), mockk(relaxed = true), coloresDeMesaEnMemoria())
        reabierto.hydrate("v")
        assertTrue(reabierto.tables.value.single().openOrders.isEmpty())
    }

    @Test fun `solo un OPEN_TABLE puede llevar la tarjeta del plano`() = runTest {
        val disco = Disco()
        try {
            disco.cola().enqueue("v", "ADD_ITEMS", payload, tarjetaDelPlano = CachedPayloadEntity("tables:v", "v", "{}", 0))
            fail("otro tipo con la tarjeta no se encola")
        } catch (_: IllegalArgumentException) { }
        assertTrue(disco.intents.isEmpty())
    }

    @Test fun `r5-1 ya escrito, un fallo al releer el contador no dice que no se guardo y la pantalla cambia`() = runTest {
        val disco = Disco(); val repo = plano(disco); val cola = disco.cola()
        coEvery { disco.dao.pendingCount(any()) } throws IllegalStateException("lectura fallida")
        repo.markTableOccupiedLocally("m1", 2, "v", cuenta, abiertaEnMillis = 1_795_000_000_000L) { tarjeta ->
            cola.enqueue("v", "OPEN_TABLE", payload, createdAtLocal = 1_795_000_000_000L, tarjetaDelPlano = tarjeta)
        }
        assertEquals(listOf("OPEN_TABLE"), disco.intents)
        assertEquals(listOf("l1"), repo.tables.value.single().openOrders.map { it.id })
    }

    @Test fun `r5-2 si otra persona entro con su PIN mientras esperaba el plano, la apertura no se escribe a su nombre`() = runTest {
        val disco = Disco(); val repo = plano(disco); val cola = disco.cola()
        val antes = tarjetaGuardada(disco)
        disco.quienEsta = "mesero-B"
        try {
            repo.markTableOccupiedLocally("m1", 2, "v", cuenta, abiertaEnMillis = 1_795_000_000_000L) { tarjeta ->
                cola.enqueue("v", "OPEN_TABLE", payload, createdAtLocal = 1_795_000_000_000L, expectedActorStaffId = "mesero-A",
                    tarjetaDelPlano = tarjeta)
            }
            fail("la sesión cambió: no se escribe")
        } catch (_: IllegalStateException) { }
        assertTrue(disco.intents.isEmpty())
        assertEquals(antes, tarjetaGuardada(disco))
        assertTrue(repo.tables.value.single().openOrders.isEmpty())
    }

}
