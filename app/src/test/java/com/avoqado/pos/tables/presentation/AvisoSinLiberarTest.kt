package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationPage
import com.avoqado.pos.payment.presentation.PaymentCompletion
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** hz:fa553db3:D1: «Pagar» en una mesa con un tiempo «En espera de liberar» avisa antes de cobrar, sin frenar y sin liberar solo. */
@OptIn(ExperimentalCoroutinesApi::class)
class AvisoSinLiberarTest {
    @get:Rule val main = MainDispatcherRule()

    private val postres = ServiceCourseSnapshot("desserts", "Postres", "STANDARD", preparationVersion = 1)
    private val flan = PreparationLine(id = "k1", orderId = "cuenta", orderItemId = "r1", productName = "Flan", quantity = 2,
        serviceCourse = postres, preparation = PreparationCounts(HELD = 2))
    private val conectada = MutableStateFlow(true)
    private val session = TableSession()
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private var guardado = listOf(flan)
    private val cocina = mockk<KitchenPreparationRepository>(relaxed = true).also { c ->
        every { c.negotiated("sucursal") } returns true
        every { c.can(PreparationAction.RELEASE) } returns true
        coEvery { c.savedPage("sucursal", "cuenta", any(), any()) } answers { pagina(guardado) }
        coEvery { c.localPage(any(), any(), any(), any(), any()) } returns null
        // Como la de verdad: lo liberado aquí deja de estar retenido en el aparato en ese momento.
        coEvery { c.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val ids = secondArg<List<PreparationLine>>().map { it.id }
            guardado = guardado.map { if (it.id in ids) it.copy(preparation = PreparationCounts(PENDING = it.quantity)) else it }
            guardado.filter { it.id in ids }
        }
    }

    private fun pagina(filas: List<PreparationLine>) = PreparationPage(1, filas, filas.size, false)

