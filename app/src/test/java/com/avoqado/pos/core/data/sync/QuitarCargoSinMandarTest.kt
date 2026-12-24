package com.avoqado.pos.core.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.util.ConnectivityMonitor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:28d26371:D2: «Quitar» un cobro por servicio puesto sin internet sólo borra lo que ninguna petición ha llevado. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class QuitarCargoSinMandarTest {
    private val dao = mockk<SyncIntentDao>(relaxed = true)
    private val api = mockk<ApiService>(relaxed = true)
    private val conectado = MutableStateFlow(false)
    private val filas = mutableListOf<SyncIntentEntity>()

    private fun TestScope.cola(): SyncOutbox {
        val red = mockk<ConnectivityMonitor>()
        every { red.isConnected } returns conectado
        every { red.isServerReachable } returns MutableStateFlow(true)
        coEvery { dao.insertWithNextSeq(any()) } answers { filas += firstArg<SyncIntentEntity>(); 1L }
        coEvery { dao.pendingFifo("v1", any()) } answers { filas.toList() }
        coEvery { dao.descartar(any()) } answers { if (filas.removeAll { it.id == firstArg<String>() }) 1 else 0 }
        val cajon = mockk<CashDrawerRepository>(relaxed = true)
        coEvery { cajon.sincronizarCajonPrimero() } returns true
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns "d1"
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns "v1"
        every { storage.sucursalPorLigar() } returns false
        val guardados = mockk<CachedPayloadDao>()
        coEvery { guardados.get(any()) } returns null
        return SyncOutbox(dao, api, red, storage, cajon, context, guardados).also {
            SyncOutbox::class.java.getDeclaredField("activeVenueId").apply { isAccessible = true }.set(it, "v1")
            it.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        }
    }

    private suspend fun SyncOutbox.cargo(id: String) = enqueue("v1", SyncIntentTypes.APPLY_SERVICE_CHARGE, JsonObject(emptyMap()), id = id)

    @Test fun `sin red el cobro recien puesto se quita, una sola vez`() = runTest {
        val cola = cola()
        cola.cargo("a"); runCurrent()
        assertTrue(cola.quitarCargoSinMandar("v1", "a"))
        assertTrue(filas.isEmpty())
        assertFalse(cola.quitarCargoSinMandar("v1", "a"))
    }

    @Test fun `el que ya llevo un envio sin respuesta se queda en la cola`() = runTest {
        val cola = cola()
        coEvery { api.syncIntents("v1", any(), any()) } throws java.net.SocketTimeoutException("nadie contestó")
        cola.cargo("a")
        conectado.value = true
        cola.replayNow("v1")
        conectado.value = false
        assertFalse(cola.quitarCargoSinMandar("v1", "a"))
        assertEquals(listOf("a"), filas.map { it.id })
        cola.stop()
    }

    @Test fun `mientras un envio esta en curso no se quita nada`() = runTest {
        val cola = cola()
        val respuesta = CompletableDeferred<SyncIntentsResponse>()
        coEvery { api.syncIntents("v1", any(), any()) } coAnswers { respuesta.await() }
        cola.cargo("a")
        conectado.value = true
        val envio = async { cola.replayNow("v1") }; runCurrent()
        cola.cargo("b")
        assertFalse(cola.quitarCargoSinMandar("v1", "b"))
        assertEquals(listOf("a", "b"), filas.map { it.id })
        respuesta.completeExceptionally(java.io.IOException("se cortó")); envio.await()
        cola.stop()
    }

    @Test fun `uno de antes de reiniciar la app se queda`() = runTest {
        val cola = cola()
        filas += SyncIntentEntity("viejo", "v1", "staff", 1, SyncIntentTypes.APPLY_SERVICE_CHARGE, "{}", createdAt = 1)
        assertFalse(cola.quitarCargoSinMandar("v1", "viejo"))
        assertEquals(listOf("viejo"), filas.map { it.id })
    }
}
