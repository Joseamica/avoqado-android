package com.avoqado.pos.kds.data

import android.content.Context
import android.content.SharedPreferences
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncIntentsResponse
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.vincularCallFixtureQ16
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:fb02e3e1:D8 (SAMSUNG, 23-dic): con internet bien, COCINERO tocaba «Preparar» y la marca se quedaba en «Pendiente de sincronizar» hasta
 * la siguiente marca o el reloj de 5 min. La cola se disparaba DENTRO de la transacción que guarda la marca: si leía antes de que cerrara,
 * no la veía, terminaba callada y nadie la volvía a disparar. Aquí la cola siempre lee antes del cierre, como en la tablet.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MarcaDeCocinaSaleAlMomentoTest {
    private val confirmadas = mutableListOf<SyncIntentEntity>()
    private val sinConfirmar = mutableListOf<SyncIntentEntity>()
    private val api = mockk<ApiService>(relaxed = true).also { vincularCallFixtureQ16(it) }
    private val linea = PreparationLine(id = "line", orderId = "order", productName = "Café", quantity = 1,
        preparation = PreparationCounts(PENDING = 1))

    @After fun limpiar() = unmockkStatic(ROOM)

    private suspend fun TestScope.cocina(antesDeCerrar: () -> Unit = {}): Pair<KitchenPreparationRepository, SyncOutbox> {
        mockkStatic(ROOM)
        coEvery { any<RoomDatabase>().withTransaction(any<suspend () -> Any?>()) } coAnswers {
            val resultado = secondArg<suspend () -> Any?>().invoke()
            runCurrent() // la cola disparada adentro alcanza a leer: la marca todavía no se ve
            fun cerrar() { confirmadas += sinConfirmar; sinConfirmar.clear() }
            antesDeCerrar()
            // Room no hace esperar el cierre a quien se cancela: le contesta en ese instante y la base cierra después.
            if (!currentCoroutineContext().isActive) {
                backgroundScope.launch { delay(50); cerrar() }
                throw CancellationException("pantalla cerrada")
            }
            cerrar()
            resultado
        }
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns "v1"
        every { storage.userId } returns "staff-a"
        every { storage.isLoggedIn } returns true
        every { storage.sucursalPorLigar() } returns false
        val cache = mockk<CachedPayloadDao>(relaxed = true)
        coEvery { cache.get(any()) } returns null
        coEvery { cache.get("preparation_capabilities:v1") } returns CachedPayloadEntity("preparation_capabilities:v1", "v1",
            """{"version":1,"enabled":true,"replayLaneVersion":1}""", 100)
        val dao = mockk<SyncIntentDao>(relaxed = true)
        coEvery { dao.insertPreparationWithNextSeq(any(), any()) } answers { sinConfirmar += firstArg<SyncIntentEntity>().copy(seq = 1); 1L }
        coEvery { dao.pendingFifoLane("v1", false, any(), any()) } returns emptyList()
        coEvery { dao.pendingFifoLane("v1", true, any(), any()) } answers { confirmadas.filter { it.status == "PENDING" } }
        coEvery { dao.resolve(any(), any(), any(), any(), any()) } answers {
            confirmadas.replaceAll { if (it.id == firstArg<String>()) it.copy(status = arg(1)) else it }
        }
        coEvery { api.syncIntents("v1", any(), any()) } answers { SyncIntentsResponse(data = confirmadas.map { SyncAck(it.id, "ACKED") }) }
        val red = mockk<ConnectivityMonitor>()
        every { red.isConnected } returns MutableStateFlow(true)
        every { red.isServerReachable } returns MutableStateFlow(true)
        val cajon = mockk<CashDrawerRepository>()
        coEvery { cajon.sincronizarCajonPrimero() } returns true
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns "d1"
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        val cola = SyncOutbox(dao, api, red, storage, cajon, context, cache)
        cola.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        SyncOutbox::class.java.getDeclaredField("activeVenueId").apply { isAccessible = true }.set(cola, "v1")
        val roles = mockk<RoleManager>(relaxed = true)
        every { roles.hasVenuePermission(any()) } returns true
        val repo = KitchenPreparationRepository(storage, mockk(relaxed = true), cache, dao, cola, roles, database = mockk<AvoqadoDatabase>())
        repo.refreshCapabilities("v1")
        return repo to cola
    }

    @Test fun `la marca sale en cuanto queda guardada, una sola vez y sin esperar a la siguiente`() = runTest {
        val (repo, cola) = cocina()
        try {
            repo.act("v1", listOf(linea), PreparationAction.START, 1)
            runCurrent()
            coVerify(exactly = 1) { api.syncIntents("v1", any(), any()) }
            assertEquals("ACKED", confirmadas.single().status)
        } finally { cola.stop() }
    }

    /** COCINERO toca y sale de la pantalla mientras la base cierra: la marca queda guardada y también sale. */
    @Test fun `si la pantalla se cierra justo al guardar, la marca sale igual`() = runTest {
        val pantalla = Job()
        val (repo, cola) = cocina(antesDeCerrar = { pantalla.cancel() })
        try {
            CoroutineScope(coroutineContext + pantalla).launch { repo.act("v1", listOf(linea), PreparationAction.START, 1) }
            advanceTimeBy(1_000)
            coVerify(exactly = 1) { api.syncIntents("v1", any(), any()) }
            assertEquals("ACKED", confirmadas.single().status)
        } finally { cola.stop() }
    }

    private companion object { const val ROOM = "androidx.room.RoomDatabaseKt" }
}
