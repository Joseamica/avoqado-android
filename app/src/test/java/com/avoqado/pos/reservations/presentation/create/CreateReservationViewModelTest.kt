package com.avoqado.pos.reservations.presentation.create

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.WaitlistRepository
import com.avoqado.pos.reservations.data.model.ProductStaffContract
import com.avoqado.pos.reservations.data.model.ProductStaffMemberContract
import com.avoqado.pos.reservations.data.model.ReservationSchedulingContract
import com.avoqado.pos.reservations.data.model.ReservationSettingsContract
import com.avoqado.pos.tables.data.TablesRepository
import com.avoqado.pos.reservations.domain.MesasOcupadas
import com.avoqado.pos.reservations.domain.CreateReservationDraft
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CreateReservationViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `staff-aware slot failure exposes retryable error and retry clears it`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        val customersRepository: CustomersRepository = mockk(relaxed = true)
        val productsRepository: ProductsRepository = mockk(relaxed = true)
        val tablesRepository: TablesRepository = mockk(relaxed = true)
        val staffRepository: StaffRepository = mockk(relaxed = true)
        val waitlistRepository: WaitlistRepository = mockk(relaxed = true)
        val secureStorage: SecureStorage = mockk(relaxed = true)

        every { productsRepository.products } returns MutableStateFlow(emptyList())
        every { secureStorage.venueTimezone } returns "America/Mexico_City"
        coEvery { customersRepository.fetchCustomers() } returns Result.success(emptyList())
        coEvery { tablesRepository.fetchTables() } returns Result.success(emptyList())
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
        coEvery { productsRepository.fetchProducts(any()) } returns Unit
        coEvery { repository.reservationSettings() } returns Result.success(
            ReservationSettingsContract(
                scheduling = ReservationSchedulingContract(capacityMode = "per_staff"),
            ),
        )
        coEvery { repository.productStaff("service-1") } returns Result.success(
            ProductStaffContract(
                productId = "service-1",
                staffVenueIds = listOf("staff-venue-1"),
                staff = listOf(ProductStaffMemberContract("staff-venue-1", "staff-1")),
                explicit = true,
            ),
        )
        coEvery {
            repository.availableSlots(any(), any(), any(), any(), any(), any(), any())
        } returnsMany listOf(
            // Initial legacy load before a service is selected.
            Result.success(emptyList()),
            Result.failure(IllegalStateException("offline")),
            Result.success(emptyList()),
        )

        val viewModel = CreateReservationViewModel(
            repository,
            customersRepository,
            productsRepository,
            tablesRepository,
            staffRepository,
            waitlistRepository,
            secureStorage,
            SavedStateHandle(),
        )
        advanceUntilIdle()

        viewModel.selectProduct(
            Product(
                id = "service-1",
                name = "Corte",
                type = "APPOINTMENTS_SERVICE",
                duration = 60,
            ),
        )
        advanceUntilIdle()

        assertEquals("No se pudieron cargar los horarios. Reintenta.", viewModel.slotLoadError.value)

        viewModel.loadSlots()
        advanceUntilIdle()

        assertNull(viewModel.slotLoadError.value)
        assertEquals(emptyList<Any>(), viewModel.availableSlots.value)
    }

    // MARK: - D6 · A: «Editar» sin red no sale vacío

    private fun vmEditando(
        repository: ReservationRepository,
        estado: SavedStateHandle = SavedStateHandle(mapOf("editingId" to "r1")),
        waitlist: WaitlistRepository = mockk(relaxed = true),
    ): CreateReservationViewModel {
        val productsRepository: ProductsRepository = mockk(relaxed = true)
        val secureStorage: SecureStorage = mockk(relaxed = true)
        // Un mock relajado no sabe fabricar un `Result` (clase en línea): cada llamada que devuelve uno va resuelta.
        val customersRepository: CustomersRepository = mockk(relaxed = true)
        val tablesRepository: TablesRepository = mockk(relaxed = true)
        val staffRepository: StaffRepository = mockk(relaxed = true)
        every { productsRepository.products } returns MutableStateFlow(emptyList())
        every { secureStorage.venueTimezone } returns "America/Mexico_City"
        coEvery { customersRepository.fetchCustomers() } returns Result.success(emptyList())
        coEvery { tablesRepository.fetchTables() } returns Result.success(emptyList())
        coEvery { staffRepository.getActiveStaff() } returns Result.success(emptyList())
        coEvery { productsRepository.fetchProducts(any()) } returns Unit
        coEvery { repository.reservationSettings() } returns Result.success(ReservationSettingsContract())
        coEvery { repository.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(emptyList())
        return CreateReservationViewModel(
            repository,
            customersRepository,
            productsRepository,
            tablesRepository,
            staffRepository,
            waitlist,
            secureStorage,
            estado,
        )
    }

    @Test
    fun `editar sin red dice que para editar hace falta internet y Reintentar la vuelve a pedir`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        coEvery { repository.fetchOne("r1") } returnsMany listOf(
            Result.failure(java.net.UnknownHostException("sin red")),
            Result.success(
                com.avoqado.pos.reservations.data.model.Reservation(
                    id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
                    status = com.avoqado.pos.reservations.data.model.ReservationStatus.CONFIRMED,
                    channel = com.avoqado.pos.reservations.data.model.ReservationChannel.DASHBOARD,
                    startsAt = "2026-11-20T16:00:00.000Z", endsAt = "2026-11-20T17:00:00.000Z",
                    duration = 60, createdAt = "x", updatedAt = "x", guestName = "Ana",
                ),
            ),
        )
        val vm = vmEditando(repository)
        advanceUntilIdle()

        assertEquals("Sin conexión: para editar necesitas internet. Inténtalo cuando regrese.", vm.editLoadError.value)
        assertEquals(false, vm.editLoaded.value)

        vm.retryEditLoad()
        advanceUntilIdle()

        assertNull(vm.editLoadError.value)
        assertEquals(true, vm.editLoaded.value)
    }

    @Test
    fun `editar con otro error dice que no se pudo cargar`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        coEvery { repository.fetchOne("r1") } returns
            Result.failure(com.avoqado.pos.reservations.data.ReservationApiException(404, "Reserva no encontrada"))
        val vm = vmEditando(repository)
        advanceUntilIdle()

        assertEquals("Reserva no encontrada", vm.editLoadError.value)
        assertEquals(false, vm.editLoaded.value)
    }

    // MARK: - D6 · B: la llave es del formulario (un segundo «Crear» o «Guardar» no hace otra cita)

    private val reservaParaEditar = com.avoqado.pos.reservations.data.model.Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = com.avoqado.pos.reservations.data.model.ReservationStatus.CONFIRMED,
        channel = com.avoqado.pos.reservations.data.model.ReservationChannel.DASHBOARD,
        startsAt = "2026-11-20T16:00:00.000Z", endsAt = "2026-11-20T17:00:00.000Z",
        duration = 60, createdAt = "x", updatedAt = "x", guestName = "Ana",
    )

    @Test
    fun `la llave de «Crear» sobrevive si Android cierra la app en segundo plano`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val llaves = mutableListOf<String>()
        coEvery { repo.createReservation(any(), capture(llaves)) } returns
            Result.failure(ReservationRepository.UnknownOutcomeException("Sin conexión: no sabemos si se creó."))
        val vm = vmDelGiro("RESTAURANT", repo, estado = viernes + (CreateReservationViewModel.LLAVE_DEL_FORMULARIO to "la-de-antes"))
        vm.update { it.copy(customerId = "c1") }
        repeat(2) { vm.submit(); advanceUntilIdle() }
        assertEquals(listOf("la-de-antes", "la-de-antes"), llaves)
    }

    @Test
    fun `si la llave ya se uso con otros datos, el siguiente Guardar lleva otra`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        coEvery { repository.fetchOne("r1") } returns Result.success(reservaParaEditar)
        val llaves = mutableListOf<String>()
        coEvery { repository.updateReservation("r1", any(), capture(llaves)) } returnsMany listOf(
            Result.failure(ReservationRepository.LlaveYaUsadaException()),
            Result.success(reservaParaEditar),
        )
        val vm = vmEditando(repository)
        advanceUntilIdle()

        vm.submit(); advanceUntilIdle()
        vm.submit(); advanceUntilIdle()

        assertEquals(2, llaves.size)
        org.junit.Assert.assertNotEquals(llaves[0], llaves[1])
    }

    // MARK: - Codex A4

    @Test
    fun `Codex A4 2 - tras Ya se habia mandado con otros datos, el siguiente Crear lleva la misma llave`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        val llaves = mutableListOf<String>()
        coEvery { repository.createReservation(any(), capture(llaves)) } returnsMany listOf(
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_CREO)),
            Result.failure(ReservationRepository.LlaveYaUsadaException()),
            Result.success(reservaParaEditar),
        )
        // «Registrar sin cita»: su hora es «ahora», así que nunca es un horario pasado.
        val vm = vmEditando(repository, SavedStateHandle(mapOf("walkin" to "true")))
        advanceUntilIdle()

        vm.submit(); advanceUntilIdle() // se pierde la respuesta
        vm.submit(); advanceUntilIdle() // cambió algo: «Ya se había mandado con otros datos»
        vm.submit(); advanceUntilIdle() // regresó al dato original: la misma llave, el mismo folio

        assertEquals(3, llaves.size)
        assertEquals(1, llaves.toSet().size)
    }

    @Test
    fun `Codex A5 5 - tras Sobre-agendar, el siguiente Crear sin cambios manda lo mismo con la misma llave`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        val cuerpos = mutableListOf<com.avoqado.pos.reservations.data.model.CreateReservationRequest>()
        val llaves = mutableListOf<String>()
        coEvery { repository.createReservation(capture(cuerpos), capture(llaves)) } returnsMany listOf(
            Result.failure(
                com.avoqado.pos.reservations.data.ReservationApiException(409, "El horario está lleno", code = "OVER_CAPACITY_CONFIRMATION_REQUIRED"),
            ),
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_CREO)),
            Result.success(reservaParaEditar),
            Result.success(reservaParaEditar),
        )
        val vm = vmEditando(repository, SavedStateHandle(mapOf("walkin" to "true")))
        advanceUntilIdle()

        vm.submit(); advanceUntilIdle()             // «Horario lleno»
        vm.confirmOverCapacity(); advanceUntilIdle() // «Sobre-agendar»: se pierde la respuesta
        vm.submit(); advanceUntilIdle()             // «Crear» otra vez, sin tocar nada

        assertEquals(true, cuerpos[1].allowOverCapacity)
        assertEquals("el mismo cuerpo: el SERVIDOR repite el folio", cuerpos[1], cuerpos[2])
        assertEquals(llaves[1], llaves[2])

        // Si cambia algo, el permiso ya no vale: el SERVIDOR vuelve a preguntar.
        vm.update { it.copy(internalNotes = "otra cosa") }
        vm.submit(); advanceUntilIdle()
        assertNull(cuerpos[3].allowOverCapacity)
    }

    @Test
    fun `sin respuesta al editar, el formulario se vuelve a abrir como está guardada y no manda nada hasta leerla`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val mandado = mutableListOf<com.avoqado.pos.reservations.data.model.UpdateReservationRequest>()
        val llaves = mutableListOf<String>()
        val sinSaber = ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO)
        coEvery { repo.updateReservation(any(), capture(mandado), capture(llaves)) } returns Result.failure(sinSaber)
        val vm = editandoUnCorteConAna(repo)
        coEvery { repo.fetchOne("r1") } returns Result.failure(java.net.UnknownHostException("sin red"))

        vm.selectProduct(tinte)
        vm.selectStaff(persona("luz"))
        repeat(2) { vm.submit(); advanceUntilIdle() }
        assertEquals("sin leerla no se manda nada", 1, mandado.size)
        assertEquals(sinSaber, vm.result.value?.exceptionOrNull())
        assertEquals("Sin conexión: para editar necesitas internet. Inténtalo cuando regrese.", vm.editLoadError.value)
        vm.resultadoLeido() // «Entendido»: al cambiar de pestaña y regresar no vuelve a salir, y sigue sin dejar guardar
        assertNull(vm.result.value)
        vm.submit(); advanceUntilIdle()
        assertEquals(1, mandado.size)

        // Volvió el internet; mientras tanto, otra persona se la dio a Eva.
        coEvery { repo.fetchOne("r1") } returns Result.success(corteConAna.copy(assignedStaffId = "eva"))
        vm.retryEditLoad(); advanceUntilIdle()
        assertEquals(listOf("corte", "APPOINTMENTS_SERVICE", "eva"), vm.draft.value.run { listOf(productId, productType, assignedStaffId) })
        vm.update { it.copy(internalNotes = "Cumpleaños") }
        vm.submit(); advanceUntilIdle()
        assertEquals(com.avoqado.pos.reservations.data.model.UpdateReservationRequest(internalNotes = JsonPrimitive("Cumpleaños")), mandado.last())
        org.junit.Assert.assertNotEquals(llaves[0], llaves[1])
    }

    @Test
    fun `al terminar de guardar, el resultado ya está cuando se apaga «Guardando…»`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val sinSaber = ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO)
        coEvery { repo.updateReservation(any(), any(), any()) } returns Result.failure(sinSaber)
        val vm = editandoUnCorteConAna(repo)
        val alApagarse = mutableListOf<Throwable?>()
        val oyente = launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            var guardaba = false
            vm.isSubmitting.collect { if (guardaba && !it) alApagarse += vm.result.value?.exceptionOrNull(); guardaba = it }
        }
        vm.submit(); advanceUntilIdle()
        oyente.cancel()
        assertEquals("si no, el botón se prendía un instante sin que se viera el aviso", listOf<Throwable?>(sinSaber), alApagarse)
    }

    @Test
    fun `sin respuesta al editar, si mientras tanto llegó el cliente lo dice y no deja guardar`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        coEvery { repo.updateReservation(any(), any(), any()) } returns
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO))
        val vm = editandoUnCorteConAna(repo)
        coEvery { repo.fetchOne("r1") } returns
            Result.success(corteConAna.copy(status = com.avoqado.pos.reservations.data.model.ReservationStatus.CHECKED_IN))
        vm.update { it.copy(internalNotes = "Cumpleaños") }
        vm.submit(); advanceUntilIdle()
        assertEquals("Esta cita ya está como «Llegó» y no se puede editar.", vm.editLoadError.value)
        assertEquals(false, vm.editLoaded.value)
        assertEquals(ReservationRepository.SIN_SABER_SI_SE_GUARDO, vm.result.value?.exceptionOrNull()?.message)
    }

    // MARK: - hz:fa9494ad:D9 · «Puede que esta cita ya exista»

    private val duplicada = com.avoqado.pos.reservations.data.ReservationApiException(
        409,
        "Puede que esta cita ya exista.",
        code = "POSSIBLE_DUPLICATE_RESERVATION",
        existing = com.avoqado.pos.reservations.data.CitaQueYaExiste(
            id = "r-antes",
            confirmationCode = "RES-AB12",
            startsAt = "2026-12-09T17:30:00.000Z",
            nombre = "Ana López",
        ),
    )

    @Test
    fun `D9 - Crear pide revisar duplicados y el 409 ensena la cita que ya existe sin error`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        val cuerpos = mutableListOf<com.avoqado.pos.reservations.data.model.CreateReservationRequest>()
        coEvery { repository.createReservation(capture(cuerpos), any()) } returns Result.failure(duplicada)
        val vm = vmEditando(repository, SavedStateHandle(mapOf("walkin" to "true")))
        advanceUntilIdle()

        vm.submit(); advanceUntilIdle()

        assertEquals(true, cuerpos[0].checkDuplicates)
        assertNull(cuerpos[0].allowDuplicate)
        assertNull("no es un error: es una pregunta", vm.result.value)
        val aviso = vm.citaDuplicada.value!!
        assertEquals("r-antes", aviso.id)
        assertEquals("Ya hay una cita de Ana López el 9 dic a las 11:30 (RES-AB12).", aviso.texto)
    }

    @Test
    fun `D9 - Crear otra manda el permiso con la misma llave y vale mientras no cambie nada`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        val cuerpos = mutableListOf<com.avoqado.pos.reservations.data.model.CreateReservationRequest>()
        val llaves = mutableListOf<String>()
        coEvery { repository.createReservation(capture(cuerpos), capture(llaves)) } returnsMany listOf(
            Result.failure(duplicada),
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_CREO)),
            Result.success(reservaParaEditar),
            Result.success(reservaParaEditar),
        )
        val vm = vmEditando(repository, SavedStateHandle(mapOf("walkin" to "true")))
        advanceUntilIdle()

        vm.submit(); advanceUntilIdle()     // «Puede que esta cita ya exista»
        vm.crearOtra(); advanceUntilIdle()  // «Crear otra»: se pierde la respuesta
        assertNull(vm.citaDuplicada.value)
        vm.submit(); advanceUntilIdle()     // «Crear» otra vez, sin tocar nada

        assertEquals(true, cuerpos[1].allowDuplicate)
        assertEquals("el mismo cuerpo: el SERVIDOR repite el folio", cuerpos[1], cuerpos[2])
        assertEquals(1, llaves.toSet().size)

        vm.update { it.copy(internalNotes = "otra cosa") }
        vm.submit(); advanceUntilIdle()
        assertNull("si cambia algo, el SERVIDOR vuelve a revisar", cuerpos[3].allowDuplicate)
    }

    @Test
    fun `D9 - Ver la cita desde Promover abre la que existe y no toca la lista de espera (Codex r3 1)`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        coEvery { repository.createReservation(any(), any()) } returns Result.failure(duplicada)
        val waitlist: WaitlistRepository = mockk(relaxed = true)
        val vm = vmEditando(
            repository,
            SavedStateHandle(mapOf("walkin" to "true", "promoteWaitlistId" to "w1", "prefillGuestName" to "Ana", "prefillGuestPhone" to "5512345678")),
            waitlist,
        )
        advanceUntilIdle()
        assertEquals("Promover precarga el teléfono de la lista de espera (Codex p1 #4)", "5512345678", vm.draft.value.guestPhone)

        vm.submit(); advanceUntilIdle()
        var abrir: String? = null
        vm.verCitaExistente { abrir = it }; advanceUntilIdle()

        assertEquals("r-antes", abrir)
        assertNull(vm.citaDuplicada.value)
        io.mockk.coVerify(exactly = 0) { waitlist.promoteEntry(any(), any()) }
    }

    @Test
    fun `D9 - un telefono de mas de 20 caracteres de la lista de espera no se precarga (Codex r4 1)`() = runTest(dispatcher) {
        val vm = vmEditando(
            mockk(relaxed = true),
            SavedStateHandle(mapOf("promoteWaitlistId" to "w1", "prefillGuestPhone" to "+52 (55) 2468-1357 x 12")),
        )
        advanceUntilIdle()
        assertNull(vm.draft.value.guestPhone)
    }

    private fun vmConAlta(respuesta: com.avoqado.pos.customers.data.model.Customer): CreateReservationViewModel {
        val c: CustomersRepository = mockk(relaxed = true)
        coEvery { c.fetchCustomers() } returns Result.success(emptyList())
        coEvery { c.createCustomer(any()) } returns Result.success(respuesta)
        val productos: ProductsRepository = mockk(relaxed = true)
        val tablas: TablesRepository = mockk(relaxed = true)
        val staff: StaffRepository = mockk(relaxed = true)
        val almacen: SecureStorage = mockk(relaxed = true)
        val repo: ReservationRepository = mockk(relaxed = true)
        every { productos.products } returns MutableStateFlow(emptyList())
        every { almacen.venueTimezone } returns "America/Mexico_City"
        coEvery { tablas.fetchTables() } returns Result.success(emptyList())
        coEvery { staff.getActiveStaff() } returns Result.success(emptyList())
        coEvery { productos.fetchProducts(any()) } returns Unit
        coEvery { repo.reservationSettings() } returns Result.failure(IllegalStateException("sin ajustes"))
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(emptyList())
        return CreateReservationViewModel(repo, c, productos, tablas, staff, mockk(relaxed = true), almacen, SavedStateHandle())
    }

    @Test
    fun `D7 - la clienta nueva se elige sola si la recepcionista no cambio de persona`() = runTest(dispatcher) {
        val nueva = com.avoqado.pos.customers.data.model.Customer(id = "nueva", firstName = "Ana")
        val vm = vmConAlta(nueva)
        advanceUntilIdle()
        var avisada = false
        vm.createCustomer(com.avoqado.pos.customers.data.model.CreateCustomerRequest(firstName = "Ana", phone = "+521"), onSuccess = { avisada = true })
        advanceUntilIdle()
        assertEquals("nueva", vm.draft.value.customerId)
        assertEquals(true, avisada)
    }

    @Test
    fun `D7 - si mientras guardaba eligio a otra persona, la nueva no la reemplaza y sale en la lista`() = runTest(dispatcher) {
        val nueva = com.avoqado.pos.customers.data.model.Customer(id = "nueva", firstName = "Ana")
        val vm = vmConAlta(nueva)
        advanceUntilIdle()
        var avisada = false
        vm.createCustomer(com.avoqado.pos.customers.data.model.CreateCustomerRequest(firstName = "Ana", phone = "+521"), onSuccess = { avisada = true })
        vm.update { it.copy(customerId = "otra", customerName = "Otra") }
        advanceUntilIdle()
        assertEquals("otra", vm.draft.value.customerId)
        assertEquals(false, avisada)
        assertEquals(true, vm.customers.value.any { it.id == "nueva" })
    }

    // MARK: - hz:dfe25992:D27: qué mesas están ocupadas a la hora elegida

    private fun instante(iso: String) = java.time.Instant.parse(iso)
    private fun son(vararg ids: String) = MesasOcupadas.Son(ids.toSet())
    private fun repoConMesas(contesta: (java.time.Instant) -> Result<Set<String>>): ReservationRepository =
        mockk<ReservationRepository>(relaxed = true).also { r ->
            coEvery { r.reservedTables(any(), any(), any(), any()) } answers { contesta(firstArg()) }
        }
    private val viernes = mapOf("date" to "2027-01-15", "time" to "20:07")

    @Test
    fun `D27 - pregunta por la hora exacta, y cada vez que cambia`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(if (it == instante("2027-01-16T02:07:00Z")) setOf("m1") else emptySet()) }
        val vm = vmDelGiro("RESTAURANT", repo, estado = viernes)
        assertEquals(son("m1"), vm.mesasOcupadas.value)
        coVerify { repo.reservedTables(instante("2027-01-16T02:07:00Z"), null, null, null) }

        vm.selectTime(java.time.LocalTime.of(23, 0)); advanceUntilIdle()
        assertEquals("también después del último horario que se ofrece", son(), vm.mesasOcupadas.value)
        vm.selectProduct(Product(id = "p1", name = "Cena", type = "SERVICE", duration = 180)); advanceUntilIdle()
        coVerify { repo.reservedTables(instante("2027-01-16T05:00:00Z"), 180, "p1", null) }
    }

    @Test
    fun `D27 - sumar personas no vuelve a preguntar, y otra hora borra lo que se sabía`() = runTest(dispatcher) {
        val llega = CompletableDeferred<Unit>()
        val repo = repoConMesas { Result.success(setOf("m1")) }
        val vm = vmDelGiro("RESTAURANT", repo, estado = viernes)
        vm.updatePartySize(4); advanceUntilIdle()
        coVerify(exactly = 1) { repo.reservedTables(any(), any(), any(), any()) }

        // El repositorio real se traga la cancelación y contesta `failure`: por eso el simulado va en `runCatching`.
        coEvery { repo.reservedTables(any(), any(), any(), any()) } coAnswers { runCatching { llega.await(); setOf("m2") } }
        vm.preguntarMesas(); runCurrent()
        assertEquals("la misma hora: se queda lo que se sabe", son("m1"), vm.mesasOcupadas.value)
        vm.preguntarMesas(); runCurrent()
        assertEquals("la reemplazada no contesta", son("m1"), vm.mesasOcupadas.value)
        vm.selectTime(java.time.LocalTime.of(21, 0)); runCurrent()
        assertEquals(MesasOcupadas.Revisando, vm.mesasOcupadas.value)
        llega.complete(Unit); advanceUntilIdle()
        assertEquals(son("m2"), vm.mesasOcupadas.value)
    }

    @Test
    fun `D27 - sin red no se sabe, y un negocio sin mesas no pregunta`() = runTest(dispatcher) {
        val sinRed = repoConMesas { Result.failure(java.net.UnknownHostException()) }
        assertEquals(MesasOcupadas.NoSeSabe, vmDelGiro("RESTAURANT", sinRed, estado = viernes).mesasOcupadas.value)
        val estudio = repoConMesas { Result.success(emptySet()) }
        vmDelGiro("RESTAURANT", estudio, mesas = emptyList())
        coVerify(exactly = 0) { estudio.reservedTables(any(), any(), any(), any()) }
    }

    @Test
    fun `D27 - al editar pregunta por esa reserva, para que su mesa no salga ocupada`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar)
        vmDelGiro("RESTAURANT", repo, estado = mapOf("editingId" to "r1"))
        coVerify(exactly = 1) { repo.reservedTables(any(), any(), any(), any()) }
        coVerify { repo.reservedTables(instante("2026-11-20T16:00:00Z"), any(), any(), "r1") }
    }

    @Test
    fun `D27 - si otra persona se la ganó, al rechazarla ya sale ocupada, y si no se sabe si se creó no se inventa`() = runTest(dispatcher) {
        var ocupadas = emptySet<String>()
        val repo = repoConMesas { Result.success(ocupadas) }
        val vm = vmDelGiro("RESTAURANT", repo, estado = viernes)
        vm.update { it.copy(customerId = "c1", tableId = "m1") }
        ocupadas = setOf("m1")
        coEvery { repo.createReservation(any(), any()) } returns Result.failure(ReservationApiException(409, "Este horario ya esta reservado para esta mesa"))
        vm.submit(); advanceUntilIdle()
        assertEquals(son("m1"), vm.mesasOcupadas.value)

        coEvery { repo.createReservation(any(), any()) } returns
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_CREO))
        vm.submit(); advanceUntilIdle()
        vm.preguntarMesas(); advanceUntilIdle()
        assertEquals("la mesa podría ser la de esta misma reserva", MesasOcupadas.NoSeSabe, vm.mesasOcupadas.value)
    }

    @Test
    fun `D27 - si las mesas no cargaron se dice, y al abrir Detalles se piden otra vez`() = runTest(dispatcher) {
        val repoDeMesas: TablesRepository = mockk(relaxed = true)
        val vm = vmDelGiro("RESTAURANT", repoConMesas { Result.success(setOf("m1")) }, estado = viernes, mesas = null, repoDeMesas = repoDeMesas)
        assertEquals(false, vm.mesasLeidas.value)

        coEvery { repoDeMesas.fetchTables() } returns Result.success(listOf(com.avoqado.pos.tables.data.Table("m1", "1", 4)))
        vm.preguntarMesas(); advanceUntilIdle()
        assertEquals(true, vm.mesasLeidas.value)
        assertEquals(son("m1"), vm.mesasOcupadas.value)
        vm.preguntarMesas(); advanceUntilIdle()
        coVerify(exactly = 2) { repoDeMesas.fetchTables() }
    }

    @Test
    fun `D7 - si los clientes no cargaron no es que no haya, y al abrir la lista se piden otra vez sin perder al recien creado`() = runTest(dispatcher) {
        val repoDeClientes: CustomersRepository = mockk(relaxed = true)
        val vm = vmDelGiro("RESTAURANT", repoDeClientes = repoDeClientes, clientes = Result.failure(Exception("sin red")))
        assertEquals(false, vm.clientesLeidos.value)

        val ana = com.avoqado.pos.customers.data.model.Customer(id = "ana", firstName = "Ana")
        coEvery { repoDeClientes.createCustomer(any()) } returns Result.success(ana)
        vm.createCustomer(mockk(relaxed = true)); advanceUntilIdle()
        assertEquals("crear uno no carga a los demás", false, vm.clientesLeidos.value)

        // La consulta salió antes de que Ana existiera: llega sin ella.
        coEvery { repoDeClientes.fetchCustomers(background = true) } returns
            Result.success(listOf(com.avoqado.pos.customers.data.model.Customer(id = "beto", firstName = "Beto")))
        vm.preguntarClientes(); advanceUntilIdle()
        assertEquals(true, vm.clientesLeidos.value)
        assertEquals(listOf("ana", "beto"), vm.customers.value.map { it.id })

        vm.preguntarClientes(); advanceUntilIdle()
        coVerify(exactly = 1) { repoDeClientes.fetchCustomers(background = true) }
    }

    /** hz:4088e050:D4: el SERVIDOR no deja cambiarle el servicio ni la hora: son los de su clase. */
    @Test
    fun `al editar sabe si la reserva es de una clase`() = runTest(dispatcher) {
        for ((clase, esDeClase) in listOf(null to false, "clase-1" to true)) {
            val repo = repoConMesas { Result.success(emptySet()) }
            coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar.copy(classSessionId = clase))
            assertEquals(esDeClase, vmDelGiro("SALON", repo, estado = mapOf("editingId" to "r1")).editandoClase.value)
        }
    }

    @Test
    fun `D27 - al editar viaja sólo lo que cambió - una nota no quita la mesa que otra persona acaba de poner`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val mandado = mutableListOf<com.avoqado.pos.reservations.data.model.UpdateReservationRequest>()
        coEvery { repo.updateReservation(any(), capture(mandado), any()) } returns Result.failure(ReservationApiException(400, "no"))
        coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar.copy(tableId = "m1", specialRequests = "Ventana"))
        val vm = vmDelGiro("RESTAURANT", repo, estado = mapOf("editingId" to "r1"))

        vm.update { it.copy(internalNotes = "Cumpleaños") }
        vm.submit(); advanceUntilIdle()
        vm.update { it.copy(tableId = null, internalNotes = null, specialRequests = null) }
        vm.submit(); advanceUntilIdle()
        val vacio = com.avoqado.pos.reservations.data.model.UpdateReservationRequest()
        assertEquals(
            listOf(vacio.copy(internalNotes = JsonPrimitive("Cumpleaños")), vacio.copy(tableId = JsonNull, specialRequests = JsonNull)),
            mandado,
        )
    }

    @Test
    fun `D4 - al editar a un invitado, borrar su teléfono y su correo sí viaja, y lo que no se tocó no`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val cuerpos = mutableListOf<String>()
        coEvery { repo.updateReservation(any(), any(), any()) } answers {
            cuerpos += Json.encodeToString(com.avoqado.pos.reservations.data.model.UpdateReservationRequest.serializer(), secondArg())
            Result.failure(ReservationApiException(400, "no"))
        }
        val invitada = reservaParaEditar.copy(customerId = null, guestName = "Rosa", guestPhone = "5512345678", guestEmail = "rosa@ejemplo.mx")
        suspend fun TestScope.guarda(cambio: (CreateReservationDraft) -> CreateReservationDraft) {
            coEvery { repo.fetchOne("r1") } returns Result.success(invitada)
            val vm = vmDelGiro("SALON", repo, estado = mapOf("editingId" to "r1"))
            vm.update(cambio)
            vm.submit(); advanceUntilIdle()
        }

        guarda { it.copy(guestPhone = null) }
        guarda { it.copy(guestEmail = null) }
        guarda { it.copy(guestPhone = null, guestEmail = null) }
        guarda { it.copy(guestPhone = "5599990000") }
        guarda { it.copy(internalNotes = "x") }
        assertEquals(
            listOf(
                // El SERVIDOR no acepta `null` en el teléfono: vacío es «sin teléfono», también en las versiones ya publicadas.
                """{"guestPhone":""}""",
                """{"guestEmail":null}""",
                """{"guestPhone":"","guestEmail":null}""",
                """{"guestPhone":"5599990000"}""",
                """{"internalNotes":"x"}""",
            ),
            cuerpos,
        )
    }

    /** hz:01434b10:D5: el cliente no se cambia: ni si algo lo mueve en el formulario viaja, y lo demás sí se guarda. */
    @Test
    fun `D5 - al editar la de un cliente, su cliente nunca viaja`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val cuerpos = mutableListOf<String>()
        coEvery { repo.updateReservation(any(), any(), any()) } answers {
            cuerpos += Json.encodeToString(com.avoqado.pos.reservations.data.model.UpdateReservationRequest.serializer(), secondArg())
            Result.failure(ReservationApiException(400, "no"))
        }
        coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar.copy(customerId = "c1", guestName = null))
        val vm = vmDelGiro("SALON", repo, estado = mapOf("editingId" to "r1"))
        assertEquals(false, vm.draft.value.isGuest)
        vm.update { it.copy(customerId = "c9", internalNotes = "x") }
        vm.submit(); advanceUntilIdle()
        assertEquals(listOf("""{"internalNotes":"x"}"""), cuerpos)
    }

    @Test
    fun `D6 - si otra tablet ya marcó la llegada, «Editar» lo dice al abrir y no al guardar`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val yaLlego = com.avoqado.pos.reservations.data.model.ReservationStatus.CHECKED_IN
        coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar.copy(status = yaLlego))
        val vm = vmDelGiro("RESTAURANT", repo, estado = mapOf("editingId" to "r1"))
        assertEquals(false, vm.editLoaded.value)
        assertEquals("Esta reserva ya está como «Llegó» y no se puede editar.", vm.editLoadError.value)
    }

    @Test
    fun `D27 - al editar, tocar «Servicio» no le quita a la cita quien la atiende ni enseña otra duración`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val mandado = mutableListOf<com.avoqado.pos.reservations.data.model.UpdateReservationRequest>()
        coEvery { repo.updateReservation(any(), capture(mandado), any()) } returns Result.failure(ReservationApiException(400, "no"))
        coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar.copy(productId = "p1", assignedStaffId = "s1"))
        // Ya no da ese servicio: la cita sigue siendo suya.
        coEvery { repo.productStaff(any()) } returns Result.success(ProductStaffContract(productId = "p1"))
        val porProfesionista = ReservationSettingsContract(scheduling = ReservationSchedulingContract(capacityMode = "per_staff"))
        val corte = Product(id = "p1", name = "Corte", type = "APPOINTMENTS_SERVICE", duration = 90)
        val vm = vmDelGiro("SALON", repo, estado = mapOf("editingId" to "r1"), catalogo = listOf(corte), ajustes = Result.success(porProfesionista))

        vm.selectProduct(corte)
        vm.update { it.copy(internalNotes = "x") }
        advanceUntilIdle()
        assertEquals(60, vm.draft.value.durationMinutes)
        vm.submit(); advanceUntilIdle()
        assertEquals(listOf(com.avoqado.pos.reservations.data.model.UpdateReservationRequest(internalNotes = JsonPrimitive("x"))), mandado)
    }

    /** «Corte» lo dan Ana y Eva; «Tinte», sólo Luz. La cita es un corte con Ana, en un negocio que agenda por profesionista. */
    private fun TestScope.editandoUnCorteConAna(repo: ReservationRepository): CreateReservationViewModel {
        fun atienden(producto: String, vararg quienes: String) = Result.success(
            ProductStaffContract(productId = producto, staff = quienes.map { ProductStaffMemberContract(staffVenueId = "sv-$it", staffId = it) }),
        )
        coEvery { repo.fetchOne("r1") } returns Result.success(corteConAna)
        coEvery { repo.productStaff("corte") } returns atienden("corte", "ana", "eva")
        coEvery { repo.productStaff("tinte") } coAnswers { kotlinx.coroutines.delay(5_000); atienden("tinte", "luz") }
        return vmDelGiro(
            "SALON", repo, estado = mapOf("editingId" to "r1"), catalogo = listOf(corte, tinte),
            ajustes = Result.success(ReservationSettingsContract(scheduling = ReservationSchedulingContract(capacityMode = "per_staff"))),
        )
    }
    private val corteConAna = reservaParaEditar.copy(productId = "corte", assignedStaffId = "ana")
    private val corte = Product(id = "corte", name = "Corte", type = "APPOINTMENTS_SERVICE", duration = 60)
    private val tinte = Product(id = "tinte", name = "Tinte", type = "APPOINTMENTS_SERVICE", duration = 60)
    private fun persona(id: String) = com.avoqado.pos.pos.data.StaffMember(id = id, firstName = id)

    @Test
    fun `D27 - al editar, cambiar de servicio regresa a quien ya atendía la cita, sin esperar la lista de quién lo da`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val mandado = mutableListOf<com.avoqado.pos.reservations.data.model.UpdateReservationRequest>()
        coEvery { repo.updateReservation(any(), capture(mandado), any()) } returns Result.failure(ReservationApiException(400, "no"))
        val vm = editandoUnCorteConAna(repo)

        vm.selectProduct(tinte)
        vm.selectStaff(persona("luz"))
        coEvery { repo.productStaff("corte") } returns Result.failure(java.io.IOException("sin red"))
        vm.selectProduct(corte)
        assertEquals("ana", vm.draft.value.assignedStaffId)
        vm.update { it.copy(internalNotes = "x") }
        vm.submit(); advanceUntilIdle()

        // «Cualquiera», elegido a mano, sí viaja, aunque se vuelva a tocar el mismo servicio.
        vm.selectStaff(null)
        vm.selectProduct(corte)
        vm.submit(); advanceUntilIdle()
        val nota = com.avoqado.pos.reservations.data.model.UpdateReservationRequest(internalNotes = JsonPrimitive("x"))
        assertEquals(listOf(nota, nota.copy(assignedStaffId = JsonNull)), mandado)
    }

    @Test
    fun `D27 - al editar, si se eligió a quien no da el servicio antes de llegar la lista, regresa quien ya la atendía`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val mandado = mutableListOf<com.avoqado.pos.reservations.data.model.UpdateReservationRequest>()
        coEvery { repo.updateReservation(any(), capture(mandado), any()) } returns Result.failure(ReservationApiException(400, "no"))
        val vm = editandoUnCorteConAna(repo)
        val laLista = Result.success(
            ProductStaffContract(productId = "corte", staff = listOf("ana", "eva").map { ProductStaffMemberContract(staffVenueId = "sv-$it", staffId = it) }),
        )
        coEvery { repo.productStaff("corte") } coAnswers { kotlinx.coroutines.delay(5_000); laLista }
        fun quedaAlElegir(quien: com.avoqado.pos.pos.data.StaffMember?): String? {
            vm.selectProduct(corte)
            vm.selectStaff(quien)
            advanceUntilIdle()
            return vm.draft.value.assignedStaffId
        }

        assertEquals("eva", quedaAlElegir(persona("eva")))
        assertNull("«Cualquiera» se respeta", quedaAlElegir(null))
        assertEquals("ana", quedaAlElegir(persona("luz")))
        vm.update { it.copy(internalNotes = "Cumpleaños") }
        vm.submit(); advanceUntilIdle()
        assertEquals(listOf(com.avoqado.pos.reservations.data.model.UpdateReservationRequest(internalNotes = JsonPrimitive("Cumpleaños"))), mandado)
    }

    @Test
    fun `dos toques en «Reintentar» leen una vez, y la segunda no borra lo que ya se escribió`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        coEvery { repo.fetchOne("r1") } returns Result.failure(java.net.UnknownHostException("sin red"))
        val vm = vmDelGiro("RESTAURANT", repo, estado = mapOf("editingId" to "r1"))
        var tarda = 1_000L
        coEvery { repo.fetchOne("r1") } coAnswers { kotlinx.coroutines.delay(tarda.also { tarda = 5_000 }); Result.success(reservaParaEditar) }
        repeat(2) { vm.retryEditLoad(); runCurrent() }
        advanceTimeBy(1_500)
        vm.update { it.copy(internalNotes = "Cumpleaños") }
        advanceUntilIdle()
        assertEquals("Cumpleaños", vm.draft.value.internalNotes)
    }

    @Test
    fun `D27 - si Android recupera la pantalla, lo que se cambie sobre lo recién leído lleva otra llave`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val llaves = mutableListOf<String>()
        coEvery { repo.updateReservation(any(), any(), capture(llaves)) } returns Result.failure(ReservationApiException(400, "no"))
        coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar)
        val vm = vmDelGiro("RESTAURANT", repo, estado = mapOf("editingId" to "r1", CreateReservationViewModel.LLAVE_DEL_FORMULARIO to "la-de-antes"))
        vm.update { it.copy(tableId = "m4") }
        vm.submit(); advanceUntilIdle()
        org.junit.Assert.assertNotEquals("la-de-antes", llaves.single())
    }

    @Test
    fun `la consulta de horarios de otro día, ya reemplazada, no deja su falla encima de la nueva`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val porProfesionista = ReservationSettingsContract(scheduling = ReservationSchedulingContract(capacityMode = "per_staff"))
        coEvery { repo.productStaff("p1") } returns Result.failure(Exception("sin permiso"))
        val vm = vmDelGiro("SALON", repo, ajustes = Result.success(porProfesionista))
        vm.selectProduct(Product(id = "p1", name = "Corte", type = "APPOINTMENTS_SERVICE", duration = 60)); advanceUntilIdle()
        // El repositorio real se traga la cancelación y contesta `failure`.
        coEvery { repo.availableSlots(eq(java.time.LocalDate.of(2027, 1, 15)), any(), any(), any(), any(), any(), any()) } coAnswers {
            runCatching { kotlinx.coroutines.awaitCancellation() }
        }
        vm.selectDate(java.time.LocalDate.of(2027, 1, 15)); runCurrent()
        vm.selectDate(java.time.LocalDate.of(2027, 1, 16)); advanceUntilIdle()
        assertNull(vm.slotLoadError.value)
        assertEquals(emptyList<Any>(), vm.availableSlots.value)
    }

    // MARK: - hz:c4dc4b15:D1: se elegía a quien está ocupado y el «no» salía hasta guardar

    private val enero15 = mapOf("date" to "2040-01-15", "time" to "12:00")
    private fun hora(h: Int, vararg libres: String) =
        com.avoqado.pos.reservations.data.ReservationTimeSlot(java.time.LocalTime.of(h, 0), available = true, personalLibre = libres.toSet())

    @Test
    fun `c4dc D1 - al crear, si con esa persona la hora ya no viene lo dice, y con otra hora se quita`() = runTest(dispatcher) {
        val vm = vmDelGiro("SALON", estado = enero15, horas = { quien ->
            Result.success(if (quien == "ana") listOf(hora(13, "ana")) else listOf(hora(12), hora(13)))
        })
        assertNull(vm.avisoDeHora.value)
        vm.selectStaff(persona("ana")); advanceUntilIdle()
        assertEquals("Las 12:00 no están entre los horarios disponibles.", vm.avisoDeHora.value)
        vm.selectTime(java.time.LocalTime.of(13, 0)); advanceUntilIdle()
        assertNull(vm.avisoDeHora.value)
    }

    @Test
    fun `c4dc D1 - si la lista no llega no inventa el aviso, y las horas de siempre dicen que no se comprobaron`() = runTest(dispatcher) {
        var falla = true
        val vm = vmDelGiro("SALON", estado = enero15, horas = {
            if (falla) Result.failure(java.net.UnknownHostException()) else Result.success(listOf(hora(13)))
        })
        assertNull(vm.avisoDeHora.value)
        assertNull("se quedan las horas de siempre", vm.availableSlots.value)
        assertEquals("No pudimos comprobar los horarios. Al guardar se revisa si la hora está libre.", vm.horasSinComprobar.value)
        falla = false
        vm.loadSlots(); advanceUntilIdle()
        assertNull(vm.horasSinComprobar.value)
        assertEquals("Las 12:00 no están entre los horarios disponibles.", vm.avisoDeHora.value)
    }

    @Test
    fun `c4dc D1 - una hora tocada mientras la lista cargaba se revisa al llegar`() = runTest(dispatcher) {
        val llega = CompletableDeferred<Unit>()
        val repo = repoConMesas { Result.success(emptySet()) }
        val vm = vmDelGiro("SALON", repo, estado = enero15)
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } coAnswers { runCatching { llega.await(); listOf(hora(12)) } }
        vm.loadSlots(); runCurrent()
        vm.selectTime(java.time.LocalTime.of(14, 0)); runCurrent()
        assertNull("mientras carga no se sabe", vm.avisoDeHora.value)
        assertEquals("Revisando qué horarios están libres…", vm.horasSinComprobar.value)
        llega.complete(Unit); advanceUntilIdle()
        assertEquals("Las 14:00 no están entre los horarios disponibles.", vm.avisoDeHora.value)
    }

    @Test
    fun `c4dc D1 - si el catálogo trae la duración que faltaba, la lista se vuelve a pedir con ella`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val llega = CompletableDeferred<Unit>()
        val catalogo = MutableStateFlow(listOf(sinDuracion))
        val sinAjustes = Result.failure<ReservationSettingsContract>(ReservationApiException(500, ""))
        val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = sinAjustes, catalogoVivo = catalogo, llegaElCatalogo = llega)
        vm.selectProduct(sinDuracion); advanceUntilIdle()
        assertNull(vm.draft.value.durationMinutes)
        catalogo.value = listOf(sinDuracion.copy(duration = 30)); llega.complete(Unit); advanceUntilIdle()
        assertEquals(30, vm.draft.value.durationMinutes)
        coVerify { repo.availableSlots(any(), 30, any(), "p1", null, false, null) }
    }

    @Test
    fun `c4dc D1 - sin haber leído los Ajustes no se queda «Revisando»`() = runTest(dispatcher) {
        val sinRed = java.net.UnknownHostException()
        val vm = vmDelGiro("SALON", estado = enero15, ajustes = Result.failure(sinRed), horas = { Result.failure(sinRed) })
        assertEquals("No pudimos comprobar los horarios. Al guardar se revisa si la hora está libre.", vm.horasSinComprobar.value)
    }

    @Test
    fun `c4dc D1 - no lo dice con agenda por personal, a quien llegó sin apartar ni de una hora que ya pasó`() = runTest(dispatcher) {
        val porPersonal = ReservationSettingsContract(scheduling = ReservationSchedulingContract(capacityMode = "per_staff"))
        assertNull(vmDelGiro("SALON", estado = enero15, ajustes = Result.success(porPersonal)).avisoDeHora.value)
        assertNull(vmDelGiro("SALON", estado = enero15 + ("walkin" to "true")).avisoDeHora.value)
        assertNull(vmDelGiro("SALON", estado = enero15 + ("date" to "2020-01-15")).avisoDeHora.value)
        // Ahí tampoco se dice que las horas no se comprobaron.
        val noLlega = { _: String? -> Result.failure<List<com.avoqado.pos.reservations.data.ReservationTimeSlot>>(java.net.UnknownHostException()) }
        assertNull(vmDelGiro("SALON", estado = enero15, ajustes = Result.success(porPersonal), horas = noLlega).horasSinComprobar.value)
        assertNull(vmDelGiro("SALON", estado = enero15 + ("walkin" to "true"), horas = noLlega).horasSinComprobar.value)
    }

    @Test
    fun `c4dc D1 - al editar sólo lo dice de la persona nueva y si la lista sabe quién está libre a esa hora`() = runTest(dispatcher) {
        var lista = listOf(hora(10, "beto"))
        val repo = repoConMesas { Result.success(emptySet()) }
        coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar.copy(assignedStaffId = "lupe"))
        val vm = vmDelGiro("SALON", repo, estado = mapOf("editingId" to "r1"), horas = { Result.success(lista) })
        // La propia cita tiene ocupada a quien ya la atiende: no es un choque.
        assertNull(vm.avisoDeHora.value)
        vm.selectStaff(persona("ana")); advanceUntilIdle()
        assertEquals("ana no está libre a las 10:00.", vm.avisoDeHora.value)
        // La lista se pide sin la persona ni el servicio: con ellos, la propia cita quitaría su hora.
        coVerify { repo.availableSlots(java.time.LocalDate.of(2026, 11, 20), 60, any(), null, null, false, null) }
        vm.selectStaff(persona("beto")); advanceUntilIdle()
        assertNull(vm.avisoDeHora.value)
        lista = emptyList()
        vm.selectStaff(persona("ana")); advanceUntilIdle()
        assertNull("si la hora no viene, no se sabe", vm.avisoDeHora.value)
        lista = listOf(hora(10).copy(personalLibre = null))
        vm.selectStaff(persona("ana")); advanceUntilIdle()
        assertNull("un SERVIDOR que no dice quién está libre", vm.avisoDeHora.value)
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.failure(java.net.UnknownHostException())
        vm.selectStaff(persona("ana")); advanceUntilIdle()
        assertEquals("No pudimos comprobar los horarios. Al guardar se revisa si la hora está libre.", vm.horasSinComprobar.value)
        vm.selectStaff(persona("lupe")); advanceUntilIdle()
        assertNull("con quien ya la atiende no hay nada que comprobar", vm.horasSinComprobar.value)
    }

    // MARK: - hz:b0318b41:D1: una mesa se reserva sin elegir servicio

    private fun TestScope.vmDelGiro(
        giro: String,
        repo: ReservationRepository = repoConMesas { Result.success(emptySet()) },
        estado: Map<String, String> = emptyMap(),
        mesas: List<com.avoqado.pos.tables.data.Table>? = listOf(com.avoqado.pos.tables.data.Table("m1", "1", 4)),
        catalogo: List<Product> = emptyList(),
        ajustes: Result<ReservationSettingsContract> =
            Result.success(ReservationSettingsContract(scheduling = ReservationSchedulingContract(defaultDurationMin = 90))),
        repoDeMesas: TablesRepository = mockk(relaxed = true),
        repoDeClientes: CustomersRepository = mockk(relaxed = true),
        clientes: Result<List<com.avoqado.pos.customers.data.model.Customer>> = Result.success(emptyList()),
        horas: (persona: String?) -> Result<List<com.avoqado.pos.reservations.data.ReservationTimeSlot>> = { Result.success(emptyList()) },
        llegaElCatalogo: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        lleganLosAjustes: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        catalogoVivo: MutableStateFlow<List<Product>> = MutableStateFlow(catalogo),
        permisos: List<String> = emptyList(),
    ): CreateReservationViewModel {
        val almacen: SecureStorage = mockk(relaxed = true)
        every { almacen.venuePermissions } returns permisos
        every { almacen.venueType } returns giro
        every { almacen.venueTimezone } returns "America/Mexico_City"
        val productos: ProductsRepository = mockk(relaxed = true)
        every { productos.products } returns catalogoVivo
        every { productos.getProduct(any()) } answers { catalogoVivo.value.find { it.id == firstArg<String>() } } // uno relajado inventaba un producto vacío
        coEvery { productos.fetchProducts(any()) } coAnswers { llegaElCatalogo.await() }
        coEvery { repoDeClientes.fetchCustomers() } returns clientes
        coEvery { repoDeMesas.fetchTables() } returns (mesas?.let { Result.success(it) } ?: Result.failure(Exception("sin red")))
        val staff: StaffRepository = mockk(relaxed = true)
        coEvery { staff.getActiveStaff() } returns Result.success(emptyList())
        // `runCatching`: MockK no envuelve un `Result` ya hecho cuando la respuesta es suspendida.
        coEvery { repo.reservationSettings() } coAnswers { runCatching { lleganLosAjustes.await(); ajustes.getOrThrow() } }
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } answers { horas(arg(4)) }
        return CreateReservationViewModel(repo, repoDeClientes, productos, repoDeMesas, staff, mockk(relaxed = true), almacen, SavedStateHandle(estado))
            .also { advanceUntilIdle() }
    }

    @Test
    fun `D1 - en un restaurante el servicio es opcional y la mesa se aparta lo que dicen los Ajustes`() = runTest(dispatcher) {
        val vm = vmDelGiro("RESTAURANT")
        assertEquals(true, vm.servicioOpcional.value)
        assertEquals(90, vm.draft.value.durationMinutes)

        vm.selectProduct(Product(id = "p1", name = "Cena maridaje", type = "SERVICE", duration = 180))
        assertEquals(180, vm.draft.value.durationMinutes)
        vm.selectProduct(null)
        assertEquals(listOf(null, null, null, 90), vm.draft.value.run { listOf(productId, productName, productType, durationMinutes) })
    }

    @Test
    fun `D1 - fuera de los giros que reservan mesa sigue obligatorio, también en «Otro» con mesas`() = runTest(dispatcher) {
        for (giro in listOf("SALON", "OTHER")) assertEquals(giro, false, vmDelGiro(giro).servicioOpcional.value)
    }

    @Test
    fun `D1 - sin haber leído los Ajustes no se aparta la mesa con otra duración`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val pedidos = mutableListOf<Int>()
        coEvery { repo.createReservation(any(), any()) } answers {
            pedidos += firstArg<com.avoqado.pos.reservations.data.model.CreateReservationRequest>().duration
            Result.success(reservaParaEditar)
        }
        val vm = vmDelGiro("RESTAURANT", repo, estado = viernes, ajustes = Result.failure(java.net.SocketTimeoutException()))
        vm.update { it.copy(customerId = "c1") }
        vm.submit(); advanceUntilIdle()
        assertEquals(emptyList<Int>(), pedidos)
        assertEquals(true, vm.result.value?.isFailure)
        assertEquals(false, vm.isSubmitting.value)

        coEvery { repo.reservationSettings() } returns
            Result.success(ReservationSettingsContract(scheduling = ReservationSchedulingContract(defaultDurationMin = 120)))
        vm.submit(); advanceUntilIdle()
        assertEquals(listOf(120), pedidos)
    }

    // MARK: - hz:0e9fdf20:D23: «Pedir anticipo» al crear

    private fun TestScope.vmConAnticipo(
        repo: ReservationRepository, seOfrece: Boolean = true, precio: Double = 350.0, permisos: List<String> = listOf("reservations:*"),
        estado: Map<String, String> = viernes,
    ): CreateReservationViewModel {
        val corte = Product(id = "p1", name = "Corte", type = "SERVICE", duration = 60, priceValue = precio)
        val vm = vmDelGiro(
            "SALON", repo, estado = estado, catalogo = listOf(corte), permisos = permisos,
            ajustes = Result.success(ReservationSettingsContract(depositRequestsOffered = seOfrece)),
        )
        vm.selectProduct(corte)
        vm.update { it.copy(customerId = "c1") }
        advanceUntilIdle()
        return vm
    }

    @Test
    fun `D23 - el interruptor sale solo si se ofrece, con un servicio con precio y con permiso`() = runTest(dispatcher) {
        fun repo() = repoConMesas { Result.success(emptySet()) }
        assertEquals(true, vmConAnticipo(repo()).ofreceAnticipo.value)
        assertEquals(false, vmConAnticipo(repo(), seOfrece = false).ofreceAnticipo.value)
        assertEquals(false, vmConAnticipo(repo(), precio = 0.0).ofreceAnticipo.value)
        assertEquals(false, vmConAnticipo(repo(), permisos = listOf("reservations:create")).ofreceAnticipo.value)
        assertEquals(false, vmConAnticipo(repo()).also { it.update { d -> d.copy(productId = null) }; advanceUntilIdle() }.ofreceAnticipo.value)
    }

    @Test
    fun `D23 - creada con el interruptor abre su ficha para pedirlo, y sin el, nada`() = runTest(dispatcher) {
        for (prendido in listOf(true, false)) {
            val repo = repoConMesas { Result.success(emptySet()) }
            coEvery { repo.createReservation(any(), any()) } returns Result.success(reservaParaEditar)
            val vm = vmConAnticipo(repo)
            vm.ponerPedirAnticipo(prendido)
            assertNull("todavía no se crea", vm.fichaParaPedirAnticipo())
            vm.submit(); advanceUntilIdle()
            assertEquals("r1".takeIf { prendido }, vm.fichaParaPedirAnticipo())
            io.mockk.verify(exactly = if (prendido) 1 else 0) { repo.pedirAnticipoAlAbrir("r1") }
        }
    }

    @Test
    fun `D23 - si la cita no se creo, o no se sabe, no se abre ninguna ficha`() = runTest(dispatcher) {
        for (falla in listOf(ReservationApiException(409, "Ocupado"), ReservationRepository.UnknownOutcomeException("no sabemos"))) {
            val repo = repoConMesas { Result.success(emptySet()) }
            coEvery { repo.createReservation(any(), any()) } returns Result.failure(falla)
            val vm = vmConAnticipo(repo)
            vm.ponerPedirAnticipo(true)
            vm.submit(); advanceUntilIdle()
            assertNull(vm.fichaParaPedirAnticipo())
        }
    }

    // MARK: - hz:c4dc4b15:D3: un servicio sin duración propia dura lo que dicen los Ajustes

    private val sinDuracion = Product(id = "p1", name = "Corte", type = "APPOINTMENTS_SERVICE")
    private fun ajustesDe(minutos: Int, cupo: String? = null) =
        Result.success(ReservationSettingsContract(scheduling = ReservationSchedulingContract(capacityMode = cupo, defaultDurationMin = minutos)))
    private fun ReservationRepository.anotaLoQueSeGuarda() = mutableListOf<Int>().also { pedidos ->
        coEvery { createReservation(any(), any()) } answers {
            pedidos += firstArg<com.avoqado.pos.reservations.data.model.CreateReservationRequest>().duration
            Result.success(reservaParaEditar)
        }
    }

    @Test
    fun `c4dc D3 - un servicio sin duración dura lo de los Ajustes en la consulta y en lo que se guarda, también sin cita y desde la espera`() = runTest(dispatcher) {
        for (camino in listOf(emptyMap(), mapOf("walkin" to "true"), mapOf("promoteWaitlistId" to "w1", "prefillGuestName" to "Ana"))) {
            val repo = repoConMesas { Result.success(emptySet()) }
            val guardado = repo.anotaLoQueSeGuarda()
            val vm = vmDelGiro("SALON", repo, estado = enero15 + camino, ajustes = ajustesDe(90))
            vm.selectProduct(sinDuracion); advanceUntilIdle()
            assertEquals(90, vm.draft.value.durationMinutes)
            coVerify { repo.availableSlots(any(), 90, any(), "p1", any(), any(), any()) }
            vm.update { it.copy(customerId = "c1") }
            vm.submit(); advanceUntilIdle()
            assertEquals("$camino", listOf(90), guardado)
        }
    }

    @Test
    fun `c4dc D3 - si los Ajustes llegan después de elegir el servicio, no se quedan los 60`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val llegan = CompletableDeferred<Unit>()
        val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = ajustesDe(90), lleganLosAjustes = llegan)
        vm.selectProduct(sinDuracion); advanceUntilIdle()
        assertNull("todavía no se sabe: no se inventa un número", vm.draft.value.durationMinutes)
        coVerify(exactly = 0) { repo.availableSlots(any(), 60, any(), any(), any(), any(), any()) }
        llegan.complete(Unit); advanceUntilIdle()
        assertEquals(90, vm.draft.value.durationMinutes)
        coVerify { repo.availableSlots(any(), 90, any(), "p1", any(), any(), any()) }
    }

    /** Como Square: lo que se eligió se queda, aunque su lista de servicios ya diga otra cosa (docs/audit/2026-12-27-duracion-de-ajustes). */
    @Test
    fun `c4dc D3 - la duración se queda como se eligió aunque cambie el catálogo, y volver a elegir el servicio toma la nueva`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val de60 = sinDuracion.copy(duration = 60)
        val catalogo = MutableStateFlow(listOf(de60))
        val llega = CompletableDeferred<Unit>()
        val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = ajustesDe(90), catalogoVivo = catalogo, llegaElCatalogo = llega)
        vm.update { it.copy(customerId = "c1") }
        vm.selectProduct(de60); advanceUntilIdle()
        catalogo.value = listOf(sinDuracion); llega.complete(Unit); advanceUntilIdle()
        assertEquals(60, vm.draft.value.durationMinutes)
        vm.selectProduct(sinDuracion); advanceUntilIdle()
        assertEquals(90, vm.draft.value.durationMinutes)
        coVerify { repo.availableSlots(any(), 90, any(), "p1", any(), any(), any()) }
    }

    @Test
    fun `c4dc D3 - lo que cambia mientras se guarda no mueve el formulario, diga lo que diga el SERVIDOR`() = runTest(dispatcher) {
        val enDuda = Result.failure<com.avoqado.pos.reservations.data.model.Reservation>(
            ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_CREO),
        )
        for (respuesta in listOf(Result.success(reservaParaEditar), Result.failure(ReservationApiException(409, "Ocupado")), enDuda)) {
            val repo = repoConMesas { Result.success(emptySet()) }
            val de60 = sinDuracion.copy(duration = 60)
            val catalogo = MutableStateFlow(listOf(de60))
            val llega = CompletableDeferred<Unit>()
            val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = ajustesDe(90), catalogoVivo = catalogo, llegaElCatalogo = llega)
            val contesta = CompletableDeferred<Unit>()
            val pedidos = mutableListOf<Int>()
            coEvery { repo.createReservation(any(), any()) } coAnswers {
                pedidos += firstArg<com.avoqado.pos.reservations.data.model.CreateReservationRequest>().duration
                contesta.await()
                runCatching { respuesta.getOrThrow() }
            }
            vm.update { it.copy(customerId = "c1") }
            vm.selectProduct(de60); advanceUntilIdle()
            vm.submit(); advanceUntilIdle()
            catalogo.value = listOf(sinDuracion); llega.complete(Unit); advanceUntilIdle()
            contesta.complete(Unit); advanceUntilIdle()
            assertEquals("$respuesta", 60, vm.draft.value.durationMinutes)
            vm.submit(); advanceUntilIdle()
            assertEquals("$respuesta: el reintento lleva los mismos datos", listOf(60, 60), pedidos)
        }
    }

    @Test
    fun `c4dc D3 - si al tocar «Crear» no se sabían los minutos, cuenta la duración propia que llegó antes que los Ajustes`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val guardado = repo.anotaLoQueSeGuarda()
        val catalogo = MutableStateFlow(listOf(sinDuracion))
        val llegan = CompletableDeferred<Unit>()
        val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = ajustesDe(90), catalogoVivo = catalogo, lleganLosAjustes = llegan)
        vm.update { it.copy(customerId = "c1") }
        vm.selectProduct(sinDuracion); vm.submit(); testScheduler.runCurrent()
        catalogo.value = listOf(sinDuracion.copy(duration = 45)); testScheduler.runCurrent()
        llegan.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(45), guardado)
        assertEquals("se guarda lo que se ve", 45, vm.draft.value.durationMinutes)

        // Y si los Ajustes no contestan, ya no hacen falta.
        val otro = MutableStateFlow(listOf(sinDuracion))
        val sinAjustes = Result.failure<ReservationSettingsContract>(ReservationApiException(500, ""))
        val vm2 = vmDelGiro("SALON", repo, estado = enero15, ajustes = sinAjustes, catalogoVivo = otro)
        vm2.update { it.copy(customerId = "c1") }
        vm2.selectProduct(sinDuracion); advanceUntilIdle()
        otro.value = listOf(sinDuracion.copy(duration = 45)); advanceUntilIdle()
        assertEquals(45, vm2.draft.value.durationMinutes)
        coVerify { repo.availableSlots(any(), 45, any(), "p1", any(), any(), any()) }
        vm2.submit(); advanceUntilIdle()
        assertEquals(listOf(45, 45), guardado)

        // Y si llega mientras «Crear» vuelve a preguntar unos Ajustes que no contestan.
        val tercero = MutableStateFlow(listOf(sinDuracion))
        val noLlegan = CompletableDeferred<Unit>()
        val vm3 = vmDelGiro("SALON", repo, estado = enero15, ajustes = sinAjustes, catalogoVivo = tercero, lleganLosAjustes = noLlegan)
        vm3.update { it.copy(customerId = "c1") }
        vm3.selectProduct(sinDuracion); vm3.submit(); testScheduler.runCurrent()
        tercero.value = listOf(sinDuracion.copy(duration = 45)); testScheduler.runCurrent()
        noLlegan.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(45, 45, 45), guardado)
    }

    private fun TestScope.alQueRechazan(correcta: Int, repo: ReservationRepository, servicio: Product, llegan: CompletableDeferred<Unit> = CompletableDeferred(Unit), cupo: String = "per_staff"): CreateReservationViewModel {
        coEvery { repo.productStaff(any()) } returns Result.success(
            ProductStaffContract("p1", listOf("sv1"), listOf(ProductStaffMemberContract("sv1", "ana")), explicit = true),
        )
        val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = ajustesDe(90, cupo), catalogo = listOf(servicio), lleganLosAjustes = llegan)
        coEvery { repo.createReservation(any(), any()) } returns Result.failure(
            ReservationApiException(409, "La duración del servicio cambió.", code = "APPOINTMENT_WINDOW_CHANGED", duracionCorrecta = correcta),
        )
        vm.update { it.copy(customerId = "c1") }
        vm.selectProduct(servicio); advanceUntilIdle()
        vm.selectTime(java.time.LocalTime.of(12, 0))
        return vm
    }

    @Test
    fun `c4dc D3 - los minutos del rechazo son de esa cita, no de los demás servicios`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val vm = alQueRechazan(120, repo, sinDuracion)
        vm.submit(); advanceUntilIdle()
        assertEquals(120, vm.draft.value.durationMinutes)
        assertEquals("los Ajustes siguen en 90", 90, vm.minutosDeLosAjustes.value)
        vm.selectProduct(sinDuracion.copy(id = "p2", name = "Tinte"))
        assertEquals(90, vm.draft.value.durationMinutes)

        // Y al revés: el catálogo viejo todavía dice 60 propios, pero ya hereda los 90.
        val conCatalogoViejo = alQueRechazan(90, repoConMesas { Result.success(emptySet()) }, sinDuracion.copy(duration = 60))
        conCatalogoViejo.submit(); advanceUntilIdle()
        assertEquals(90, conCatalogoViejo.draft.value.durationMinutes)
    }

    @Test
    fun `c4dc D3 - tras el rechazo la lista toma los Ajustes de hoy sin mover lo que dijo el SERVIDOR`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val vm = alQueRechazan(120, repo, sinDuracion)
        coEvery { repo.reservationSettings() } returns ajustesDe(120, "per_staff")
        vm.submit(); advanceUntilIdle()
        assertEquals(listOf(120, 120), listOf(vm.draft.value.durationMinutes, vm.minutosDeLosAjustes.value))
    }

    @Test
    fun `c4dc D3 - tras el rechazo la lista no enseña los Ajustes viejos mientras relee, y lo que se elija ahí espera los de hoy`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val vm = alQueRechazan(120, repo, sinDuracion)
        val relee = CompletableDeferred<Unit>()
        coEvery { repo.reservationSettings() } coAnswers { runCatching { relee.await(); ajustesDe(120, "per_staff").getOrThrow() } }
        vm.submit(); advanceUntilIdle()
        assertNull(vm.minutosDeLosAjustes.value)
        vm.selectProduct(sinDuracion.copy(id = "p2", name = "Tinte")); advanceUntilIdle()
        assertNull(vm.draft.value.durationMinutes)
        relee.complete(Unit); advanceUntilIdle()
        assertEquals(120, vm.draft.value.durationMinutes)
    }

    @Test
    fun `c4dc D3 - tras el rechazo no se puede tocar nada hasta releer, y a los 5 s se suelta aunque no contesten`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val vm = alQueRechazan(120, repo, sinDuracion)
        val relee = CompletableDeferred<Unit>()
        coEvery { repo.reservationSettings() } coAnswers { runCatching { relee.await(); ajustesDe(120, "per_staff").getOrThrow() } }
        vm.submit(); testScheduler.runCurrent()
        assertEquals("sigue «Guardando…»: con la lista a medias no se elige", listOf(true, null), listOf(vm.isSubmitting.value, vm.result.value))
        testScheduler.advanceTimeBy(5_001)
        assertEquals(listOf(false, true), listOf(vm.isSubmitting.value, vm.result.value?.isFailure))
    }

    @Test
    fun `c4dc D3 - unos Ajustes pedidos antes del rechazo ya no cuentan`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val losDeAntes = CompletableDeferred<Unit>()
        val vm = alQueRechazan(90, repo, sinDuracion.copy(duration = 60), losDeAntes, cupo = "pacing")
        coEvery { repo.reservationSettings() } returns Result.failure<ReservationSettingsContract>(ReservationApiException(500, ""))
        vm.submit(); advanceUntilIdle()
        losDeAntes.complete(Unit); advanceUntilIdle()
        val guardado = repo.anotaLoQueSeGuarda()
        vm.submit(); advanceUntilIdle()
        assertEquals("sigue pidiendo la hora", emptyList<Int>(), guardado)
        vm.selectTime(java.time.LocalTime.of(13, 0)); vm.submit(); advanceUntilIdle()
        assertEquals(listOf(90), guardado)
    }

    @Test
    fun `c4dc D3 - la hora se vuelve a pedir aunque la tableta todavía crea que el servicio es de otro tipo`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val vm = alQueRechazan(90, repo, sinDuracion.copy(type = "SERVICE", duration = 60))
        vm.submit(); advanceUntilIdle()
        val guardado = repo.anotaLoQueSeGuarda()
        vm.submit(); advanceUntilIdle()
        assertEquals("el aviso la acaba de pedir", emptyList<Int>(), guardado)
        vm.selectTime(java.time.LocalTime.of(13, 0)); vm.submit(); advanceUntilIdle()
        assertEquals(listOf(90), guardado)
    }

    @Test
    fun `c4dc D3 - un rechazo no hace que se descarten los Ajustes que venían en camino`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val llegan = CompletableDeferred<Unit>()
        val vm = alQueRechazan(90, repo, sinDuracion.copy(duration = 60), llegan)
        vm.submit(); advanceUntilIdle()
        assertEquals(90, vm.draft.value.durationMinutes)
        val guardado = repo.anotaLoQueSeGuarda()
        vm.submit(); advanceUntilIdle()
        assertEquals("pide volver a elegir la hora aunque los Ajustes no hayan llegado", emptyList<Int>(), guardado)
        llegan.complete(Unit); advanceUntilIdle()
        assertEquals("la agenda por personal llega aunque sea después", true, vm.staffAware.value)
        assertEquals(true, vm.requiresSlotReselection.value)
    }

    @Test
    fun `c4dc D3 - la duración propia manda, y una clase sin duración sigue en 60 como en el panel`() = runTest(dispatcher) {
        val vm = vmDelGiro("SALON", estado = enero15, ajustes = ajustesDe(90))
        vm.selectProduct(sinDuracion.copy(duration = 30))
        assertEquals(30, vm.draft.value.durationMinutes)
        vm.selectProduct(sinDuracion.copy(type = "CLASS"))
        assertEquals(60, vm.draft.value.durationMinutes)
    }

    @Test
    fun `c4dc D3 - sin los Ajustes no se guarda un servicio sin duración, y uno con duración sí`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val guardado = repo.anotaLoQueSeGuarda()
        val noContesta = Result.failure<ReservationSettingsContract>(ReservationApiException(500, ""))
        val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = noContesta)
        vm.update { it.copy(customerId = "c1") }
        vm.selectProduct(sinDuracion); vm.submit(); advanceUntilIdle()
        assertEquals(emptyList<Int>(), guardado)
        assertEquals("No pudimos ver cuánto tiempo apartar. Toca «Crear» otra vez.", vm.result.value?.exceptionOrNull()?.message)
        assertEquals(false, vm.isSubmitting.value)

        coEvery { repo.reservationSettings() } returns ajustesDe(90)
        vm.submit(); advanceUntilIdle()
        assertEquals(listOf(90), guardado)

        val otro = vmDelGiro("SALON", repo, estado = enero15, ajustes = noContesta)
        otro.update { it.copy(customerId = "c1") }
        otro.selectProduct(sinDuracion.copy(duration = 45)); otro.submit(); advanceUntilIdle()
        assertEquals(listOf(90, 45), guardado)
    }

    @Test
    fun `c4dc D3 - por personal, el rechazo ya dice cuánto dura y el siguiente intento lleva eso, aunque los Ajustes no contesten`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        coEvery { repo.productStaff(any()) } returns Result.success(
            ProductStaffContract("p1", listOf("sv1"), listOf(ProductStaffMemberContract("sv1", "ana")), explicit = true),
        )
        val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = ajustesDe(90, "per_staff"), catalogo = listOf(sinDuracion))
        coEvery { repo.createReservation(any(), any()) } returns Result.failure(
            ReservationApiException(409, "La duración del servicio cambió.", code = "APPOINTMENT_WINDOW_CHANGED", duracionCorrecta = 120),
        )
        coEvery { repo.reservationSettings() } returns Result.failure<ReservationSettingsContract>(ReservationApiException(500, ""))
        vm.update { it.copy(customerId = "c1") }
        vm.selectProduct(sinDuracion); advanceUntilIdle()
        vm.selectTime(java.time.LocalTime.of(12, 0))
        vm.submit(); advanceUntilIdle()
        assertEquals(120, vm.draft.value.durationMinutes)
        assertEquals(true, vm.requiresSlotReselection.value)

        val guardado = repo.anotaLoQueSeGuarda()
        vm.selectTime(java.time.LocalTime.of(13, 0))
        vm.submit(); advanceUntilIdle()
        assertEquals(listOf(120), guardado)
    }

    @Test
    fun `c4dc D3 - una lectura vieja de los Ajustes que llega tarde no pisa la nueva`() = runTest(dispatcher) {
        val repo = repoConMesas { Result.success(emptySet()) }
        val llegaLaVieja = CompletableDeferred<Unit>()
        val vm = vmDelGiro("SALON", repo, estado = enero15, ajustes = ajustesDe(90), lleganLosAjustes = llegaLaVieja)
        coEvery { repo.reservationSettings() } returns ajustesDe(60)
        coEvery { repo.createReservation(any(), any()) } returns Result.failure(ReservationApiException(409, "Ocupado"))
        vm.update { it.copy(customerId = "c1") }
        vm.selectProduct(sinDuracion); vm.submit(); advanceUntilIdle()
        assertEquals(60, vm.draft.value.durationMinutes)
        llegaLaVieja.complete(Unit); advanceUntilIdle()
        assertEquals(60, vm.draft.value.durationMinutes)
        assertEquals("tampoco para el siguiente servicio", 60, vm.minutosDeLosAjustes.value)
        val guardado = repo.anotaLoQueSeGuarda()
        vm.submit(); advanceUntilIdle()
        assertEquals(listOf(60), guardado)
    }

    @Test
    fun `D1 - al editar no se exige si la reserva ya venía sin servicio, salvo el lugar de una clase`() = runTest(dispatcher) {
        fun repoCon(r: com.avoqado.pos.reservations.data.model.Reservation): ReservationRepository =
            repoConMesas { Result.success(emptySet()) }.also { coEvery { it.fetchOne("r1") } returns Result.success(r) }
        val editar = mapOf("editingId" to "r1")

        val mesa = vmDelGiro("SALON", repoCon(reservaParaEditar), editar)
        assertEquals(true, mesa.servicioOpcional.value)
        assertEquals("la duración es la de la reserva", 60, mesa.draft.value.durationMinutes)
        val lugar = repoCon(reservaParaEditar.copy(classSessionId = "k1"))
        assertEquals(false, vmDelGiro("RESTAURANT", lugar, editar).servicioOpcional.value)
        assertEquals("aunque no carguen las mesas", false, vmDelGiro("RESTAURANT", lugar, editar, mesas = null).servicioOpcional.value)
    }

    @Test
    fun `D1 - quien llega sin apartar se guarda con la palabra del giro, y quien viene de la espera trae su nombre`() = runTest(dispatcher) {
        val alLlegar = mapOf("walkin" to "true")
        assertEquals("Sin reserva", vmDelGiro("BAR", estado = alLlegar).draft.value.guestName)
        assertEquals("Sin cita", vmDelGiro("SALON", estado = alLlegar).draft.value.guestName)
        val deLaEspera = mapOf("promoteWaitlistId" to "w1", "prefillCustomerId" to "c1", "prefillGuestName" to "Ana Prueba")
        val d = vmDelGiro("BAR", estado = deLaEspera).draft.value
        assertEquals(listOf("Ana Prueba", false, null), listOf(d.customerName, d.isGuest, d.guestName))
    }
}
