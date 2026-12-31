package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationPage
import com.avoqado.pos.payment.presentation.PaymentCompletion
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.ServiceCoursesRepository
import com.avoqado.pos.tables.data.TableRoundDraftStore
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    private val acuses = MutableSharedFlow<SyncAck>(extraBufferCapacity = 8)
    private val cursos = mockk<ServiceCoursesRepository>(relaxed = true).also { c ->
        every { c.courses } returns MutableStateFlow(ServiceCourseSnapshot.DEFAULTS)
        every { c.notice } returns MutableStateFlow(null)
        coEvery { c.guardarPreparacion(any(), any()) } returns true
    }
    private var enLaCuenta = listOf(OrderDetailItem(id = "r1", productName = "Flan", quantity = 2, course = "Postres", serviceCourse = postres))
    private val payEnLaCuenta = listOf(OrderDetailItem(id = "r2", productName = "Pay", quantity = 1, course = "Postres", serviceCourse = postres,
        externalId = "sync:ronda:0"))
    private var sinTiempo = false
    private var tipo: String? = null
    private var borrador: TableRoundDraftStore? = null
    private var guardado = listOf(flan)
    private val cocina = mockk<KitchenPreparationRepository>(relaxed = true).also { c ->
        every { c.negotiated("sucursal") } returns true
        every { c.can(PreparationAction.RELEASE) } returns true
        coEvery { c.savedPage("sucursal", "cuenta", any(), any()) } answers { pagina(guardado) }
        coEvery { c.localPage(any(), any(), any(), any(), any()) } returns null
        coEvery { c.merge("sucursal", any(), false) } answers { secondArg() }
        // Como la de verdad: lo liberado aquí deja de estar retenido en el aparato en ese momento.
        coEvery { c.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val ids = secondArg<List<PreparationLine>>().map { it.id }
            guardado = guardado.map { if (it.id in ids) it.copy(preparation = PreparationCounts(PENDING = it.quantity)) else it }
            guardado.filter { it.id in ids }
        }
    }

    private fun pagina(filas: List<PreparationLine>) = PreparationPage(1, filas, filas.size, false)

    private fun TestScope.mesa(tiempo: ServiceCourseSnapshot = postres, ajena: Boolean = false, borrador: TableRoundDraftStore? = null): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(mockk<TableServiceRepository.TableOwnership>(relaxed = true).also {
            every { it.isLockedForMe(any()) } returns ajena
        })
        coEvery { repository.getOrderDetail("sucursal", any()) } answers { Result.success(OrderDetail(
            id = secondArg(), total = 1000.0, orderType = tipo, preBillBalance = PreBillBalance(100_000, 0, 100_000),
            items = enLaCuenta.map { it.copy(serviceCourse = tiempo.takeUnless { sinTiempo }) })) }
        every { outbox.acks } returns acuses
        every { outbox.pendingCount } returns MutableStateFlow(0)
        coEvery { outbox.tiposElegidos(any(), any()) } returns emptyList()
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
            comandasPendientesStore = mockk(relaxed = true), serviceCoursesRepository = cursos, draftStore = borrador, preparacion = cocina,
        )
        vm.loadCheck()
        advanceUntilIdle()
        return vm
    }

    private fun conMesa(tiempo: ServiceCourseSnapshot = postres, ajena: Boolean = false, borrador: TableRoundDraftStore? = null,
        prueba: suspend TestScope.(TableOrderViewModel) -> Unit) =
        runTest { val vm = mesa(tiempo, ajena, borrador); try { prueba(vm) } finally { vm.viewModelScope.cancel() } }

    /** Un Pay de «Postres» que ESTA tableta mandó: la cuenta ya lo trae y su ronda sale del borrador al leerla. [ronda]: lo que dice la cola. */
    private fun conPayRecienMandado(ronda: String = "ACKED", yaEnLaCuenta: Boolean = true, prueba: suspend TestScope.(TableOrderViewModel) -> Unit) {
        val carpeta = java.nio.file.Files.createTempDirectory("aviso-sin-liberar").toFile()
        try {
            val pay = CartItem(id = "linea", type = CartItemType.ProductItem("pay"), name = "Pay", unitPrice = 5_000, serviceCourse = postres)
            val borrador = TableRoundDraftStore(carpeta).also { this.borrador = it }
            borrador.save("sucursal", "cuenta", emptyList(), mapOf("ronda" to listOf(TableOrderViewModel.PendingLine(pay, "Postres"))),
                preparationRouting = mapOf("ronda" to PrintConfig(stations = listOf(StationInfo("cocina", "Cocina")), defaultStationId = "cocina")))
            every { outbox.observarEstado("ronda") } returns flow { delay(1); emit(ronda) }
            guardado = emptyList() // lo último que bajó es de antes de esa ronda
            if (yaEnLaCuenta) enLaCuenta = payEnLaCuenta
            conMesa(borrador = borrador, prueba = prueba)
        } finally { carpeta.deleteRecursively() }
    }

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

    /** hz:0dc01bdd:D1: lo retenido sale en papel hasta aquí: es la hoja con la que se cocina. */
    @Test fun `D1 la hoja de lo que se libera dice Para llevar`() {
        tipo = "TAKEOUT"
        conMesa { vm ->
            assertTrue(vm.avisarSinLiberar())
            assertNotNull(vm.liberarYCobrar())
            coVerify { cocina.act("sucursal", any(), PreparationAction.RELEASE, any(), any(), any(), any(), any(), LetreroDeCocina("Mesa 5 · Para llevar", null)) }
        }
    }

    /** hz:0dc01bdd:D1 (Codex r6 #3): la CAJERA gira la tablet mientras la hoja espera su letrero. */
    @Test fun `D1 girar el aparato mientras se lee el tipo no pierde la liberacion`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        val disco = CompletableDeferred<Unit>()
        coEvery { outbox.tiposElegidos(any(), any()) } coAnswers { disco.await(); emptyList() }
        val pantalla = launch { vm.liberarYCobrar() }
        runCurrent()
        pantalla.cancelAndJoin()
        disco.complete(Unit)
        advanceUntilIdle()
        coVerify(exactly = 1) { cocina.act("sucursal", listOf(flan), PreparationAction.RELEASE, 2, any(), any(), any(), any(), LetreroDeCocina("Mesa 5", null)) }
    }

    @Test fun `Liberar y cobrar guarda todo lo retenido y luego sigue el cobro`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar(paraDividir = true))
        assertEquals(true, vm.liberarYCobrar()?.paraDividir)
        coVerify(exactly = 1) { cocina.act("sucursal", listOf(flan), PreparationAction.RELEASE, 2, any(), any(), any(), any(), LetreroDeCocina("Mesa 5", null)) }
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
        assertEquals("se puede intentar otra vez", true, vm.aviso?.puedeLiberar)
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
        guardado = listOf(flan.copy(orderItemId = "anulado"), flan.copy(id = "k3", removedAt = "2026-12-22T00:00:00Z"),
            flan.copy(id = "local:ronda:linea:", orderItemId = null, externalId = "sync:ronda:0", sourceKey = "round:ronda:none"))
        assertFalse(vm.avisarSinLiberar())
    }

    @Test fun `la confirmacion de la propia liberacion no relee la cuenta ni tumba el cobro que se esta abriendo`() = conMesa { vm ->
        guardado = listOf(flan, flan.copy(id = "k2", orderItemId = null, productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1)))
        assertTrue(vm.avisarSinLiberar())
        assertNotNull(vm.liberarYCobrar())
        coVerify(exactly = 2) { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        // Dos cantidades, dos envíos: el SERVIDOR confirma el segundo mientras el cobro se prepara.
        var confirmadas = 0
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } coAnswers {
            if (confirmadas++ == 0) {
                acuses.emit(SyncAck("liberar", "ACKED", tipo = SyncIntentTypes.KDS_ITEM_PROGRESS,
                    result = buildJsonObject { put("orderId", "cuenta"); put("items", JsonArray(emptyList())) }))
                yield()
            }
            TrabajoSinResolver(0, 0, emptySet(), 0)
        }
        assertTrue(vm.preparePagar())
        assertTrue("se confirmó a media preparación", confirmadas > 0)
        coVerify(exactly = 1) { repository.getOrderDetail("sucursal", "cuenta") }
    }

    @Test fun `la confirmacion de una ronda si relee la cuenta`() = conMesa { vm ->
        acuses.emit(SyncAck("ronda", "ACKED", tipo = SyncIntentTypes.ADD_ITEMS, result = buildJsonObject { put("orderId", "cuenta") }))
        advanceUntilIdle()
        coVerify(exactly = 2) { repository.getOrderDetail("sucursal", "cuenta") }
        assertTrue(vm.preparePagar())
    }

    @Test fun `lo recien mandado desde aqui avisa y se libera aunque su preparacion todavia no baje`() {
        val bajada = CompletableDeferred<Boolean>()
        coEvery { cursos.guardarPreparacion("sucursal", "cuenta") } coAnswers { bajada.await() }
        conPayRecienMandado { vm ->
            val antes = testScheduler.currentTime
            assertTrue(vm.avisarSinLiberar())
            assertEquals("con algo a la vista no espera a que baje", antes, testScheduler.currentTime)
            assertEquals(listOf("1× Pay · Postres"), vm.aviso?.productos)
            assertEquals(true, vm.aviso?.puedeLiberar)
            assertNotNull(vm.liberarYCobrar())
            // Por su llave, que es como el SERVIDOR lo encuentra; sin atarla a la ronda, que aquí ya no existe.
            coVerify(exactly = 1) { cocina.act("sucursal", match { it.single().let { p -> p.externalId == "sync:ronda:0" && p.draftRoundKey == null } },
                PreparationAction.RELEASE, 1, any(), any(), any(), any(), LetreroDeCocina("Mesa 5", null)) }
            assertTrue(vm.preparePagar())
        }
    }

    @Test fun `si la preparacion no pudo bajar sigue avisando, se vuelve a pedir y al llegar manda el SERVIDOR`() {
        coEvery { cursos.guardarPreparacion("sucursal", "cuenta") } returnsMany listOf(false, true)
        conPayRecienMandado { vm ->
            coVerify(exactly = 1) { cursos.guardarPreparacion("sucursal", "cuenta") }
            assertTrue(vm.avisarSinLiberar())
            vm.cobroDeLaMesa.avisoSinLiberar = null
            repeat(3) { vm.releerLoRetenido(); advanceUntilIdle() }
            coVerify(exactly = 2) { cursos.guardarPreparacion("sucursal", "cuenta") }
            assertFalse("el SERVIDOR ya contestó y no trae nada en espera", vm.avisarSinLiberar())
        }
    }

    @Test fun `la preparacion leida antes de que el SERVIDOR confirme la ronda puede no traerla, y se vuelve a pedir al confirmarse`() =
        conPayRecienMandado(ronda = "PENDING") { vm ->
            assertTrue("bajó, pero su comanda todavía no nacía", vm.avisarSinLiberar())
            vm.cobroDeLaMesa.avisoSinLiberar = null
            acuses.emit(SyncAck("ronda", "ACKED", tipo = SyncIntentTypes.ADD_ITEMS, result = buildJsonObject { put("orderId", "cuenta") }))
            advanceUntilIdle()
            coVerify(exactly = 2) { cursos.guardarPreparacion("sucursal", "cuenta") }
            assertFalse("ya confirmada, manda el SERVIDOR", vm.avisarSinLiberar())
        }

    @Test fun `la preparacion de otra cuenta no da por bajado lo recien mandado en esta`() {
        coEvery { cursos.guardarPreparacion("sucursal", "cuenta") } returns false
        conPayRecienMandado { vm ->
            val aqui = session.current()!!
            coEvery { repository.getOrderDetail("sucursal", "otra") } returns Result.success(OrderDetail(id = "otra", total = 1.0,
                items = listOf(OrderDetailItem(id = "r9", productName = "Té", quantity = 1, course = "Postres", serviceCourse = postres))))
            for (cuenta in listOf(aqui.copy(orderId = "otra"), aqui)) { session.start(cuenta); vm.loadCheck(); advanceUntilIdle() }
            coVerify(exactly = 1) { cursos.guardarPreparacion("sucursal", "otra") }
            assertTrue(vm.avisarSinLiberar())
        }
    }

    @Test fun `lo recien mandado que otra caja anulo o cambio no se avisa`() {
        coEvery { cursos.guardarPreparacion("sucursal", "cuenta") } coAnswers { awaitCancellation() }
        conPayRecienMandado { vm ->
            assertTrue(vm.avisarSinLiberar())
            vm.cobroDeLaMesa.avisoSinLiberar = null
            enLaCuenta = listOf(OrderDetailItem(id = "r1", productName = "Flan", quantity = 2, course = "Postres", serviceCourse = postres))
            vm.loadCheck()
            advanceUntilIdle()
            assertFalse(vm.avisarSinLiberar())
        }
    }

    @Test fun `si el cobro no abrio porque la cuenta se actualizaba, reintentar no repite la pregunta`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        assertNotNull(vm.cobrarSinLiberar())
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(1, 0, setOf(SyncIntentTypes.ADD_ITEMS), 0)
        assertFalse(vm.preparePagar())
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        advanceUntilIdle()
        assertFalse(vm.avisarSinLiberar())
        assertTrue(vm.preparePagar())
    }

    private val porConfirmar = flan.copy(orderItemId = null, draftRoundKey = "ronda", unavailableReason = "La ronda se está confirmando.")

    @Test fun `con su ronda confirmandose dice por que no se puede liberar, y la ventana se pone al dia sola`() = conMesa { vm ->
        guardado = listOf(porConfirmar)
        assertTrue(vm.avisarSinLiberar(paraDividir = true))
        assertEquals(false, vm.aviso?.puedeLiberar)
        assertEquals("no es cosa de permisos", "La ronda se está confirmando.", vm.aviso?.error)
        guardado = listOf(flan)
        vm.loadCheck()
        advanceUntilIdle()
        assertEquals(true, vm.aviso?.puedeLiberar)
        assertNull(vm.aviso?.error)
        assertEquals("sigue a donde iba", true, vm.liberarYCobrar()?.paraDividir)
    }

    @Test fun `si al llegar la cuenta ya no falta nada, la ventana se cierra sola`() = conMesa { vm ->
        guardado = listOf(porConfirmar)
        assertTrue(vm.avisarSinLiberar())
        guardado = emptyList()
        vm.loadCheck()
        advanceUntilIdle()
        assertNull(vm.aviso)
        assertFalse(vm.avisarSinLiberar())
    }

    @Test fun `con una ronda lista y otra confirmandose libera la lista y dice por que falta la otra`() = conMesa { vm ->
        guardado = listOf(flan, porConfirmar.copy(id = "k2", productName = "Pay"))
        assertTrue(vm.avisarSinLiberar())
        assertEquals(true, vm.aviso?.puedeLiberar)
        assertNull("falta una: no cobra sin decirlo", vm.liberarYCobrar())
        coVerify(exactly = 1) { cocina.act("sucursal", listOf(flan), PreparationAction.RELEASE, 2, any(), any(), any(), any(), LetreroDeCocina("Mesa 5", null)) }
        assertEquals("La ronda se está confirmando.", vm.aviso?.error)
        guardado = guardado.map { if (it.id == "k2") flan.copy(id = "k2", orderItemId = null, productName = "Pay") else it }
        vm.loadCheck()
        advanceUntilIdle()
        assertEquals("sólo queda la otra", listOf("2× Pay · Postres"), vm.aviso?.productos)
        assertNotNull(vm.liberarYCobrar())
    }

    @Test fun `al ponerse al dia no abre la ventana que ya se cerro, y tras una liberacion fallida deja intentar otra vez`() = conMesa { vm ->
        guardado = listOf(porConfirmar)
        assertTrue(vm.avisarSinLiberar())
        val disco = CompletableDeferred<Unit>()
        coEvery { cocina.savedPage("sucursal", "cuenta", any(), any()) } coAnswers { disco.await(); pagina(listOf(flan)) }
        vm.loadCheck()
        runCurrent()
        assertNotNull(vm.cobrarSinLiberar())
        disco.complete(Unit)
        advanceUntilIdle()
        assertNull(vm.aviso)

        vm.cobroDeLaMesa.olvidarDecisionSinCobro()
        coEvery { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } throws IllegalStateException("No se pudo guardar.")
        assertTrue(vm.avisarSinLiberar())
        assertNull(vm.liberarYCobrar())
        assertEquals("No se pudo guardar.", vm.aviso?.error)
        assertEquals(true, vm.aviso?.puedeLiberar)
        vm.loadCheck()
        advanceUntilIdle()
        assertNull(vm.aviso?.error)
        assertEquals(true, vm.aviso?.puedeLiberar)
    }

    @Test fun `una ronda que se confirma con la ventana abierta se libera con lo demas al tocar`() = conMesa { vm ->
        // Visto en WINDOWS con 8 s por respuesta: se quedaba en gris con «La ronda se está confirmando» cuando ya estaba confirmada.
        guardado = listOf(flan, porConfirmar.copy(id = "k2", productName = "Pay"))
        assertTrue(vm.avisarSinLiberar())
        guardado = listOf(flan, flan.copy(id = "k2", orderItemId = null, productName = "Pay", quantity = 1, preparation = PreparationCounts(HELD = 1)))
        vm.loadCheck()
        advanceUntilIdle()
        assertNotNull(vm.liberarYCobrar())
        coVerify(exactly = 2) { cocina.act(any(), any(), PreparationAction.RELEASE, any(), any(), any(), any(), any(), any()) }
        assertNull(vm.aviso)
    }

    @Test fun `lo que otra caja libero con la ventana abierta no se libera otra vez y el cobro sigue`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        guardado = listOf(flan.copy(preparation = PreparationCounts(PENDING = 2)))
        assertNotNull(vm.liberarYCobrar())
        nadaLiberado()
        assertTrue(vm.preparePagar())
    }

    @Test fun `lo que otra caja mando con la ventana abierta no se libera sin verse, y se pregunta por eso`() = conMesa { vm ->
        assertTrue(vm.avisarSinLiberar())
        guardado = guardado + flan.copy(id = "k2", orderItemId = null, productName = "Pay")
        assertNotNull(vm.liberarYCobrar())
        coVerify(exactly = 1) { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { cocina.act("sucursal", listOf(flan), PreparationAction.RELEASE, 2, any(), any(), any(), any(), LetreroDeCocina("Mesa 5", null)) }
        assertTrue("el cobro espera la respuesta de lo nuevo", vm.avisarSinLiberar())
        assertEquals(listOf("2× Pay · Postres"), vm.aviso?.productos)
    }

    @Test fun `si la relectura trae menos que la ventana, por lo demas se vuelve a preguntar`() = conMesa { vm ->
        val cafe = flan.copy(id = "k2", orderItemId = null, productName = "Café")
        guardado = listOf(flan, cafe)
        assertTrue(vm.avisarSinLiberar())
        guardado = listOf(flan) // esta vez el aparato no pudo leer el café
        assertNotNull(vm.liberarYCobrar())
        guardado = guardado + cafe
        assertTrue("el café no se liberó: no se cobra como si sí", vm.avisarSinLiberar())
        assertEquals(listOf("2× Café · Postres"), vm.aviso?.productos)
    }

    @Test fun `si otra caja anula lo unico con tiempo, la ventana en gris se cierra y lo anulado no se libera`() = conMesa { vm ->
        val anulado = listOf(OrderDetailItem(id = "r5", productName = "Refresco", quantity = 1))
        guardado = listOf(porConfirmar)
        assertTrue(vm.avisarSinLiberar())
        val conFlan = enLaCuenta
        enLaCuenta = anulado
        sinTiempo = true
        vm.loadCheck()
        advanceUntilIdle()
        assertNull("ya no hay nada que liberar", vm.aviso)

        enLaCuenta = conFlan
        sinTiempo = false
        guardado = listOf(flan)
        vm.loadCheck()
        advanceUntilIdle()
        assertTrue(vm.avisarSinLiberar())
        enLaCuenta = anulado
        sinTiempo = true
        vm.loadCheck()
        advanceUntilIdle()
        assertNotNull(vm.liberarYCobrar())
        nadaLiberado()
    }

    @Test fun `con la cuenta recien abierta, Pagar le da hasta un segundo a lo de cocina que viene en camino`() {
        val bajada = CompletableDeferred<Unit>()
        guardado = emptyList()
        coEvery { cursos.guardarPreparacion("sucursal", "cuenta") } coAnswers { bajada.await(); guardado = listOf(flan); true }
        conMesa { vm ->
            var aviso: Boolean? = null
            launch { aviso = vm.avisarSinLiberar() }
            runCurrent()
            assertNull("espera", aviso)
            bajada.complete(Unit)
            runCurrent()
            assertEquals("llegó y avisó, sin agotar el segundo", true, aviso)
        }
        guardado = emptyList()
        coEvery { cursos.guardarPreparacion("sucursal", "cuenta") } coAnswers { awaitCancellation() }
        conMesa { vm ->
            val antes = testScheduler.currentTime
            assertFalse("no llegó: se cobra como hoy", vm.avisarSinLiberar())
            assertEquals(1_000L, testScheduler.currentTime - antes)
        }
    }

    /** 🔴 DINERO (hz:f240839f:D18, Codex r4 y r5): se pasaba a la otra cuenta de la mesa con «Pagar» a medias o con este aviso abierto, y se cobraba ÉSA. */
    @Test fun `desde que se toca Pagar no se cambia de cuenta`() {
        val otra = OpenCheckSummary("cuenta-2", "2", total = 1000.0, version = 1)
        val bajada = CompletableDeferred<Unit>()
        guardado = emptyList()
        coEvery { cursos.guardarPreparacion("sucursal", "cuenta") } coAnswers { bajada.await(); guardado = listOf(flan); true }
        conMesa { vm ->
            launch { vm.avisarSinLiberar() }
            runCurrent()
            assertNull("mientras espera lo de cocina", vm.switchToCheck(otra))
            assertEquals(CUENTA_SE_ACTUALIZA, vm.blockedNotice.value)
            bajada.complete(Unit)
            runCurrent()
            assertNotNull("montaje: el aviso está abierto", vm.cobroDeLaMesa.avisoSinLiberar)
            assertNull("con el aviso abierto", vm.switchToCheck(otra))
            assertEquals("cuenta", session.current()?.orderId)
            vm.cobroDeLaMesa.avisoSinLiberar = null
            // Codex r6: con «Dividir importe» o con el cobro ya abierto (el selector que se quedó puesto).
            vm.cobroDeLaMesa.dividiendo = true
            assertNull("dividiendo", vm.switchToCheck(otra))
            vm.cobroDeLaMesa.dividiendo = false
            vm.cobroDeLaMesa.abierto = true
            assertNull("cobrando", vm.switchToCheck(otra))
            vm.cobroDeLaMesa.abierto = false
            assertNotNull("sin cobrar, sí", vm.switchToCheck(otra))
        }
    }

    /** Codex r7: la caja regresó sola a la otra cuenta y la pantalla todavía enseña la primera: ese toque no cobra la otra. */
    @Test fun `con otra cuenta activa que la de la pantalla no se cobra`() = conMesa { vm ->
        val vista = session.current()
        assertTrue(vm.esLaCuentaALaVista(vista))
        assertNotNull(vm.switchToCheck(OpenCheckSummary("cuenta-2", "2", total = 1000.0, version = 1)))
        assertFalse(vm.esLaCuentaALaVista(vista))
        assertEquals(CUENTA_SE_ACTUALIZA, vm.blockedNotice.value)
        assertTrue("al día, sí", vm.esLaCuentaALaVista(session.current()))
        // Abierta sin internet: al sincronizar cambia de id y sigue siendo la misma.
        assertTrue(vm.esLaCuentaALaVista(session.current()?.copy(orderId = "local", localOrderId = "cuenta-2")))
    }

    /** …también mientras «Pagar» lee del aparato cuánto se debe (sin internet espera su turno): se guardaba el efectivo en la otra. */
    @Test fun `mientras Pagar revisa la cola no se cambia de cuenta`() {
        val otra = OpenCheckSummary("cuenta-2", "2", total = 1000.0, version = 1)
        conMesa { vm ->
            val disco = CompletableDeferred<Unit>()
            coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } coAnswers { disco.await(); TrabajoSinResolver(0, 0, emptySet(), 0) }
            var abre: Boolean? = null
            launch { abre = vm.preparePagar() }
            runCurrent()
            assertNull(vm.switchToCheck(otra))
            disco.complete(Unit)
            runCurrent()
            assertEquals(true, abre)
            assertEquals("cuenta" to TableSession.Mode.PAYING, session.current()?.let { it.orderId to it.mode })
        }
    }

    @Test fun `si la cuenta llega a media lectura, lo recien mandado no se escapa entre dos lecturas`() {
        val pay = flan.copy(id = "local", orderItemId = null, productName = "Pay", externalId = "sync:ronda:0", sourceKey = "round:ronda:cocina",
            draftRoundKey = "ronda")
        coEvery { cursos.guardarPreparacion("sucursal", "cuenta") } coAnswers { awaitCancellation() }
        val sinElPay = enLaCuenta
        for (paradaEnElBorrador in listOf(true, false)) {
            enLaCuenta = sinElPay
            conPayRecienMandado(ronda = "PENDING", yaEnLaCuenta = false) { vm ->
                val disco = CompletableDeferred<Unit>()
                coEvery { cocina.localPage("sucursal", "cuenta", any(), any(), any()) } coAnswers {
                    if (paradaEnElBorrador) disco.await()
                    pagina(if ("ronda" in borrador!!.load("sucursal", "cuenta").rounds) listOf(pay) else emptyList())
                }
                coEvery { cocina.savedPage("sucursal", "cuenta", any(), any()) } coAnswers {
                    if (!paradaEnElBorrador) disco.await()
                    pagina(guardado)
                }
                var aviso: Boolean? = null
                launch { aviso = vm.avisarSinLiberar() }
                runCurrent()
                enLaCuenta = payEnLaCuenta
                vm.loadCheck()
                runCurrent()
                assertTrue("la ronda ya salió del borrador", borrador!!.load("sucursal", "cuenta").rounds.isEmpty())
                disco.complete(Unit)
                runCurrent() // sin adelantar el reloj: la espera de lo que viene en camino taparía el hueco
                assertEquals("parada en el borrador: $paradaEnElBorrador", true, aviso)
            }
        }
    }

    // Una ronda pasa del borrador a lo recién mandado y de ahí a lo bajado del SERVIDOR, y está en el siguiente antes de dejar el anterior.
    @Test fun `en cualquier momento del viaje de una ronda alguna de las tres lecturas la trae`() = runTest {
        for (a in 0..4) for (b in a..4) for (c in b..4) {
            val momentos = listOf(a, b, c).iterator()
            fun si(lugar: IntRange) = if (momentos.next() in lugar) listOf(flan) else emptyList()
            coEvery { cocina.localPage("sucursal", "cuenta", any(), any(), any()) } answers { pagina(si(0..1)) }
            coEvery { cocina.savedPage("sucursal", "cuenta", any(), any()) } answers { pagina(si(3..4)) }
            assertEquals("leída en los momentos $a, $b y $c", listOf(flan), cocina.sinLiberarEnElAparato("sucursal", "cuenta") { si(1..3) })
        }
    }

    @Test fun `si la cuenta llega mientras se abre la ventana o mientras se libera, no se queda en gris`() = conMesa { vm ->
        // Mientras se abre: se leyó «confirmando» y la cuenta llegó antes de enseñarla.
        guardado = listOf(porConfirmar)
        val disco = CompletableDeferred<Unit>()
        coEvery { cocina.localPage(any(), any(), any(), any(), any()) } coAnswers { disco.await(); null }
        val abre = launch { vm.avisarSinLiberar() }
        runCurrent()
        guardado = listOf(flan, porConfirmar.copy(id = "k2", productName = "Pay"))
        vm.loadCheck()
        disco.complete(Unit)
        advanceUntilIdle()
        assertTrue(abre.isCompleted)
        assertNull(vm.aviso?.error)
        assertEquals(true, vm.aviso?.puedeLiberar)

        // Mientras se libera el Flan: la ronda del Pay se confirma.
        coEvery { cocina.act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            guardado = listOf(flan.copy(id = "k2", orderItemId = null, productName = "Pay"))
            vm.loadCheck()
            yield()
            emptyList()
        }
        assertNull(vm.liberarYCobrar())
        advanceUntilIdle()
        assertEquals("sólo queda el Pay", listOf("2× Pay · Postres"), vm.aviso?.productos)
        assertEquals(true, vm.aviso?.puedeLiberar)
    }

    @Test fun `si una parte no se guardo, el segundo toque solo libera esa`() = conMesa { vm ->
        guardado = listOf(flan, flan.copy(id = "k2", orderItemId = null, productName = "Café", quantity = 1, preparation = PreparationCounts(HELD = 1)))
        val guarda: (List<PreparationLine>) -> List<PreparationLine> = { filas ->
            guardado = guardado.map { g -> if (filas.any { it.id == g.id }) g.copy(preparation = PreparationCounts(PENDING = g.quantity)) else g }
            filas
        }
        coEvery { cocina.act(any(), match { it.single().id == "k1" }, any(), any(), any(), any(), any(), any(), any()) } answers { guarda(secondArg()) }
        var falla = true
        coEvery { cocina.act(any(), match { it.single().id == "k2" }, any(), any(), any(), any(), any(), any(), any()) } answers {
            if (falla) { falla = false; throw IllegalStateException("No se pudo guardar.") }
            guarda(secondArg())
        }
        assertTrue(vm.avisarSinLiberar())
        assertNull(vm.liberarYCobrar())
        assertEquals("No se pudo guardar.", vm.aviso?.error)
        assertEquals("ya no enseña lo que sí se liberó", listOf("1× Café · Postres"), vm.aviso?.productos)
        assertNotNull(vm.liberarYCobrar())
        coVerify(exactly = 1) { cocina.act(any(), match { it.single().id == "k1" }, any(), any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 2) { cocina.act(any(), match { it.single().id == "k2" }, any(), any(), any(), any(), any(), any(), any()) }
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
