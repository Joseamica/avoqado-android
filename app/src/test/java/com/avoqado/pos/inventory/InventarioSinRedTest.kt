package com.avoqado.pos.inventory

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoPrefs
import com.avoqado.pos.inventory.data.InventoryCountSyncCoordinator
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.inventory.data.model.StockCount
import com.avoqado.pos.inventory.data.model.StockCountItem
import com.avoqado.pos.inventory.data.model.StockCountType
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:fadcb147:D26 — visto en la D3 (2 de 2, con red): la ENCARGADA entra a un «Conteo completo», no cuenta nada, toca
 * «Cancelar» → «Descartar el conteo» y el conteo sigue «En progreso» en el SERVIDOR. Sin nada contado no hay borrador en
 * disco, la cancelación se encolaba sin revisión y la cola la soltaba sin mandarla (`noPuedeSalir`).
 *
 * Todo real salvo la red: la pantalla, el coordinador y el almacén en disco (`BorradorDeConteoPrefs` sobre unas
 * `SharedPreferences` en memoria). La red es el repositorio, que aquí es el transporte.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InventarioSinRedTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val venue = "venue-d26"
    private val conectado = MutableStateFlow(true)
    private val repository: InventoryRepository = mockk(relaxed = true)

    /** El disco del aparato: lo que `commit()` dejó escrito. */
    private val disco = mutableMapOf<String, String>()
    private val prefs: SharedPreferences = mockk {
        every { getString(any(), any()) } answers { disco[firstArg()] ?: secondArg() }
        every { all } answers { disco.toMap() }
        every { edit() } answers { editor() }
    }

    private fun editor(): SharedPreferences.Editor {
        val cambios = linkedMapOf<String, String?>()
        val e = mockk<SharedPreferences.Editor>()
        every { e.putString(any(), any()) } answers { cambios[firstArg()] = secondArg(); e }
        every { e.remove(any()) } answers { cambios[firstArg()] = null; e }
        every { e.commit() } answers {
            cambios.forEach { (k, v) -> if (v == null) disco.remove(k) else disco[k] = v }
            true
        }
        return e
    }

    private val secureStorage: SecureStorage = mockk(relaxed = true) { every { venueId } returns venue }
    private val store = BorradorDeConteoPrefs(
        mockk<Context> { every { getSharedPreferences(any(), any()) } returns prefs },
        secureStorage,
    )

    private val conteoNuevo = StockCount(
        id = "full-1",
        type = StockCountType.FULL,
        status = "IN_PROGRESS",
        itemCount = 2,
        revision = 0,
        items = listOf(
            StockCountItem(id = "a", productId = "p-a", productName = "Uno", expected = 5.0),
            StockCountItem(id = "b", productId = "p-b", productName = "Dos", expected = 3.0),
        ),
    )

    private fun TestScope.pantallaConCoordinador(): InventoryViewModel {
        val monitor = mockk<ConnectivityMonitor> {
            every { isConnected } returns conectado
            every { isServerReachable } returns MutableStateFlow(true)
        }
        every { repository.venueIdActual() } returns venue
        every { repository.venueNameActual() } returns "Sucursal"
        every { repository.stockCounts } returns MutableStateFlow(emptyList())
        every { repository.stockItems } returns MutableStateFlow(emptyList())
        every { repository.countableRawMaterials } returns MutableStateFlow(emptyList())
        every { repository.isRawMaterial(any()) } returns false
        coEvery { repository.fetchStockCounts() } returns Result.success(Unit)
        coEvery { repository.fetchStockOverview() } returns Result.success(Unit)
        coEvery { repository.fetchRawMaterials() } returns Result.success(Unit)
        coEvery { repository.createStockCount(StockCountType.FULL, any(), any()) } returns Result.success(conteoNuevo)
        coEvery { repository.cancelStockCount(any(), any(), any()) } coAnswers {
            RespuestaHttp(200, """{"success":true,"count":{"revision":${thirdArg<Int>() + 1}}}""")
        }
        val coordinator = InventoryCountSyncCoordinator(store, repository, monitor)
        coordinator.start(backgroundScope)
        runCurrent()
        val factory = mockk<RefreshGateFactory> {
            every { create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        }
        return InventoryViewModel(
            repository = repository,
            planManager = mockk<PlanManager>(relaxed = true),
            scaleSettingsRepository = mockk(relaxed = true),
            stockRefresher = mockk(relaxed = true),
            refreshGateFactory = factory,
            borradores = store,
            connectivityMonitor = monitor,
            inventoryCountSyncCoordinator = coordinator,
        )
    }

    @Test
    fun `P1 D26 descartar un conteo completo sin nada contado lo cancela en el servidor con su revision`() = runTest(scheduler) {
        val vm = pantallaConCoordinador()
        vm.startFullCount()
        runCurrent()
        assertEquals("full-1", vm.activeCount.value?.id)

        vm.pedirDescarte() // 0 contados: descarta sin preguntar, como en la D3
        runCurrent()

        coVerify(exactly = 1) { repository.cancelStockCount(venue, "full-1", 0) }
        assertTrue("la cola queda vacía porque el SERVIDOR aceptó", store.cancelacionesPendientes(venue).isEmpty())
        assertNull(vm.activeCount.value)
    }

    @Test
    fun `P1 D26 sin red el descarte queda en la cola con su revision y sale solo al volver la red`() = runTest(scheduler) {
        val vm = pantallaConCoordinador()
        vm.startFullCount()
        runCurrent()
        conectado.value = false

        vm.pedirDescarte()
        runCurrent()

        coVerify(exactly = 0) { repository.cancelStockCount(any(), any(), any()) }
        val enCola = store.cancelacionesPendientes(venue).single()
        assertEquals("full-1", enCola.countId)
        assertEquals(0, enCola.expectedRevision)
        assertNull("puede salir: no nace como conflicto", enCola.conflictoRevision)

        conectado.value = true
        runCurrent()

        coVerify(exactly = 1) { repository.cancelStockCount(venue, "full-1", 0) }
        assertTrue(store.cancelacionesPendientes(venue).isEmpty())
    }

    // hz:fadcb147:D27/D28 — el aviso gris promete «aparecerán al recuperar la conexión»: con el coordinador (el camino de
    // producción) nadie volvía a pedir las listas al volver la red; se quedaban vacías hasta salir y volver a entrar.
    @Test
    fun `P2 D27 D28 al volver la red se vuelven a pedir las listas que quedaron vacias`() = runTest(scheduler) {
        conectado.value = false
        pantallaConCoordinador()
        coVerify(exactly = 0) { repository.fetchStockCounts() }

        conectado.value = true
        runCurrent()

        coVerify(exactly = 1) { repository.fetchStockCounts() }
        coVerify(exactly = 1) { repository.fetchStockOverview() }
        coVerify(exactly = 1) { repository.fetchRawMaterials() }
    }

    // Codex r2 #2: la recarga se quedaba esperando dentro del `collect` y el segundo corte (cae y vuelve) se perdía.
    @Test
    fun `P2 D27 un segundo corte mientras la recarga espera tambien se recupera`() = runTest(scheduler) {
        conectado.value = false
        pantallaConCoordinador()
        val primera = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { repository.fetchStockCounts() } coAnswers {
            lecturas++
            if (lecturas == 1) primera.await()
            Result.success(Unit)
        }

        conectado.value = true
        runCurrent()
        conectado.value = false
        runCurrent()
        conectado.value = true
        runCurrent()

        assertEquals(2, lecturas)
        primera.complete(Unit)
    }
}
