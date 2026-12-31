package com.avoqado.pos.reservations.presentation.detail

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.model.ClassSessionLite
import com.avoqado.pos.reservations.data.model.CustomerLite
import com.avoqado.pos.reservations.data.model.NoShowCorrection
import com.avoqado.pos.reservations.data.model.NoShowCorrectionRef
import com.avoqado.pos.reservations.data.model.ProductLite
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationServiceLite
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.UndoNoShowPlan
import com.avoqado.pos.reservations.data.model.UndoNoShowResult
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.data.model.CuentaSinAnticipo
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.PreguntaDelAnticipo
import com.avoqado.pos.settings.domain.PosMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import javax.inject.Provider

@OptIn(ExperimentalCoroutinesApi::class)
class ReservationDetailViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun s() { Dispatchers.setMain(dispatcher) }
    @After fun t() { Dispatchers.resetMain() }

    private fun stub(
        status: ReservationStatus = ReservationStatus.CONFIRMED,
        productId: String? = null,
        product: ProductLite? = null,
        services: List<ReservationServiceLite>? = null,
    ) = Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = status, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T10:00:00.000Z", endsAt = "2026-04-29T11:00:00.000Z",
        duration = 60, createdAt = "...", updatedAt = "...",
        productId = productId, product = product, services = services,
    )

    private var canUpdate = true
    private val capProvider: Provider<ReservationsCapability> = Provider { ReservationsCapability(true, true, canUpdate, true) }

    private fun connectivity(online: Boolean = true): ConnectivityMonitor = mockk<ConnectivityMonitor>(relaxed = true).also {
        every { it.isConnected } returns MutableStateFlow(online)
        every { it.isServerReachable } returns MutableStateFlow(true)
        every { it.isFullyConnected } returns online
    }

    // PRINT_STATIONS — new deps default to "no active stations", so the pre-existing tests
    // below (which never fire CHECK_IN) keep exercising exactly the same paths as before this
    // change; only the new CHECK_IN-focused tests below override these.
    private fun defaultSecureStorage(venueId: String? = "v"): SecureStorage {
        val s = mockk<SecureStorage>(relaxed = true)
        every { s.venueId } returns venueId
        every { s.venueTimezone } returns "America/Mexico_City"
        return s
    }

    private fun defaultPrintConfigRepository(config: PrintConfig = PrintConfig()): PrintConfigRepository {
        val r = mockk<PrintConfigRepository>(relaxed = true)
        coEvery { r.refresh(any()) } returns Unit
        every { r.getCurrentConfig() } returns config
        coEvery { r.savedConfig(any()) } returns config
        return r
    }

    private val modo = MutableStateFlow(PosMode.RETAIL)

    private fun buildVm(
        repo: ReservationRepository,
        secureStorage: SecureStorage = defaultSecureStorage(),
        printConfigRepository: PrintConfigRepository = defaultPrintConfigRepository(),
        comandaPrinter: ComandaPrinter = mockk(relaxed = true),
        productsRepository: ProductsRepository = mockk(relaxed = true),
        connectivity: ConnectivityMonitor = connectivity(),
        // D6 · Codex A3 #10: la ficha lee al ABRIRSE el aviso que dejó una hoja cerrada (sin uno, no hay).
        aviso: ReservationRepository.Aviso? = null,
        avisosDeHojas: kotlinx.coroutines.flow.SharedFlow<String> = kotlinx.coroutines.flow.MutableSharedFlow(),
        capability: ReservationsCapability = capProvider.get(),
    ) = run {
        every { repo.tomarAviso(any()) } returns aviso
        every { repo.avisosDeHojas } returns avisosDeHojas
        every { repo.tocaPedirAnticipo(any()) } returns false
        every { repo.yaLaMovieron } returns kotlinx.coroutines.flow.MutableSharedFlow()
        every { repo.enLaCaja } returns com.avoqado.pos.reservations.data.ToquesEnLaCaja(guardado = null) { true }
    }.let { ReservationDetailViewModel(
        repository = repo,
        capabilityProvider = { capability },
        secureStorage = secureStorage,
        printConfigRepository = printConfigRepository,
        comandaPrinter = comandaPrinter,
        productsRepository = productsRepository,
        savedStateHandle = SavedStateHandle(mapOf("reservationId" to "r1")),
        connectivity = connectivity,
        modo = mockk { every { currentMode } returns modo },
        caja = mockk(),
        equipo = mockk(relaxed = true),
    ) }

    /** hz:0e9fdf20:D1, ronda 4: la ficha dice si la cuenta de una mesa se puede cobrar en ESTE aparato. */
    @Test
    fun `solo en modo Mesas la cuenta de una mesa se cobra en este aparato`() {
        val vm = buildVm(mockk(relaxed = true))
        for ((cual, conMesas) in mapOf(PosMode.RETAIL to false, PosMode.RESTAURANT to true, PosMode.RESERVATIONS to false)) {
            modo.value = cual
            assertEquals("$cual", conMesas, vm.conMesas)
        }
    }

    @Test
    fun `hz97e5caff D1 al marcar la llegada se relee la ficha y ya dice cuanto falta cobrar`() = runTest(dispatcher) {
        val cuenta = com.avoqado.pos.reservations.data.model.CuentaSinCobrar("o1", "RES-77", 35000)
        val llego = stub(ReservationStatus.CHECKED_IN).copy(updatedAt = "2026-04-29T10:01:00.000Z")
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returnsMany listOf(
            Result.success(stub(ReservationStatus.CONFIRMED).copy(updatedAt = "2026-04-29T10:00:00.000Z")),
            Result.success(llego.copy(unpaidOrder = cuenta)),
        )
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(llego)
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        assertEquals(ReservationAction.CHECK_IN, vm.state.value.justCompletedAction)
        assertEquals(cuenta, vm.state.value.cuentaSinCobrar)
    }

    @Test
    fun `hz97e5caff D1 cobrada desde la ficha ya no se pide aunque la lectura falle o llegue atrasada`() = runTest(dispatcher) {
        val debe = stub(ReservationStatus.COMPLETED).copy(unpaidOrder = com.avoqado.pos.reservations.data.model.CuentaSinCobrar("o1", "RES-77", 35000))
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returnsMany listOf(Result.success(debe), Result.failure(java.io.IOException("sin red")), Result.success(debe),
            Result.success(debe.copy(unpaidOrder = debe.unpaidOrder!!.copy(amountDueCents = 10000))))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.salioDelCobro(pagada = false) // salió sin cobrar (y la lectura falló): se sigue debiendo
        advanceUntilIdle()
        assertEquals("o1", vm.state.value.cuentaSinCobrar?.id)

        vm.salioDelCobro(pagada = true)
        assertNull("al instante, sin esperar la lectura", vm.state.value.cuentaSinCobrar)
        advanceUntilIdle()
        assertNull("el efectivo guardado sin red todavía no sube", vm.state.value.cuentaSinCobrar)

        vm.refrescar() // subió, y otra caja le había agregado $100
        advanceUntilIdle()
        assertEquals(10000, vm.state.value.cuentaSinCobrar?.amountDueCents)
    }

    @Test
    fun `loads reservation on init`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub())

        val vm = buildVm(repo)
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals("r1", s.reservation?.id)
        assertEquals(false, s.isLoading)
    }

    @Test
    fun `runAction confirm transitions optimistically`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.PENDING))
        coEvery { repo.runAction("r1", ReservationAction.CONFIRM, null) } returns Result.success(stub(ReservationStatus.CONFIRMED))

        val vm = buildVm(repo)
        advanceUntilIdle()
        vm.runAction(ReservationAction.CONFIRM)
        advanceUntilIdle()

        val s = vm.state.value
        assertNull(s.pendingAction)
        assertEquals(ReservationStatus.CONFIRMED, s.reservation?.status)
        assertEquals(ReservationAction.CONFIRM, s.justCompletedAction)
    }

    @Test
    fun `runAction failure rolls back`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.PENDING))
        coEvery { repo.runAction("r1", ReservationAction.NO_SHOW, null) } returns Result.failure(RuntimeException("HTTP 409"))

        val vm = buildVm(repo)
        advanceUntilIdle()
        vm.runAction(ReservationAction.NO_SHOW)
        advanceUntilIdle()

        val s = vm.state.value
        assertNull(s.pendingAction)
        assertEquals(ReservationStatus.PENDING, s.reservation?.status)
        assertTrue(s.error!!.contains("409"))
    }

    @Test
    fun `si otra persona ya la movio lo dice en llano y no con los nombres del servidor`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.PENDING))
        coEvery { repo.runAction("r1", ReservationAction.CONFIRM, null) } returns Result.failure(
            ReservationApiException(400, "No se puede cambiar de COMPLETED a CONFIRMED. Transiciones validas: ninguna"),
        )
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.runAction(ReservationAction.CONFIRM)
        advanceUntilIdle()

        assertEquals("Ya está en «Completada». Así quedó.", vm.state.value.error)
        assertNull(vm.state.value.justCompletedAction)
    }

    @Test
    fun `reschedule over capacity asks for confirmation and retries with consent`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub())
        val first = ReservationRepository.ActionPayload.Reschedule(
            startsAt = "2026-04-30T15:00:00.000Z",
            endsAt = "2026-04-30T16:00:00.000Z",
        )
        coEvery { repo.runAction("r1", ReservationAction.RESCHEDULE, first) } returns Result.failure(
            ReservationApiException(
                status = 409,
                message = "El horario está lleno",
                code = "OVER_CAPACITY_CONFIRMATION_REQUIRED",
                preview = "2 de 1",
            ),
        )
        coEvery {
            repo.runAction(
                "r1",
                ReservationAction.RESCHEDULE,
                first.copy(allowOverCapacity = true),
            )
        } returns Result.success(stub())

        val vm = buildVm(repo)
        advanceUntilIdle()
        vm.runAction(ReservationAction.RESCHEDULE, first)
        advanceUntilIdle()

        assertEquals("El horario está lleno\nOcupación: 2 de 1.", vm.overCapacityConfirmation.value)
        assertNull(vm.state.value.error)

        vm.confirmOverCapacityReschedule()
        advanceUntilIdle()

        assertNull(vm.overCapacityConfirmation.value)
        assertEquals(ReservationAction.RESCHEDULE, vm.state.value.justCompletedAction)
        coVerify(exactly = 1) {
            repo.runAction("r1", ReservationAction.RESCHEDULE, first.copy(allowOverCapacity = true))
        }
    }

    @Test
    fun `check-in with active stations prints a comanda for every booked service`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))

        val checkedIn = stub(
            status = ReservationStatus.CHECKED_IN,
            services = listOf(
                ReservationServiceLite(id = "svc-1", name = "Corte de cabello"),
                ReservationServiceLite(id = "svc-2", name = "Manicure"),
            ),
        )
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(checkedIn.copy(updatedAt = "...1")) // el SERVIDOR lo mueve al guardar

        val station = StationInfo(id = "st1", name = "Estación 1", printerId = "pr1", active = true)
        val config = PrintConfig(stations = listOf(station), defaultStationId = "st1")
        val printConfigRepository = defaultPrintConfigRepository(config)
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val plansSlot = slot<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(plansSlot), config, any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)
        val productsRepository = mockk<ProductsRepository>(relaxed = true)

        val vm = buildVm(
            repo,
            printConfigRepository = printConfigRepository,
            comandaPrinter = comandaPrinter,
            productsRepository = productsRepository,
        )
        advanceUntilIdle()
        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        assertEquals(ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), config, any(), any(), any()) }
        val printedNames = plansSlot.captured.flatMap { it.lines }.map { it.productName }
        assertEquals(listOf("Corte de cabello", "Manicure"), printedNames)
    }

    @Test
    fun `check-in with no active stations does not print and still succeeds`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))

        val checkedIn = stub(
            status = ReservationStatus.CHECKED_IN,
            services = listOf(ReservationServiceLite(id = "svc-1", name = "Corte de cabello")),
        )
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(checkedIn.copy(updatedAt = "...1")) // el SERVIDOR lo mueve al guardar

        // Default printConfigRepository() => PrintConfig() with no stations.
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val vm = buildVm(repo, comandaPrinter = comandaPrinter)
        advanceUntilIdle()
        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        assertEquals(ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
        assertEquals(ReservationAction.CHECK_IN, vm.state.value.justCompletedAction)
        assertNull(vm.state.value.error)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    /** D6 · B: «Llegó» desde una pantalla vieja (el kiosco ya la marcó): el SERVIDOR dice `already`, se dice «Ya estaba así» y NO se reimprime. */
    @Test
    fun `check-in que ya estaba hecho - aviso en gris, la reserva releida y sin comanda`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns
            Result.failure(ReservationRepository.AlreadyDoneException(stub(ReservationStatus.CHECKED_IN)))
        val station = StationInfo(id = "st1", name = "Estación 1", printerId = "pr1", active = true)
        val config = PrintConfig(stations = listOf(station), defaultStationId = "st1")
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val vm = buildVm(repo, printConfigRepository = defaultPrintConfigRepository(config), comandaPrinter = comandaPrinter)
        advanceUntilIdle()

        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(ReservationStatus.CHECKED_IN, s.reservation?.status)
        assertEquals("Ya estaba así: no se cambió nada.", s.error)
        assertTrue("es un aviso neutro, no un error en rojo", s.errorSinRed)
        assertNull(s.justCompletedAction)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sin saber si se guardo - aviso en gris con la reserva releida`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        // «Completar» sólo se puede desde «Llegó»; la relectura la trae ya completada (sólo para verla).
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CHECKED_IN))
        coEvery { repo.runAction("r1", ReservationAction.COMPLETE, null) } returns Result.failure(
            ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO, stub(ReservationStatus.COMPLETED)),
        )
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.runAction(ReservationAction.COMPLETE)
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(ReservationStatus.COMPLETED, s.reservation?.status)
        assertEquals("Sin conexión: no sabemos si se guardó. Revisa cómo quedó.", s.error)
        assertTrue(s.errorSinRed)
        assertNull(s.pendingAction)
        assertNull(s.justCompletedAction)
    }

    // MARK: - D6 · B (Codex A2 #3): una hoja que se cierra a media escritura no se lleva el aviso ni la comanda

    @Test
    fun `se cierra la hoja mientras guarda - el aviso queda para la ficha`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<Reservation?>>()
        coEvery { repo.runAction("r1", ReservationAction.CANCEL, any()) } coAnswers { respuesta.await() }
        val almacen = androidx.lifecycle.ViewModelStore()
        val hoja = buildVm(repo).also { almacen.put("hoja", it) }
        advanceUntilIdle()

        hoja.runAction(ReservationAction.CANCEL, ReservationRepository.ActionPayload.Cancel(null))
        advanceUntilIdle()
        almacen.clear()
        respuesta.complete(Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO)))
        advanceUntilIdle()

        io.mockk.verify {
            repo.dejarAviso("r1", ReservationRepository.Aviso(ReservationRepository.SIN_SABER_SI_SE_GUARDO, sinRed = true))
        }
    }

    /** hz:0e9fdf20:D4 · Codex, caja r6 #2: salieron de la ficha a media respuesta y volvieron a entrar, todavía con la hora de antes. */
    @Test
    fun `P1 se cierra la ficha mientras contesta y la cita ya era otra hora - el aviso lleva la reserva con la nueva`() = runTest(dispatcher) {
        for (alDia in listOf(stub(ReservationStatus.CONFIRMED).copy(startsAt = "2026-04-29T18:00:00.000Z"), null)) {
            val repo: ReservationRepository = mockk(relaxed = true)
            every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
            coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
            coEvery { repo.releer("r1") } returns (alDia?.let { Result.success(it) } ?: Result.failure(java.net.SocketTimeoutException("timeout")))
            val respuesta = kotlinx.coroutines.CompletableDeferred<Result<Reservation?>>()
            coEvery { repo.runAction("r1", ReservationAction.NO_SHOW, any()) } coAnswers { respuesta.await() }
            val almacen = androidx.lifecycle.ViewModelStore()
            val ficha = buildVm(repo).also { almacen.put("ficha", it) }
            advanceUntilIdle()

            ficha.runAction(ReservationAction.NO_SHOW, ReservationRepository.ActionPayload.NoSePresento("KEEP", false, "2026-04-29T16:00:00.000Z"))
            advanceUntilIdle()
            almacen.clear()
            respuesta.complete(Result.failure(ReservationApiException(409, "Lo del SERVIDOR.", code = "APPOINTMENT_TIME_CHANGED")))
            advanceUntilIdle()

            val texto = if (alDia != null) "Lo del SERVIDOR." else "La cita cambió de hora, pero no pudimos leer la nueva. Ciérrala y vuelve a abrirla."
            io.mockk.verify(exactly = 1) { repo.dejarAviso("r1", ReservationRepository.Aviso(texto, sinRed = false, alDia)) }
        }
    }

    @Test
    fun `Codex A3 10 - la ficha ensena al abrirse el aviso que dejo una hoja cerrada`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        val vm = buildVm(repo, aviso = ReservationRepository.Aviso("Ya estaba así: no se cambió nada.", sinRed = true))
        advanceUntilIdle()

        assertEquals("Ya estaba así: no se cambió nada.", vm.state.value.error)
        assertTrue(vm.state.value.errorSinRed)
    }

    @Test
    fun `se cierra la ficha mientras guarda la llegada - no sale comanda, como en produccion (Codex A5 3)`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<Reservation?>>()
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } coAnswers { respuesta.await() }
        val station = StationInfo(id = "st1", name = "Estación 1", printerId = "pr1", active = true)
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val almacen = androidx.lifecycle.ViewModelStore()
        val vm = buildVm(
            repo,
            printConfigRepository = defaultPrintConfigRepository(PrintConfig(stations = listOf(station), defaultStationId = "st1")),
            comandaPrinter = comandaPrinter,
        ).also { almacen.put("ficha", it) }
        advanceUntilIdle()

        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()
        almacen.clear()
        respuesta.complete(
            Result.success(stub(ReservationStatus.CHECKED_IN, productId = "prod-1", product = ProductLite(id = "prod-1", name = "Corte"))),
        )
        advanceUntilIdle()

        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `Codex A3 2 - la respuesta repetida de una llave que ya imprimio en este aparato no imprime otra vez`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(
            stub(ReservationStatus.CHECKED_IN, productId = "prod-1", product = ProductLite(id = "prod-1", name = "Corte"))
                .copy(outcome = ReservationRepository.REPETIDA),
        )
        val station = StationInfo(id = "st1", name = "Estación 1", printerId = "pr1", active = true)
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val vm = buildVm(
            repo,
            printConfigRepository = defaultPrintConfigRepository(PrintConfig(stations = listOf(station), defaultStationId = "st1")),
            comandaPrinter = comandaPrinter,
        )
        advanceUntilIdle()

        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        assertEquals(ReservationAction.CHECK_IN, vm.state.value.justCompletedAction)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    private val estacion = StationInfo(id = "st1", name = "Estación 1", printerId = "pr1", active = true)
    private val conEstacion = PrintConfig(stations = listOf(estacion), defaultStationId = "st1")
    private fun llego(venueId: String = "v") =
        stub(ReservationStatus.CHECKED_IN, productId = "prod-1", product = ProductLite(id = "prod-1", name = "Corte")).copy(venueId = venueId)

    @Test
    fun `Codex A4 5 - la llegada de otra sucursal no imprime en las impresoras de la abierta`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        // El GERENTE marcó la llegada en la sucursal A y cambió a B antes de la respuesta.
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(llego(venueId = "sucursal-a"))
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val vm = buildVm(
            repo,
            secureStorage = defaultSecureStorage(venueId = "sucursal-b"),
            printConfigRepository = defaultPrintConfigRepository(conEstacion),
            comandaPrinter = comandaPrinter,
        )
        advanceUntilIdle()

        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        assertEquals(ReservationAction.CHECK_IN, vm.state.value.justCompletedAction)
        coVerify(exactly = 0) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
    }

    /** hz:7f6c365e:D4: registra la llegada y, mientras la app lee el catálogo para la comanda, entra otra persona ([alLeer]). */
    private fun kotlinx.coroutines.test.TestScope.llegaY(alLeer: (SecureStorage) -> Unit = {}): ComandaPrinter {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(llego())
        val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
        val leyendo = kotlinx.coroutines.CompletableDeferred<Unit>()
        val productos = mockk<ProductsRepository>(relaxed = true)
        // Sólo la lectura de fondo: la otra le abriría el PIN a quien entró.
        coEvery { productos.fetchProducts("v", enSegundoPlano = true) } coAnswers { leyendo.complete(Unit); puerta.await() }
        val sesion = defaultSecureStorage()
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val vm = buildVm(repo, secureStorage = sesion, printConfigRepository = defaultPrintConfigRepository(conEstacion), comandaPrinter = comandaPrinter,
            productsRepository = productos)
        val pantalla = androidx.lifecycle.ViewModelStore().apply { put("Reservas", vm) }
        advanceUntilIdle()
        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()
        assertTrue("todavía está leyendo el catálogo, de fondo", leyendo.isCompleted)
        pantalla.clear()
        alLeer(sesion)
        puerta.complete(Unit)
        advanceUntilIdle()
        return comandaPrinter
    }

    @Test
    fun `si entra otra persona mientras lee el catalogo, la comanda de la llegada sale igual`() = runTest(dispatcher) {
        val impresora = llegaY()
        coVerify(exactly = 1) { impresora.printComandas(any(), conEstacion, any(), any(), any()) }
    }

    @Test
    fun `si cierran la sesion mientras lee el catalogo, la comanda de la llegada sale igual`() = runTest(dispatcher) {
        val impresora = llegaY { every { it.venueId } returns null }
        coVerify(exactly = 1) { impresora.printComandas(any(), conEstacion, any(), any(), any()) }
    }

    @Test
    fun `si cierran la sesion con la llegada en camino, su comanda sale con las impresoras guardadas`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(llego())
        val impresora = mockk<ComandaPrinter>(relaxed = true)
        val impresoras = defaultPrintConfigRepository(conEstacion)
        val vm = buildVm(repo, secureStorage = defaultSecureStorage(venueId = null), printConfigRepository = impresoras, comandaPrinter = impresora)
        advanceUntilIdle()
        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()
        coVerify(exactly = 1) { impresora.printComandas(any(), conEstacion, any(), any(), any()) }
        coVerify(exactly = 0) { impresoras.refresh(any()) } // sin sesión no se le pregunta nada al SERVIDOR
    }

    @Test
    fun `si cambian de sucursal mientras lee el catalogo, la comanda de la llegada no sale en la otra`() = runTest(dispatcher) {
        val impresora = llegaY { every { it.venueId } returns "otra" }
        coVerify(exactly = 0) { impresora.printComandas(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `Codex A5 3 - la comanda usa las estaciones de la sucursal de la reserva, aunque la memoria ya traiga las de otra`() =
        runTest(dispatcher) {
            val repo: ReservationRepository = mockk()
            every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
            coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
            coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(llego())
            // A media espera, la memoria pasó a la configuración de otra sucursal (otra estación, otra impresora).
            val deOtra = PrintConfig(
                stations = listOf(StationInfo(id = "st-b", name = "Barra B", printerId = "pr-b", active = true)),
                defaultStationId = "st-b",
            )
            val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
            coEvery { printConfigRepository.refresh(any()) } returns Unit
            every { printConfigRepository.getCurrentConfig() } returns deOtra
            coEvery { printConfigRepository.savedConfig("v") } returns conEstacion
            val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
            val vm = buildVm(repo, printConfigRepository = printConfigRepository, comandaPrinter = comandaPrinter)
            advanceUntilIdle()

            vm.runAction(ReservationAction.CHECK_IN)
            advanceUntilIdle()

            coVerify(exactly = 1) { comandaPrinter.printComandas(any(), conEstacion, any(), any(), any()) }
            coVerify(exactly = 0) { comandaPrinter.printComandas(any(), deOtra, any(), any(), any()) }
        }

    @Test
    fun `Codex A4 6 - el aviso de una hoja cerrada llega a la ficha abierta aunque la red no conteste`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        coEvery { repo.releer("r1") } returns Result.failure(java.net.SocketTimeoutException("timeout"))
        val avisos = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
        val vm = buildVm(repo, avisosDeHojas = avisos)
        advanceUntilIdle()
        val releida = stub(ReservationStatus.CANCELLED).copy(updatedAt = "2026-04-29T10:08:00.000Z")
        every { repo.tomarAviso("r1") } returns ReservationRepository.Aviso(ReservationRepository.SIN_SABER_SI_SE_GUARDO, sinRed = true, reserva = releida)

        avisos.tryEmit("otra-reserva")
        avisos.tryEmit("r1")
        advanceUntilIdle()

        assertEquals(ReservationRepository.SIN_SABER_SI_SE_GUARDO, vm.state.value.error)
        assertEquals(ReservationStatus.CANCELLED, vm.state.value.reservation?.status)
        coVerify(exactly = 1) { repo.fetchOne("r1") }
    }

    /** Codex, caja r8 #2: volvió a entrar mientras contestaba, y otra caja cobró el resto: con la misma fecha, seguía «Cobrar $200». */
    @Test
    fun `P1 al llegar el aviso con la ficha abierta, su cuenta queda como esta ahora`() = runTest(dispatcher) {
        val conDeuda = yaLlego.copy(unpaidOrder = CuentaSinCobrar("o1", "RES-77", 20000))
        val repo = repoCon(conDeuda)
        coEvery { repo.releer("r1") } returns Result.success(yaLlego)
        val avisos = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
        val vm = buildVm(repo, avisosDeHojas = avisos)
        advanceUntilIdle()
        assertEquals("o1", vm.state.value.cuentaSinCobrar?.id)
        every { repo.tomarAviso("r1") } returnsMany
            listOf(ReservationRepository.Aviso(ReservationRepository.SIN_SABER_SI_SE_GUARDO, sinRed = true, reserva = yaLlego), null)

        avisos.tryEmit("r1")
        advanceUntilIdle()

        assertEquals(ReservationRepository.SIN_SABER_SI_SE_GUARDO, vm.state.value.error)
        assertNull(vm.state.value.cuentaSinCobrar)
    }

    /** Cobrar el resto en otra caja no mueve la fecha de la reserva: la copia del aviso, con la misma, regresaba «Falta cobrar $200». */
    @Test
    fun `P1 al volver a abrir la ficha, la copia del aviso no pisa lo que se acaba de leer con la misma fecha`() = runTest(dispatcher) {
        val repo = repoCon(yaLlego)
        val conDeuda = yaLlego.copy(unpaidOrder = CuentaSinCobrar("o1", "RES-77", 20000))
        val vm = buildVm(repo, aviso = ReservationRepository.Aviso("Lo del SERVIDOR.", sinRed = false, reserva = conDeuda))
        advanceUntilIdle()

        assertEquals("Lo del SERVIDOR.", vm.state.value.error)
        assertNull(vm.state.value.cuentaSinCobrar)
    }

    @Test
    fun `Codex A4 7 - la llegada se guarda pero no se abrio la cuenta - lo dice en vez de celebrar`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns
            Result.success(llego().copy(orderError = "ORDER_CREATION_FAILED"))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(ReservationStatus.CHECKED_IN, s.reservation?.status)
        assertNull("no «Llegada registrada»", s.justCompletedAction)
        // Codex A5 #8: puede ser una visita que paga un pase; no se manda a cobrar sin revisar.
        assertEquals("Se registró la llegada, pero no se abrió su cuenta. Revisa cómo quedó antes de cobrarle.", s.error)
    }

    @Test
    fun `check-in still succeeds when the print side effect throws`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))

        val checkedIn = stub(
            status = ReservationStatus.CHECKED_IN,
            services = listOf(ReservationServiceLite(id = "svc-1", name = "Corte de cabello")),
        )
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(checkedIn.copy(updatedAt = "...1")) // el SERVIDOR lo mueve al guardar

        val printConfigRepository = mockk<PrintConfigRepository>(relaxed = true)
        coEvery { printConfigRepository.refresh(any()) } throws RuntimeException("network down")

        val vm = buildVm(repo, printConfigRepository = printConfigRepository)
        advanceUntilIdle()
        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        // SAFETY RULE #1: the print side effect blew up, but the check-in itself must still
        // report success — it was already committed before the print attempt ran.
        val s = vm.state.value
        assertEquals(ReservationStatus.CHECKED_IN, s.reservation?.status)
        assertEquals(ReservationAction.CHECK_IN, s.justCompletedAction)
        assertNull(s.error)
    }

    @Test
    fun `check-in without a services list falls back to the reservation's single product`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED))

        val checkedIn = stub(
            status = ReservationStatus.CHECKED_IN,
            productId = "prod-1",
            product = ProductLite(id = "prod-1", name = "Corte de cabello"),
            services = null,
        )
        coEvery { repo.runAction("r1", ReservationAction.CHECK_IN, null) } returns Result.success(checkedIn.copy(updatedAt = "...1")) // el SERVIDOR lo mueve al guardar

        val station = StationInfo(id = "st1", name = "Estación 1", printerId = "pr1", active = true)
        val config = PrintConfig(stations = listOf(station), defaultStationId = "st1")
        val printConfigRepository = defaultPrintConfigRepository(config)
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val plansSlot = slot<List<TicketPlan>>()
        coEvery { comandaPrinter.printComandas(capture(plansSlot), config, any(), any(), any()) } returns
            ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null)

        val vm = buildVm(repo, printConfigRepository = printConfigRepository, comandaPrinter = comandaPrinter)
        advanceUntilIdle()
        vm.runAction(ReservationAction.CHECK_IN)
        advanceUntilIdle()

        coVerify(exactly = 1) { comandaPrinter.printComandas(any(), config, any(), any(), any()) }
        val printedNames = plansSlot.captured.flatMap { it.lines }.map { it.productName }
        assertEquals(listOf("Corte de cabello"), printedNames)
    }

    // MARK: - hz:nube0000:na59c6c6 · «Deshacer llegada»

    private val yaLlego get() = stub(ReservationStatus.CHECKED_IN).copy(checkedInAt = "2026-04-29T10:02:00.000Z", checkInMethod = "STAFF")
    /** Dos «Sin cita» se llaman igual: el gerente también lee el código que enseña la ficha (Codex r2 #2). */
    private val deshacer = ReservationRepository.ActionPayload.UndoCheckIn("2026-04-29T10:02:00.000Z", "Sin nombre (X)")

    @Test
    fun `Deshacer llegada solo si ya llego, con permiso, y donde el SERVIDOR puede decir que si`() = runTest(dispatcher) {
        suspend fun sale(r: Reservation): Boolean {
            val vm = buildVm(repoCon(r))
            testScheduler.advanceUntilIdle()
            return vm.state.value.canUndoCheckIn
        }
        assertTrue(sale(yaLlego))
        assertTrue("la marcó la clienta en el kiosco", sale(yaLlego.copy(checkInMethod = "KIOSK_LIST")))
        assertFalse(sale(stub(ReservationStatus.CONFIRMED)))
        assertFalse(sale(stub(ReservationStatus.COMPLETED)))
        assertFalse("la visita de un pase se rechaza en su pantalla", sale(yaLlego.copy(checkInMethod = "PASS")))
        assertFalse("corrigió un «No se presentó»", sale(yaLlego.copy(noShowCorrection = NoShowCorrection())))
        canUpdate = false
        assertFalse("sin permiso de editar reservas", sale(yaLlego))
    }

    @Test
    fun `deshacer manda la llegada que ensena la ficha, una sola vez aunque toquen dos, y dice que cuenta se cancelo`() = runTest(dispatcher) {
        val repo = repoCon(yaLlego)
        coEvery { repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer) } returns
            Result.success(stub(ReservationStatus.CONFIRMED).copy(outcome = "applied", cuentaCancelada = "RES-12345678"))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoCheckIn(yaLlego)
        assertEquals(ReservationAction.UNDO_CHECK_IN, vm.state.value.pendingAction)
        vm.undoCheckIn(yaLlego)
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.runAction(any(), any(), any()) }
        val s = vm.state.value
        assertNull(s.pendingAction)
        assertEquals(ReservationStatus.CONFIRMED, s.reservation?.status)
        assertEquals("RES-12345678", s.cuentaCancelada)
        assertEquals(ReservationAction.UNDO_CHECK_IN, s.justCompletedAction)
    }

    /** Codex r1 #4: RECEPCIÓN la marca y la deshace enseguida; la consulta que salió con la llegada contesta al último. */
    @Test
    fun `una consulta atrasada no regresa la ficha a En curso, y una nueva si se ensena`() = runTest(dispatcher) {
        val cambios = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val llego = yaLlego.copy(updatedAt = "2026-04-29T10:02:00.000Z")
        val repo = repoCon(llego)
        every { repo.changes } returns cambios
        coEvery { repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer) } returns
            Result.success(stub(ReservationStatus.PENDING).copy(outcome = "applied", updatedAt = "2026-04-29T10:03:00.000Z"))
        val vm = buildVm(repo)
        advanceUntilIdle()
        coEvery { repo.fetchOne("r1") } coAnswers { kotlinx.coroutines.delay(3_000); Result.success(llego) }

        cambios.emit(Unit)
        vm.undoCheckIn(llego)
        advanceUntilIdle()
        assertEquals("vuelve a como estaba, no siempre a Confirmada", ReservationStatus.PENDING, vm.state.value.reservation?.status)

        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CANCELLED).copy(updatedAt = "2026-04-29T10:04:00.000Z"))
        cambios.emit(Unit)
        advanceUntilIdle()
        assertEquals(ReservationStatus.CANCELLED, vm.state.value.reservation?.status)
    }

    /** Codex r2 #3: cerró y volvió a abrir la ficha; su primera consulta salió con la llegada y contesta al último. */
    @Test
    fun `la primera consulta de la ficha tampoco regresa lo que ya llego mas nuevo`() = runTest(dispatcher) {
        val cambios = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val llego = yaLlego.copy(updatedAt = "2026-04-29T10:02:00.000Z")
        val repo = repoCon(llego)
        every { repo.changes } returns cambios
        coEvery { repo.fetchOne("r1") } coAnswers { kotlinx.coroutines.delay(3_000); Result.success(llego) }
        val vm = buildVm(repo)
        testScheduler.runCurrent()
        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.CONFIRMED).copy(updatedAt = "2026-04-29T10:03:00.000Z"))

        cambios.emit(Unit)
        advanceUntilIdle()

        assertEquals(ReservationStatus.CONFIRMED, vm.state.value.reservation?.status)
        assertFalse(vm.state.value.isLoading)
    }

    /** Cerró la ficha sin respuesta y la volvió a abrir: el aviso llega antes que su primera consulta. */
    @Test
    fun `el aviso que llega antes de terminar de cargar la ficha no se borra`() = runTest(dispatcher) {
        val avisos = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
        val otra = yaLlego.copy(checkedInAt = "2026-04-29T10:02:41.000Z", updatedAt = "2026-04-29T10:02:41.000Z")
        val repo = repoCon(yaLlego)
        coEvery { repo.fetchOne("r1") } coAnswers { kotlinx.coroutines.delay(3_000); Result.success(otra) }
        val vm = buildVm(repo, avisosDeHojas = avisos)
        testScheduler.runCurrent()
        every { repo.tomarAviso("r1") } returnsMany
            listOf(ReservationRepository.Aviso(ReservationRepository.SIN_SABER_SI_SE_GUARDO, sinRed = true, reserva = otra), null)

        avisos.tryEmit("r1")
        advanceUntilIdle()

        assertFalse(vm.state.value.isLoading)
        assertEquals(ReservationRepository.SIN_SABER_SI_SE_GUARDO, vm.state.value.error)
        assertTrue(vm.state.value.errorSinRed)
        assertEquals(otra.checkedInAt, vm.state.value.reservation?.checkedInAt)
    }

    /** La llegada sin respuesta la deshizo otra tablet. Con el repositorio de verdad: llave K1, K1 (409) y K2. */
    @Test
    fun `P1 repetir una llegada que otra tablet deshizo no manda comanda, y marcarla otra vez manda una`() = runTest(dispatcher) {
        val api = mockk<ReservationApi>()
        val confirmada = stub(ReservationStatus.CONFIRMED, productId = "prod-1", product = ProductLite(id = "prod-1", name = "Corte"))
            .copy(updatedAt = "2026-04-29T10:08:00.000Z")
        val llegoOtraVez = confirmada.copy(
            status = ReservationStatus.CHECKED_IN, checkedInAt = "2026-04-29T10:09:00.000Z", updatedAt = "2026-04-29T10:09:00.000Z", outcome = "applied",
        )
        coEvery { api.get("r1", any(), any()) } returns Result.success(confirmada)
        coEvery { api.releer("r1") } returns Result.success(confirmada)
        coEvery { api.checkIn("r1", any()) } returnsMany listOf(
            Result.failure(java.net.SocketTimeoutException("timeout")),
            Result.failure(ReservationApiException(409, "Esa llegada ya se deshizo. Si ya llegó, márcala otra vez.", code = "CHECK_IN_ALREADY_UNDONE")),
            Result.success(llegoOtraVez),
        )
        val dao = mockk<com.avoqado.pos.reservations.data.PendingReservationActionDao> { every { pendingCount() } returns kotlinx.coroutines.flow.flowOf(0) }
        val conRed = connectivity().also { every { it.isOnline() } returns true }
        val station = StationInfo(id = "st1", name = "Estación 1", printerId = "pr1", active = true)
        val comandaPrinter = mockk<ComandaPrinter>(relaxed = true)
        val vm = buildVm(
            io.mockk.spyk(ReservationRepository(api, dao, conRed)),
            printConfigRepository = defaultPrintConfigRepository(PrintConfig(stations = listOf(station), defaultStationId = "st1")),
            comandaPrinter = comandaPrinter,
        )
        testScheduler.advanceUntilIdle()

        val avisos = listOf(0, 0, 1).map { comandas ->
            vm.runAction(ReservationAction.CHECK_IN)
            testScheduler.advanceUntilIdle()
            coVerify(exactly = comandas) { comandaPrinter.printComandas(any(), any(), any(), any(), any()) }
            vm.state.value.error
        }

        assertTrue(avisos[0]!!.startsWith("Sin conexión: no sabemos si se guardó."))
        assertEquals("Esa llegada ya se deshizo. Si ya llegó, márcala otra vez.", avisos[1])
        assertNull(avisos[2])
        assertEquals(ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
    }

    @Test
    fun `si no se pudo deshacer, la ficha se queda con lo mas nuevo, no con lo de antes de tocar`() = runTest(dispatcher) {
        val cambios = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val llego = yaLlego.copy(updatedAt = "2026-04-29T10:02:00.000Z")
        val repo = repoCon(llego)
        every { repo.changes } returns cambios
        coEvery { repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer) } coAnswers {
            kotlinx.coroutines.delay(3_000)
            Result.failure(ReservationApiException(409, "Sólo se puede deshacer si ya llegó.", code = "CHECK_IN_UNDO_NOT_APPLICABLE"))
        }
        val vm = buildVm(repo)
        advanceUntilIdle()
        vm.undoCheckIn(llego)
        testScheduler.runCurrent()

        coEvery { repo.fetchOne("r1") } returns Result.success(stub(ReservationStatus.COMPLETED).copy(updatedAt = "2026-04-29T10:04:00.000Z"))
        cambios.emit(Unit)
        advanceUntilIdle()

        assertEquals(ReservationStatus.COMPLETED, vm.state.value.reservation?.status)
        assertEquals("Sólo se puede deshacer si ya llegó.", vm.state.value.error)
        assertNull(vm.state.value.pendingAction)
    }

    @Test
    fun `no se deshizo porque su cuenta ya tiene un cobro - lo dice el SERVIDOR y la reserva sigue igual`() = runTest(dispatcher) {
        val repo = repoCon(yaLlego)
        val porque = "Esta reserva ya tiene un cobro: mientras lo tenga, la llegada no se puede deshacer."
        coEvery { repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer) } returns
            Result.failure(ReservationApiException(409, porque, code = "CHECK_IN_UNDO_HAS_PAYMENT"))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoCheckIn(yaLlego); advanceUntilIdle()

        assertEquals(porque, vm.state.value.error)
        assertFalse(vm.state.value.errorSinRed)
        assertEquals(ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
        assertNull(vm.state.value.justCompletedAction)
    }

    /** hz:0e9fdf20:D4 (r7): el aviso dice sólo lo que contestó el SERVIDOR; qué hacer lo dice el recuadro, con la reserva de ahora. */
    @Test
    fun `no se deshizo porque ya tiene un pago - guarda que esa cuenta ya no se deshace, y no vuelve a leer para decirlo`() = runTest(dispatcher) {
        val sinDescontar = yaLlego.copy(
            unpaidOrder = CuentaSinCobrar("o1", "RES-77", 20000),
            depositQuestion = PreguntaDelAnticipo("300", CuentaSinAnticipo("o1", "RES-77")),
        )
        suspend fun queda(r: Reservation, code: String = "CHECK_IN_UNDO_HAS_PAYMENT"): Pair<String?, String?> {
            val repo = repoCon(r)
            coEvery { repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer) } returns
                Result.failure(ReservationApiException(409, "Lo del SERVIDOR.", code = code))
            val vm = buildVm(repo)
            testScheduler.advanceUntilIdle()
            vm.undoCheckIn(r)
            testScheduler.advanceUntilIdle()
            coVerify(exactly = 0) { repo.releer(any()) }
            return vm.state.value.run { error to noSeDeshace }
        }
        assertEquals("Lo del SERVIDOR." to "o1", queda(sinDescontar))
        assertEquals("salió con lo que pagó descontado", "Lo del SERVIDOR." to null, queda(sinDescontar.copy(depositQuestion = null)))
        assertEquals("otro rechazo", "Lo del SERVIDOR." to null, queda(sinDescontar, code = "OTRO"))
    }

    @Test
    fun `sin el PIN del gerente dice por que hacia falta, no el permiso en ingles`() = runTest(dispatcher) {
        val repo = repoCon(yaLlego)
        coEvery { repo.runAction("r1", ReservationAction.UNDO_CHECK_IN, deshacer) } returns
            Result.failure(ReservationApiException(403, "Permission 'orders:cancel-unpaid' required"))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoCheckIn(yaLlego); advanceUntilIdle()

        assertEquals(
            "Esta llegada la marcó otra persona y su cuenta sigue sin cobrar: para deshacerla hace falta un gerente.",
            vm.state.value.error,
        )
    }

    // MARK: - D4 · «Sí llegó»

    private fun karla(
        status: ReservationStatus = ReservationStatus.NO_SHOW,
        correction: NoShowCorrection? = null,
    ) = stub(status).copy(
        customer = CustomerLite(id = "c1", firstName = "Karla", lastName = "Rodríguez"),
        classSession = ClassSessionLite(id = "s1", productName = "Yoga", capacity = 10),
        noShowCorrection = correction,
    )

    private fun repoCon(r: Reservation): ReservationRepository {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(r)
        coEvery { repo.releer("r1") } returns Result.success(r)
        return repo
    }

    private fun resultado(outcome: String = "UNDONE", pending: List<String> = emptyList()) = UndoNoShowResult(
        outcome = outcome,
        reservation = karla(ReservationStatus.CHECKED_IN),
        plan = UndoNoShowPlan(pending = pending),
        correction = NoShowCorrectionRef(id = "c1", pending = pending),
    )

    @Test
    fun `Si llego solo con No se presento y permiso de editar reservaciones`() = runTest(dispatcher) {
        val vm = buildVm(repoCon(karla()))
        advanceUntilIdle()
        assertTrue(vm.state.value.canUndoNoShow)

        val confirmada = buildVm(repoCon(karla(ReservationStatus.CONFIRMED)))
        advanceUntilIdle()
        assertFalse(confirmada.state.value.canUndoNoShow)

        canUpdate = false
        val sinPermiso = buildVm(repoCon(karla()))
        advanceUntilIdle()
        assertFalse(sinPermiso.state.value.canUndoNoShow)
    }

    @Test
    fun `la confirmacion dice a quien, a que clase y a que hora, y solo los renglones que aplican`() = runTest(dispatcher) {
        val repo = repoCon(karla())
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(
            UndoNoShowPlan(creditToReconsume = 1, clearFee = false, restoreDeposit = true, depositAmount = 100.0, packName = "5 clases de yoga"),
        )
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoNoShow()
        advanceUntilIdle()

        val prompt = vm.undo.ui.value.prompt!!
        // 10:00 UTC = 04:00 en la Ciudad de México
        assertEquals("¿Karla R. sí llegó a Yoga de las 04:00?", prompt.title)
        assertEquals(
            listOf(
                "Clase: se le vuelve a descontar 1 de «5 clases de yoga».",
                "Depósito: sus $100.00 vuelven a ser parte de su visita.",
                "Queda en la bitácora quién lo deshizo y a qué hora.",
            ),
            prompt.rows,
        )
        assertTrue(prompt.pending.isEmpty())
        coVerify(exactly = 0) { repo.undoNoShow(any(), any()) }
    }

    /** hz:05efe1a4:D3: una reserva sin clase habla de su cita y de créditos; la de una clase, como siempre (las pruebas de alrededor). */
    @Test
    fun `una cita pagada con paquete no dice clase, ni en la confirmacion ni en el pendiente`() = runTest(dispatcher) {
        val cita = karla().copy(classSession = null, product = com.avoqado.pos.reservations.data.model.ProductLite(id = "f", name = "Facial"))
        val repo = repoCon(cita)
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(
            UndoNoShowPlan(creditToReconsume = 1, pending = listOf("CREDIT_NOT_RECONSUMED")),
        )
        coEvery { repo.undoNoShow("r1", null) } returns Result.success(
            resultado(pending = listOf("CREDIT_NOT_RECONSUMED")).let { it.copy(reservation = it.reservation.copy(classSession = null)) },
        )
        val vm = buildVm(repo)
        advanceUntilIdle()
        vm.undoNoShow(); advanceUntilIdle()

        val pendiente = listOf("No había crédito que descontar: cóbrala o regálala")
        assertEquals("Cita: se le vuelve a descontar 1 crédito de su paquete.", vm.undo.ui.value.prompt!!.rows.first())
        assertEquals(pendiente, vm.undo.ui.value.prompt!!.pending)
        vm.undo.confirm(); advanceUntilIdle()
        assertEquals(pendiente, vm.undo.ui.value.done!!.pending)
        assertEquals(pendiente, vm.state.value.openPendingTexts)
    }

    @Test
    fun `reserva de un pase - el mensaje del pase en vez de la confirmacion`() = runTest(dispatcher) {
        val repo = repoCon(karla())
        coEvery { repo.previewUndoNoShow("r1") } returns Result.failure(
            ReservationApiException(409, "x", code = "NO_SHOW_UNDO_PASS_BOOKING"),
        )
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoNoShow()
        advanceUntilIdle()

        assertNull(vm.undo.ui.value.prompt)
        assertEquals("Esta reserva vino de un pase (TotalPass/Wellhub); corrígela desde su app", vm.undo.ui.value.blocked)
    }

    @Test
    fun `resultado con pendiente - lo ensena y la reserva queda con su franja abierta`() = runTest(dispatcher) {
        val repo = repoCon(karla())
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(UndoNoShowPlan(pending = listOf("CREDIT_NOT_RECONSUMED")))
        coEvery { repo.undoNoShow("r1", null) } returns Result.success(resultado(pending = listOf("CREDIT_NOT_RECONSUMED")))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoNoShow(); advanceUntilIdle()
        assertEquals(listOf("No había clase que descontar: cóbrala o regálala"), vm.undo.ui.value.prompt!!.pending)
        vm.undo.confirm(); advanceUntilIdle()

        val done = vm.undo.ui.value.done!!
        assertEquals("Llegada corregida", done.message)
        assertEquals(listOf("No había clase que descontar: cóbrala o regálala"), done.pending)
        assertNull(vm.undo.ui.value.prompt)
        assertEquals(ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
        assertEquals(listOf("No había clase que descontar: cóbrala o regálala"), vm.state.value.openPendingTexts)
    }

    /** Codex r3 #4: «Sí llegó» tarda; mientras, otra persona la completó y la ficha ya lo leyó. */
    @Test
    fun `la respuesta atrasada de Si llego no regresa la ficha a En curso`() = runTest(dispatcher) {
        val cambios = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val repo = repoCon(karla())
        every { repo.changes } returns cambios
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(UndoNoShowPlan())
        coEvery { repo.undoNoShow("r1", null) } coAnswers {
            kotlinx.coroutines.delay(3_000)
            resultado().let { Result.success(it.copy(reservation = it.reservation.copy(updatedAt = "2026-04-29T10:02:00.000Z"))) }
        }
        val vm = buildVm(repo)
        advanceUntilIdle()
        vm.undoNoShow(); advanceUntilIdle()
        vm.undo.confirm(); testScheduler.runCurrent()

        coEvery { repo.fetchOne("r1") } returns Result.success(karla(ReservationStatus.COMPLETED).copy(updatedAt = "2026-04-29T10:03:00.000Z"))
        cambios.emit(Unit)
        advanceUntilIdle()

        assertEquals(ReservationStatus.COMPLETED, vm.state.value.reservation?.status)
    }

    @Test
    fun `ya estaba corregida lo dice asi`() = runTest(dispatcher) {
        val repo = repoCon(karla())
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(UndoNoShowPlan())
        coEvery { repo.undoNoShow("r1", null) } returns Result.success(resultado(outcome = "ALREADY_UNDONE"))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoNoShow(); advanceUntilIdle()
        vm.undo.confirm(); advanceUntilIdle()

        assertEquals("Ya estaba corregida", vm.undo.ui.value.done?.message)
    }

    /** hz:0e9fdf20:D1: con el anticipo pagado, el SERVIDOR abre su cuenta al corregir la llegada; si no pudo, nadie más lo diría. */
    @Test
    fun `P1 corregida pero sin su cuenta lo dice, y nunca Llegada corregida`() = runTest(dispatcher) {
        val sinCuenta = "Se registró la llegada, pero no se abrió su cuenta. Revisa cómo quedó antes de cobrarle."
        val repo = repoCon(karla())
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(UndoNoShowPlan())
        for (outcome in listOf("UNDONE", "ALREADY_UNDONE")) {
            coEvery { repo.undoNoShow("r1", null) } returns Result.success(resultado(outcome = outcome).copy(orderError = "ORDER_CREATION_FAILED"))
            val vm = buildVm(repo)
            advanceUntilIdle()
            vm.undoNoShow(); advanceUntilIdle()
            vm.undo.confirm(); advanceUntilIdle()

            assertNull("sin palomita", vm.undo.ui.value.done)
            assertEquals(UndoNoShowFlow.Notice(sinCuenta, null), vm.undo.ui.value.notice)
        }

        // Con un pendiente, los dos se leen en la misma ventana.
        coEvery { repo.undoNoShow("r1", null) } returns
            Result.success(resultado(pending = listOf("CREDIT_NOT_RECONSUMED")).copy(orderError = "ORDER_CREATION_FAILED"))
        val vm = buildVm(repo)
        advanceUntilIdle()
        vm.undoNoShow(); advanceUntilIdle()
        vm.undo.confirm(); advanceUntilIdle()
        assertEquals(
            UndoNoShowFlow.Done(sinCuenta, listOf("No había clase que descontar: cóbrala o regálala")), vm.undo.ui.value.done,
        )
    }

    @Test
    fun `dos toques en Si, llego mandan un solo POST`() = runTest(dispatcher) {
        val repo = repoCon(karla())
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(UndoNoShowPlan())
        coEvery { repo.undoNoShow("r1", null) } returns Result.success(resultado())
        val vm = buildVm(repo)
        advanceUntilIdle()
        vm.undoNoShow(); advanceUntilIdle()

        vm.undo.confirm()
        vm.undo.confirm()
        vm.undoNoShow()
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.undoNoShow(any(), any()) }
        coVerify(exactly = 1) { repo.previewUndoNoShow(any()) }
    }

    @Test
    fun `sin red el boton queda en gris y si se toca no pasa de la vista previa`() = runTest(dispatcher) {
        val repo = repoCon(karla())
        coEvery { repo.previewUndoNoShow("r1") } returns Result.failure(
            ReservationRepository.OfflineRequiredException(UndoNoShowTexts.OFFLINE),
        )
        val vm = buildVm(repo, connectivity = connectivity(online = false))
        advanceUntilIdle()

        assertFalse(vm.isOnline.value)
        vm.undoNoShow(); advanceUntilIdle()

        assertNull(vm.undo.ui.value.prompt)
        assertEquals(
            UndoNoShowFlow.Notice("Sin conexión", "Necesita conexión: deshacer un “No se presentó” cambia el paquete y el depósito", warning = true),
            vm.undo.ui.value.notice,
        )
        coVerify(exactly = 0) { repo.undoNoShow(any(), any()) }
    }

    @Test
    fun `pendiente sin resolver - franja con Marcar resuelto, que la cierra`() = runTest(dispatcher) {
        val abierta = NoShowCorrection(pending = listOf("CLASS_UNPAID"), resolvedAt = null, source = "KIOSK", createdAt = "2026-04-29T10:30:00.000Z")
        val repo = repoCon(karla(ReservationStatus.CHECKED_IN, abierta))
        coEvery { repo.resolveNoShowCorrection("r1", null) } returns Result.success("2026-04-29T11:00:00.000Z")
        val vm = buildVm(repo)
        advanceUntilIdle()

        assertEquals(listOf("Esta clase no estaba pagada: cóbrala en caja"), vm.state.value.openPendingTexts)
        vm.resolvePending()
        vm.resolvePending()
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.resolveNoShowCorrection("r1", null) }
        assertTrue(vm.state.value.openPendingTexts.isEmpty())
        assertEquals("Pendiente resuelto", vm.state.value.notice)
    }

    @Test
    fun `Marcar resuelto con la red cortada - aviso en ambar y la franja sigue`() = runTest(dispatcher) {
        val abierta = NoShowCorrection(pending = listOf("CLASS_UNPAID"))
        val repo = repoCon(karla(ReservationStatus.CHECKED_IN, abierta))
        coEvery { repo.resolveNoShowCorrection("r1", null) } returns Result.failure(java.net.SocketTimeoutException("timeout"))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.resolvePending(); advanceUntilIdle()

        assertEquals(UndoNoShowFlow.Notice("Sin conexión", "Necesita conexión para marcarlo resuelto", warning = true), vm.state.value.resolveNotice)
        assertNull("nunca el texto crudo", vm.state.value.error)
        assertEquals(listOf("Esta clase no estaba pagada: cóbrala en caja"), vm.state.value.openPendingTexts)
        assertFalse(vm.state.value.resolvingPending)
    }

    @Test
    fun `Marcar resuelto rechazado - titulo y texto humanizado, no el crudo`() = runTest(dispatcher) {
        val abierta = NoShowCorrection(pending = listOf("CLASS_UNPAID"))
        val repo = repoCon(karla(ReservationStatus.CHECKED_IN, abierta))
        coEvery { repo.resolveNoShowCorrection("r1", null) } returns Result.failure(ReservationApiException(403, "Forbidden"))
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.resolvePending(); advanceUntilIdle()

        assertEquals(UndoNoShowFlow.Notice("No se pudo completar la acción", "No tienes permiso para hacer esto."), vm.state.value.resolveNotice)
        assertNull(vm.state.value.error)
    }

    @Test
    fun `una correccion limpia no es pendiente`() = runTest(dispatcher) {
        val limpia = NoShowCorrection(pending = emptyList(), resolvedAt = null, source = "POS_ANDROID")
        val vm = buildVm(repoCon(karla(ReservationStatus.CHECKED_IN, limpia)))
        advanceUntilIdle()

        assertTrue(vm.state.value.openPendingTexts.isEmpty())
    }

    @Test
    fun `la nota de la correccion dice quien y a que hora - o el kiosco`() {
        val porAna = NoShowCorrection(pending = emptyList(), source = "POS_ANDROID", createdAt = "x", actorName = "Ana")
        val porKiosco = porAna.copy(source = "KIOSK", actorName = null)
        assertEquals("Llegó · corregido 09:40 por Ana", UndoNoShowTexts.correctedNote(porAna, "09:40"))
        assertEquals("Llegó · corregido 09:40 por el kiosco", UndoNoShowTexts.correctedNote(porKiosco, "09:40"))
        assertEquals("Llegó · corregido 09:40", UndoNoShowTexts.correctedNote(porKiosco.copy(source = "DASHBOARD"), "09:40"))
        assertNull("sin hora no hay nota (como iOS)", UndoNoShowTexts.correctedNote(porAna, null))
    }

    // MARK: - Antes de decir «falló» se vuelve a leer la reserva (respuesta perdida, u otro aparato o el kiosco ya la corrigió)

    private val corregida = karla(
        ReservationStatus.CHECKED_IN,
        NoShowCorrection(pending = listOf("CLASS_UNPAID"), source = "KIOSK", createdAt = "2026-04-29T10:30:00.000Z"),
    )

    @Test
    fun `respuesta perdida con la correccion ya hecha - Ya estaba corregida con su pendiente`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returnsMany listOf(Result.success(karla()), Result.success(corregida))
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(UndoNoShowPlan())
        coEvery { repo.undoNoShow("r1", null) } returns Result.failure(java.io.IOException("unexpected end of stream"))
        every { repo.notifyChanged() } returns Unit
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoNoShow(); advanceUntilIdle()
        vm.undo.confirm(); advanceUntilIdle()

        assertEquals(
            UndoNoShowFlow.Done("Ya estaba corregida", listOf("Esta clase no estaba pagada: cóbrala en caja")),
            vm.undo.ui.value.done,
        )
        assertNull(vm.undo.ui.value.notice)
        assertEquals(ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
        assertEquals("KIOSK", vm.state.value.reservation?.noShowCorrection?.source)
        io.mockk.verify(exactly = 1) { repo.notifyChanged() } // el calendario y las listas se vuelven a leer
    }

    @Test
    fun `respuesta perdida sin correccion - se dice que se corto y al reintentar Ya estaba corregida`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returns Result.success(karla())
        coEvery { repo.previewUndoNoShow("r1") } returns Result.success(UndoNoShowPlan())
        coEvery { repo.undoNoShow("r1", null) } returnsMany listOf(
            Result.failure(java.io.IOException("timeout")),
            Result.success(resultado(outcome = "ALREADY_UNDONE")),
        )
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoNoShow(); advanceUntilIdle()
        vm.undo.confirm(); advanceUntilIdle()
        assertEquals(
            UndoNoShowFlow.Notice(
                "No se pudo completar la acción",
                "Se cortó la conexión. Vuelve a tocar «Sí llegó»: si ya se había corregido, no se repite.",
                warning = true,
            ),
            vm.undo.ui.value.notice,
        )

        vm.undo.dismiss()
        vm.undoNoShow(); advanceUntilIdle()
        vm.undo.confirm(); advanceUntilIdle()

        assertEquals("Ya estaba corregida", vm.undo.ui.value.done?.message)
    }

    @Test
    fun `la vista previa dice que ya no aplica porque el kiosco la corrigio - se vuelve a leer, sin el texto crudo`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk()
        every { repo.changes } returns kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        coEvery { repo.fetchOne("r1") } returnsMany listOf(Result.success(karla()), Result.success(corregida))
        coEvery { repo.previewUndoNoShow("r1") } returns Result.failure(
            ReservationApiException(409, "La reservacion esta en estado CHECKED_IN: «Sí llegó» solo corrige un «No asistió»", code = "NO_SHOW_UNDO_NOT_APPLICABLE"),
        )
        every { repo.notifyChanged() } returns Unit
        val vm = buildVm(repo)
        advanceUntilIdle()

        vm.undoNoShow(); advanceUntilIdle()

        assertNull(vm.undo.ui.value.prompt)
        assertNull(vm.undo.ui.value.notice)
        assertEquals("Ya estaba corregida", vm.undo.ui.value.done?.message)
        assertEquals(ReservationStatus.CHECKED_IN, vm.state.value.reservation?.status)
        coVerify(exactly = 0) { repo.undoNoShow(any(), any()) }
    }
}
