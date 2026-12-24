package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.tables.data.*
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files

/**
 * D62 (Codex r2 #1): «Unir mesas» del plano también fusiona cuentas (`bulkUnir` → `mergeOrders`). Una cuenta con efectivo en la cola de
 * COBROS de este aparato no se une: su fila se queda con la llave de esa cuenta y la mesa destino ofrecería su total. Todas o ninguna.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnirMesasConAbonoEnColaTest {
    @get:Rule val main = MainDispatcherRule()
    private val venue = "v-unir"
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val session = TableSession()
    private val drafts = TableRoundDraftStore(Files.createTempDirectory("unir-mesas").toFile())
    private val cola = mockk<CashPaymentRepository>()
    private val colaDeMesas = mockk<SyncOutbox>(relaxed = true)
    private val efectivo = mutableMapOf<String, EfectivoDelPedido?>()
    private val destino = DiningTable("t-b", "2", openOrders = listOf(OpenCheckSummary("order-B", "B-1", total = 100.0)))
    private val origen = DiningTable("t-a", "1", openOrders = listOf(OpenCheckSummary("order-A", "A-1", total = 100.0),
        OpenCheckSummary("order-C", "C-1", total = 30.0)))

    private fun vm(): TablesViewModel {
        every { repository.tables } returns MutableStateFlow(listOf(destino, origen))
        every { repository.isLoading } returns MutableStateFlow(false)
        coEvery { repository.mergeOrders(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { cola.efectivoDelPedido(any()) } answers {
            val id = firstArg<String>()
            if (id in efectivo) efectivo[id] ?: throw IllegalStateException("disco") else EfectivoDelPedido.NINGUNO
        }
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns venue
        return TablesViewModel(repository, mockk(relaxed = true), session, mockk(relaxed = true), storage, colaDeMesas,
            mockk(relaxed = true), FloorPlanRepository(mockk(relaxed = true), mockk(relaxed = true)), mockk(relaxed = true),
            mockk<ApiFuenteDeVersiones>(relaxed = true), mockk(relaxed = true), efectivoEnColaDeCobros = cola, draftStore = drafts)
            .also { it.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext }
    }

    private fun TestScope.unir(subject: TablesViewModel): Triple<Int, Int, String?>? {
        var resultado: Triple<Int, Int, String?>? = null
        subject.bulkUnir(destino, listOf(origen)) { ok, fail, err -> resultado = Triple(ok, fail, err) }
        advanceUntilIdle()
        return resultado
    }

    @Test fun `P2 D62 unir mesas no junta ninguna cuenta si una tiene un abono en la cola de cobros`() = runTest {
        val subject = vm()
        try {
            efectivo["order-C"] = EfectivoDelPedido.EN_COLA // la SEGUNDA cuenta de la mesa: tampoco se une la primera
            assertEquals(Triple(0, 2, FUSIONAR_COBRO_SIN_SINCRONIZAR), unir(subject))
            coVerify(exactly = 0) { repository.mergeOrders(any(), any(), any(), any()) }

            efectivo["order-C"] = EfectivoDelPedido.NINGUNO // ya subió: se unen las dos
            assertEquals(Triple(2, 0, null), unir(subject))
            coVerify(exactly = 1) { repository.mergeOrders(venue, "order-B", "order-A", any()) }
            coVerify(exactly = 1) { repository.mergeOrders(venue, "order-B", "order-C", any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    /** Codex r3 #1: mientras se fusiona A (una petición lenta), la cajera abre C y le abona: C ya no se fusiona y se dice cuántas entraron. */
    @Test fun `P2 D62 un abono que nace a media union frena la cuenta que falta`() = runTest {
        val subject = vm()
        try {
            coEvery { repository.mergeOrders(any(), any(), "order-A", any()) } answers {
                efectivo["order-C"] = EfectivoDelPedido.EN_COLA
                Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            }
            assertEquals(Triple(1, 1, FUSIONAR_COBRO_SIN_SINCRONIZAR), unir(subject))
            coVerify(exactly = 1) { repository.mergeOrders(venue, "order-B", "order-A", any()) }
            coVerify(exactly = 0) { repository.mergeOrders(any(), any(), "order-C", any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `D62 unir mesas se frena con un cobro por revisar, la cola sin leer o el id local del borrador`() = runTest {
        val subject = vm()
        try {
            efectivo["order-A"] = EfectivoDelPedido.POR_REVISAR
            assertEquals(FUSIONAR_COBRO_POR_REVISAR, unir(subject)?.third)
            efectivo["order-A"] = null
            assertEquals(FUSIONAR_COBROS_SIN_LEER, unir(subject)?.third)
            efectivo.remove("order-A")
            drafts.promote(venue, "local-A", "order-A") // A nació sin red; tras reiniciar sólo el disco sabe que fue «local-A»
            efectivo["local-A"] = EfectivoDelPedido.EN_COLA
            assertEquals(FUSIONAR_COBRO_SIN_SINCRONIZAR, unir(subject)?.third)
            coVerify(exactly = 0) { repository.mergeOrders(any(), any(), any(), any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    /** H73: la cuenta que RECIBE tiene efectivo por subir, en cualquiera de las dos colas: no se le junta ninguna y se dice por qué. */
    @Test fun `H73 unir mesas no junta nada en una cuenta con efectivo por subir`() = runTest {
        val subject = vm()
        coEvery { repository.llavesEnLaCola(venue, any()) } answers { setOf(secondArg()) }
        var filas = emptyList<FilaDeLaOrden>()
        coEvery { colaDeMesas.filasSinResolverDeLaOrden(venue, setOf("order-B")) } answers { filas }
        try {
            efectivo["order-B"] = EfectivoDelPedido.EN_COLA
            assertEquals(Triple(0, 2, "Esperando que suba el pago anterior"), unir(subject))
            efectivo.remove("order-B")
            filas = listOf(FilaDeLaOrden("f", "PAY_CASH", "PENDING", 10_000))
            assertEquals(Triple(0, 2, "Esperando que suba el pago anterior"), unir(subject))
            coVerify(exactly = 0) { repository.mergeOrders(any(), any(), any(), any()) }

            filas = emptyList() // ya subió: se unen las dos
            assertEquals(Triple(2, 0, null), unir(subject))
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `H73 si la que recibe se cobra a media union, la que falta no entra`() = runTest {
        val subject = vm()
        try {
            coEvery { repository.mergeOrders(any(), any(), "order-A", any()) } answers {
                efectivo["order-B"] = EfectivoDelPedido.EN_COLA
                Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
            }
            assertEquals(Triple(1, 1, "Esperando que suba el pago anterior"), unir(subject))
            coVerify(exactly = 0) { repository.mergeOrders(any(), any(), "order-C", any()) }
        } finally { subject.viewModelScope.cancel() }
    }

    /** Codex r8 #2: una ficha que ya cambió de lugar se excluye ANTES de revisar su efectivo: no frena a las demás. */
    @Test fun `r8-2 una ficha movida con efectivo en la cola se excluye y las demas se unen`() = runTest {
        val juan = OpenCheckSummary("order-J", "J-1", name = "Juan")
        val tarjeta = DiningTable("f1", "Barra 1", isTabSlot = true, openOrders = listOf(juan)) // la foto del diálogo
        val subject = vm()
        every { repository.tables } returns MutableStateFlow(listOf(destino, origen, DiningTable("f1", "Barra 1", isTabSlot = true),
            DiningTable("t-3", "3", openOrders = listOf(juan)))) // otra caja movió a Juan a la mesa 3
        try {
            efectivo["order-J"] = EfectivoDelPedido.EN_COLA
            var resultado: Triple<Int, Int, String?>? = null
            subject.bulkUnir(destino, listOf(origen, tarjeta)) { ok, fail, err -> resultado = Triple(ok, fail, err) }
            advanceUntilIdle()
            assertEquals(Triple(2, 1, com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR), resultado)
            coVerify(exactly = 1) { repository.mergeOrders(venue, "order-B", "order-A", any()) }
            coVerify(exactly = 1) { repository.mergeOrders(venue, "order-B", "order-C", any()) }
            coVerify(exactly = 0) { repository.mergeOrders(any(), any(), "order-J", any()) }
        } finally { subject.viewModelScope.cancel() }
    }
}
