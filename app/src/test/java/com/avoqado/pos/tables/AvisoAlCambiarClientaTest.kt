package com.avoqado.pos.tables

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.*
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import com.avoqado.pos.tables.presentation.*
import io.mockk.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

/**
 * hz:d8f737a3:D3: al cambiar la clienta de la mesa, el mesero ve qué descuento quitó el SERVIDOR (D1, hz:1b1ff063:D1). Lo que se quitó
 * lo dice la respuesta, nunca una comparación de lecturas (Codex android r1 #1 y #2); el aviso sale antes de recargar el plano (#5) y
 * sólo en la cuenta que se cambió (#3); no da un total (#4).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AvisoAlCambiarClientaTest {
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())
    private val repo = mockk<TableServiceRepository>(relaxed = true)
    private val storage = mockk<SecureStorage>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val session = TableSession()
    private val table = DiningTable("t", "1", openOrders = listOf(OpenCheckSummary("o", total = 250.0)))
    private val detalle = OrderDetail("o", total = 250.0, customerId = "ana",
        discounts = listOf(AppliedOrderDiscount(id = "od1", name = "Premio de referidos", amount = 50.0)))

    @Before fun prepare() {
        every { storage.venueId } returns "a"
        every { storage.giftCardRequestsJson } returns null
        every { repo.tables } returns MutableStateFlow(listOf(table))
        every { repo.isLoading } returns MutableStateFlow(false)
        every { repo.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { outbox.acks } returns MutableSharedFlow()
        every { outbox.pendingCount } returns MutableStateFlow(0)
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns com.avoqado.pos.core.data.sync.TrabajoSinResolver(0, 0, emptySet(), 0)
        coEvery { repo.getOrderDetail(any(), any()) } returns Result.success(detalle)
        coEvery { repo.getCustomerLoyalty(any(), any(), any()) } returns Result.failure(IllegalStateException("sin lealtad en esta prueba"))
        session.start(TableSession.Active("t", "1", null, "o", "ORD", 1, 25000, TableSession.Mode.ORDERING))
    }

    private fun TestScope.mesa(): TableOrderViewModel {
        val network = mockk<ConnectivityMonitor>(relaxed = true)
        every { network.isConnected } returns MutableStateFlow(true)
        val config = mockk<PrintConfigRepository>(relaxed = true)
        every { config.getCurrentConfig() } returns PrintConfig()
        return TableOrderViewModel(repo, session, config, mockk(relaxed = true), mockk(relaxed = true), storage, outbox,
            mockk(relaxed = true), network, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
    }

    @Test fun `el SERVIDOR quitó el premio - el mesero ve cuál y por qué, antes de recargar el plano`() = runTest {
        coEvery { repo.updateOrderDetails(any(), any(), any(), any()) } returns
            Result.success(DetallesGuardados(Aplicado.AHORA, listOf("Premio de referidos")))
        coEvery { repo.refresh(any()) } coAnswers { awaitCancellation() } // el plano no contesta: el aviso no lo espera
        val vm = mesa()
        try {
            vm.loadCheck(); advanceUntilIdle()
            vm.updateDetails(customerId = "beto"); advanceUntilIdle()
            assertEquals("Se quitó el descuento «Premio de referidos» porque era del cliente anterior.", vm.actionMessage.value)
            assertFalse(vm.actionIsError.value)
            assertNull(vm.mensajeSinRed.value)
        } finally { vm.viewModelScope.cancel() }
    }

    @Test fun `no se quitó nada - el aviso de siempre`() = runTest {
        coEvery { repo.updateOrderDetails(any(), any(), any(), any()) } returns Result.success(DetallesGuardados(Aplicado.AHORA))
        val vm = mesa()
        try {
            vm.loadCheck(); advanceUntilIdle()
            vm.updateDetails(customerId = "beto"); advanceUntilIdle()
            assertEquals("Cuenta actualizada", vm.actionMessage.value)
        } finally { vm.viewModelScope.cancel() }
    }

    @Test fun `sin red queda en la cola - aviso gris, no «Cuenta actualizada»`() = runTest {
        coEvery { repo.updateOrderDetails(any(), any(), any(), any()) } returns Result.success(DetallesGuardados(Aplicado.AL_SINCRONIZAR))
        val vm = mesa()
        try {
            vm.loadCheck(); advanceUntilIdle()
            vm.updateDetails(customerId = "beto"); advanceUntilIdle()
            assertEquals(SE_APLICARA_AL_SINCRONIZAR, vm.actionMessage.value)
            assertEquals(SE_APLICARA_AL_SINCRONIZAR, vm.mensajeSinRed.value)
        } finally { vm.viewModelScope.cancel() }
    }

    @Test fun `el mesero cambió de cuenta mientras esperaba - el aviso de la otra cuenta no sale aquí`() = runTest {
        coEvery { repo.updateOrderDetails(any(), any(), any(), any()) } coAnswers {
            session.start(TableSession.Active("t", "1", null, "o2", "ORD2", 1, 0, TableSession.Mode.ORDERING))
            Result.success(DetallesGuardados(Aplicado.AHORA, listOf("Premio de referidos")))
        }
        val vm = mesa()
        try {
            vm.loadCheck(); advanceUntilIdle()
            vm.updateDetails(customerId = "beto"); advanceUntilIdle()
            assertNotEquals("Se quitó el descuento «Premio de referidos» porque era del cliente anterior.", vm.actionMessage.value)
        } finally { vm.viewModelScope.cancel() }
    }
}