    private fun TestScope.mesa(tiempo: ServiceCourseSnapshot = postres, ajena: Boolean = false): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(mockk<TableServiceRepository.TableOwnership>(relaxed = true).also {
            every { it.isLockedForMe(any()) } returns ajena
        })
        coEvery { repository.getOrderDetail("sucursal", "cuenta") } returns Result.success(OrderDetail(
            id = "cuenta", total = 1000.0, preBillBalance = PreBillBalance(100_000, 0, 100_000),
            items = listOf(OrderDetailItem(id = "r1", productName = "Flan", quantity = 2, course = "Postres", serviceCourse = tiempo))))
        every { outbox.acks } returns MutableSharedFlow()
        every { outbox.pendingCount } returns MutableStateFlow(0)
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        session.start(TableSession.Active(tableId = "mesa", tableNumber = "5", areaName = null, orderId = "cuenta", orderNumber = "1",
            version = 1, totalCents = 100_000, mode = TableSession.Mode.ORDERING), "sucursal")
        val vm = TableOrderViewModel(
            repository = repository, tableSession = session,
            printConfigRepository = mockk<PrintConfigRepository>(relaxed = true).also { every { it.getCurrentConfig() } returns PrintConfig() },
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true),
            secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "sucursal" },
            syncOutbox = outbox, productsRepository = mockk(relaxed = true),
            connectivityMonitor = mockk<ConnectivityMonitor>(relaxed = true).also {
                every { it.isConnected } returns conectada
                every { it.sinRespuesta } returns MutableStateFlow(false)
            },
            timeEntryRepository = mockk(relaxed = true), comandaDispatcher = mockk(relaxed = true),
            comandasPendientesStore = mockk(relaxed = true), preparacion = cocina,
        )
        vm.loadCheck()
        advanceUntilIdle()
        return vm
    }

    private fun conMesa(tiempo: ServiceCourseSnapshot = postres, ajena: Boolean = false, prueba: suspend TestScope.(TableOrderViewModel) -> Unit) =
        runTest { val vm = mesa(tiempo, ajena); try { prueba(vm) } finally { vm.viewModelScope.cancel() } }

    private val TableOrderViewModel.aviso get() = cobroDeLaMesa.avisoSinLiberar
    private val nadaBajado: () -> Unit = { coVerify(exactly = 0) { cocina.guardarParaSinRed(any(), any()) } }
    private val nadaLiberado: () -> Unit = {
        coVerify(exactly = 0) { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `Pagar con un postre retenido avisa, nombra el producto y no libera ni cobra`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        assertEquals(listOf("2× Flan · Postres"), vm.aviso?.productos)
        assertEquals(true, vm.aviso?.puedeLiberar)
        assertEquals(TableSession.Mode.ORDERING, session.current()?.mode)
        nadaLiberado()
    }

    @Test fun `sin nada retenido no avisa`() = conMesa { vm ->
        guardado = listOf(flan.copy(preparation = PreparationCounts(PENDING = 2)))
        assertFalse(vm.avisarSinLiberar())
        assertNull(vm.aviso)
    }

    @Test fun `un negocio sin preparacion por producto ni consulta ni espera`() = conMesa(postres.copy(preparationVersion = null)) { vm ->
        assertFalse(vm.avisarSinLiberar())
        coVerify(exactly = 0) { cocina.savedPage(any(), any(), any(), any()) }
        vm.releerLoRetenido()
        runCurrent()
        nadaBajado()
    }

    @Test fun `sin internet avisa con lo guardado y no pide nada a la red`() = conMesa { vm ->
        conectada.value = false
        runCurrent()
        vm.releerLoRetenido()
        runCurrent()
        assertTrue(vm.avisarSinLiberar())
        nadaBajado()
    }

    @Test fun `con el SERVIDOR colgado Pagar no espera su respuesta, y la relectura no se encima`() = conMesa { vm ->
        coEvery { cocina.guardarParaSinRed("sucursal", "cuenta") } coAnswers { awaitCancellation() }
        repeat(2) { vm.releerLoRetenido(); runCurrent() }
        coVerify(exactly = 1) { cocina.guardarParaSinRed("sucursal", "cuenta") }
        val antes = testScheduler.currentTime
        assertTrue(vm.avisarSinLiberar())
        assertEquals(antes, testScheduler.currentTime)
    }

    @Test fun `si el aparato no contesta o no puede leer, se cobra como hoy`() = conMesa { vm ->
        coEvery { cocina.savedPage(any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        assertFalse(vm.avisarSinLiberar())
        assertTrue("espera ${testScheduler.currentTime} ms", testScheduler.currentTime <= 1_000)
        coEvery { cocina.savedPage(any(), any(), any(), any()) } throws IllegalStateException("disco")
        assertFalse(vm.avisarSinLiberar())
        assertNull(vm.aviso)
    }

    @Test fun `si otra caja ya lo libero, la relectura lo trae y Pagar no avisa, sin seguir preguntando`() = conMesa { vm ->
        coEvery { cocina.guardarParaSinRed("sucursal", "cuenta") } coAnswers {
            guardado = listOf(flan.copy(preparation = PreparationCounts(PENDING = 2))); true
        }
        repeat(3) { vm.releerLoRetenido(); advanceUntilIdle() }
        coVerify(exactly = 1) { cocina.guardarParaSinRed("sucursal", "cuenta") }
        assertFalse(vm.avisarSinLiberar())
    }

    @Test fun `Liberar y cobrar guarda todo lo retenido y luego sigue el cobro`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar(paraDividir = true))
        assertEquals(true, vm.liberarYCobrar()?.paraDividir)
        coVerify(exactly = 1) { cocina.act("sucursal", listOf(flan), PreparationAction.RELEASE, 2, any(), any(), any(), any(), "Mesa 5") }
        assertNull(vm.aviso)
        assertFalse(vm.avisarSinLiberar())
        assertTrue(vm.preparePagar())
    }

    @Test fun `doble toque en Liberar y cobrar libera y sigue una sola vez`() = conMesa { vm ->
        val disco = CompletableDeferred<Unit>()
        coEvery { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { disco.await(); emptyList() }
        assertTrue(vm.avisarSinLiberar())
        val seguidos = mutableListOf<AvisoSinLiberar?>()
        repeat(2) { launch { seguidos += vm.liberarYCobrar() } }
        runCurrent()
        assertEquals("los botones esperan", true, vm.aviso?.liberando)
        assertNull("ni el otro botón", vm.cobrarSinLiberar())
        disco.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, seguidos.count { it != null })
        coVerify(exactly = 1) { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `el cobro no abre antes de que la liberacion quede guardada, y girar el aparato no la pierde`() = conMesa { vm ->
        val disco = CompletableDeferred<Unit>()
        var guardada = false
        coEvery { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { disco.await(); guardada = true; emptyList() }
        assertTrue(vm.avisarSinLiberar())
        var siguio = false
        val pantalla = launch { siguio = vm.liberarYCobrar() != null }
        runCurrent()
        assertFalse(siguio)
        pantalla.cancelAndJoin()
        assertNull("el aviso no se queda trabado", vm.aviso)
        disco.complete(Unit)
        advanceUntilIdle()
        assertTrue(guardada)
    }

    @Test fun `un disco colgado al liberar no detiene el cobro`() = conMesa { vm ->
        coEvery { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        assertTrue(vm.avisarSinLiberar())
        assertNotNull(vm.liberarYCobrar())
        assertTrue(testScheduler.currentTime <= 2_000)
    }

    @Test fun `si el aparato no pudo guardar la liberacion lo dice y deja cobrar`() = conMesa { vm ->
        coEvery { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws IllegalStateException("Este producto cambió. Actualiza su estado.")
        assertTrue(vm.avisarSinLiberar())
        assertNull(vm.liberarYCobrar())
        assertEquals("Este producto cambió. Actualiza su estado.", vm.aviso?.error)
        assertEquals(false, vm.aviso?.puedeLiberar)
        assertNotNull(vm.cobrarSinLiberar())
        assertFalse(vm.avisarSinLiberar())
        assertTrue(vm.preparePagar())
    }

    @Test fun `una liberacion que el SERVIDOR rechaza despues no repite el aviso ni frena el cobro en curso`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        assertNotNull(vm.liberarYCobrar())
        guardado = listOf(flan) // el rechazo la regresa a «En espera de liberar»
        assertFalse(vm.avisarSinLiberar())
        assertTrue(vm.preparePagar())
    }

    @Test fun `Cobrar sin liberar cobra, no libera y no repite el aviso en las partes que faltan`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        assertNotNull(vm.cobrarSinLiberar())
        assertNull("doble toque", vm.cobrarSinLiberar())
        assertFalse(vm.avisarSinLiberar())
        vm.cobroDeLaMesa.anotarPago(PaymentCompletion("EQUALPARTS", 50_000, orderId = "cuenta", saldoConfirmado = true))
        vm.cerrarCobroDeMesa()
        advanceUntilIdle()
        assertFalse("otra parte del mismo cobro", vm.avisarSinLiberar())
        // Otro producto retenido sí se avisa.
        guardado = guardado + flan.copy(id = "k2", orderItemId = null, productName = "Pay")
        assertTrue(vm.avisarSinLiberar())
        nadaLiberado()
    }

    @Test fun `salir del cobro sin cobrar vuelve a avisar en el siguiente intento`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        vm.cobrarSinLiberar()
        vm.cerrarCobroDeMesa()
        advanceUntilIdle()
        assertTrue(vm.avisarSinLiberar())
    }

    @Test fun `cerrar la ventana no cobra ni libera`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        vm.cobroDeLaMesa.avisoSinLiberar = null
        assertNull(vm.cobrarSinLiberar())
        assertNull(vm.liberarYCobrar())
        nadaLiberado()
        assertTrue("el siguiente toque vuelve a avisar", vm.avisarSinLiberar())
    }

    @Test fun `sin permiso de liberar solo avisa y deja cobrar`() = conMesa { vm ->
        every { cocina.can(PreparationAction.RELEASE) } returns false
        assertTrue(vm.avisarSinLiberar())
        assertEquals(false, vm.aviso?.puedeLiberar)
        assertNull(vm.liberarYCobrar())
        nadaLiberado()
        assertNotNull(vm.cobrarSinLiberar())
    }

    @Test fun `en la mesa de otro mesero solo avisa, porque el SERVIDOR rechazaria la liberacion`() = conMesa(ajena = true) { vm ->
        assertTrue(vm.avisarSinLiberar())
        assertEquals(false, vm.aviso?.puedeLiberar)
    }

    @Test fun `lo que ya no esta en la cuenta no se avisa`() = conMesa { vm ->
        guardado = listOf(flan.copy(orderItemId = "anulado"), flan.copy(id = "k3", removedAt = "2026-12-22T00:00:00Z"))
        assertFalse(vm.avisarSinLiberar())
    }

    @Test fun `se libera por ronda y por tiempo, con todas las estaciones, y lo incompleto se queda`() {
        val barra = flan.copy(id = "a1", orderItemId = "a", stationCount = 2, stationId = "s1")
        val cocinaDos = barra.copy(id = "a2", stationId = "s2")
        val fuerte = flan.copy(id = "b", orderItemId = "b", serviceCourse = postres.copy(id = "mains", label = "Principales"))
        val porSubir = flan.copy(id = "c", orderItemId = null, draftRoundKey = "ronda")
        val incompleto = barra.copy(id = "d1", orderItemId = "d")
        val sinEstacion = flan.copy(id = "e", orderItemId = "e", unavailableReason = "Actualiza la cuenta")
        assertEquals(listOf(listOf("k1", "a1", "a2"), listOf("b"), listOf("c")),
            gruposParaLiberar(listOf(flan, barra, cocinaDos, fuerte, porSubir, incompleto, sinEstacion)).map { g -> g.map { it.id } })
        assertEquals("una por producto", 1, AvisoSinLiberar(listOf(
            barra.copy(externalId = "x", sourceKey = "round:r:s1"), cocinaDos.copy(externalId = "x", sourceKey = "round:r:s2")), true, false).productos.size)
    }
}
