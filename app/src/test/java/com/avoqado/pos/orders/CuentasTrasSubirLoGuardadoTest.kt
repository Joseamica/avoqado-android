package com.avoqado.pos.orders

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.presentation.OrdersViewModel
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.payment.data.PaymentSyncService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:6745134d:D2: al volver el WiFi, Cuentas leía la lista ANTES de que subiera lo vendido sin internet y no la volvía a leer: la
 * venta no salía hasta jalar la lista (medido en la CPAD: lista 09:34:28, venta arriba 09:34:30).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CuentasTrasSubirLoGuardadoTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val pagarDespues = MutableStateFlow(0)
    private val cobros = MutableStateFlow(0)
    private val mesas = MutableStateFlow(0)
    private var lecturas = 0
    private var respuesta: CompletableDeferred<Unit>? = null

    private fun armar(): OrdersViewModel {
        val repository = mockk<OrdersRepository>(relaxed = true) {
            every { orders } returns MutableStateFlow(emptyList())
            every { avisoDeLaLista } returns MutableStateFlow(null)
            every { copiaVistaA } returns MutableStateFlow(null)
            every { lecturaDelServidorEn } returns MutableStateFlow(null)
            every { listaSinRed } returns MutableStateFlow(false)
            coEvery { loadOrders(any(), any(), any(), any()) } coAnswers { lecturas++; respuesta?.await(); Result.success(Unit) }
        }
        val factory = mockk<RefreshGateFactory> {
            every { create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        }
        return OrdersViewModel(
            repository = repository,
            refreshGateFactory = factory,
            comandaDispatcher = mockk(relaxed = true),
            secureStorage = mockk(relaxed = true),
            productsRepository = mockk(relaxed = true),
            payLaterQueue = mockk<PayLaterQueue> { every { porSubir } returns pagarDespues },
            paymentSyncService = mockk<PaymentSyncService> { every { pendingCount } returns cobros },
            syncOutbox = mockk<SyncOutbox> { every { pendingCount } returns mesas },
        )
    }

    private fun TestScope.alaVista(vm: OrdersViewModel) = backgroundScope.launch(UnconfinedTestDispatcher(scheduler)) {
        vm.releerAlSubirLoGuardado()
    }

    @Test
    fun `al subir lo vendido sin red la lista se vuelve a leer, venga de donde venga`() = runTest(scheduler) {
        for (cola in listOf(pagarDespues, cobros, mesas)) {
            cola.value = 1
            lecturas = 0
            val vm = armar()
            vm.autoRefresh()
            val pantalla = alaVista(vm)
            assertEquals("guardar no relee", 1, lecturas)

            cola.value = 0

            assertEquals("subir relee aunque la lista esté recién leída", 2, lecturas)
            pantalla.cancel()
        }
    }

    @Test
    fun `si la lista se estaba leyendo cuando subio, se lee otra vez al terminar`() = runTest(scheduler) {
        pagarDespues.value = 1
        val vm = armar()
        alaVista(vm)
        respuesta = CompletableDeferred()
        vm.autoRefresh() // la de «volvió la red»: salió antes que la venta

        pagarDespues.value = 0
        assertEquals(1, lecturas)
        respuesta!!.complete(Unit)

        assertEquals(2, lecturas)
    }

    @Test
    fun `varias ventas que suben durante una lectura piden una sola mas`() = runTest(scheduler) {
        pagarDespues.value = 4
        val vm = armar()
        alaVista(vm)
        respuesta = CompletableDeferred()

        pagarDespues.value = 3
        assertEquals(1, lecturas)
        pagarDespues.value = 2
        pagarDespues.value = 1
        pagarDespues.value = 0
        respuesta!!.complete(Unit)

        assertEquals(2, lecturas)
    }

    @Test
    fun `lo que subio con Cuentas tapada se lee al volver`() = runTest(scheduler) {
        pagarDespues.value = 1
        val vm = armar()
        vm.autoRefresh()
        alaVista(vm).cancel()
        pagarDespues.value = 0
        assertEquals(1, lecturas)

        alaVista(vm)

        assertEquals(2, lecturas)
    }

    @Test
    fun `sin nada guardado no se pide nada de mas`() = runTest(scheduler) {
        val vm = armar()
        vm.autoRefresh()
        alaVista(vm)
        pagarDespues.value = 1 // vendió sin red

        assertEquals(1, lecturas)
    }
}
