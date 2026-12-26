package com.avoqado.pos.reservations.presentation.create

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.WaitlistRepository
import com.avoqado.pos.reservations.data.model.ProductStaffContract
import com.avoqado.pos.reservations.data.model.ProductStaffMemberContract
import com.avoqado.pos.reservations.data.model.ReservationSchedulingContract
import com.avoqado.pos.reservations.data.model.ReservationSettingsContract
import com.avoqado.pos.tables.data.TablesRepository
import com.avoqado.pos.reservations.domain.MesasLibres
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
        coEvery { repository.reservationSettings() } returns Result.failure(IllegalStateException("sin ajustes en la prueba"))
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
    fun `dos Guardar del mismo formulario llevan la misma llave, y la llave vive en el estado guardado`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        coEvery { repository.fetchOne("r1") } returns Result.success(reservaParaEditar)
        val llaves = mutableListOf<String>()
        coEvery { repository.updateReservation("r1", any(), capture(llaves)) } returnsMany listOf(
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO)),
            Result.success(reservaParaEditar),
        )
        val estado = SavedStateHandle(mapOf("editingId" to "r1"))
        val vm = vmEditando(repository, estado)
        advanceUntilIdle()

        vm.submit(); advanceUntilIdle()
        vm.submit(); advanceUntilIdle()

        assertEquals(2, llaves.size)
        assertEquals(llaves[0], llaves[1])
        assertEquals("sobrevive si Android cierra la app en segundo plano", llaves[0], estado.get<String>(CreateReservationViewModel.LLAVE_DEL_FORMULARIO))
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
    fun `Codex A4 9 - Editar con duda ensena la reserva como la tiene el SERVIDOR`() = runTest(dispatcher) {
        val repository: ReservationRepository = mockk(relaxed = true)
        coEvery { repository.fetchOne("r1") } returns Result.success(reservaParaEditar.copy(internalNotes = "lo que había"))
        val llaves = mutableListOf<String>()
        val releida = reservaParaEditar.copy(internalNotes = "lo que guardó otra persona")
        coEvery { repository.updateReservation("r1", any(), capture(llaves)) } returnsMany listOf(
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_GUARDO, releida)),
            Result.success(releida),
        )
        val vm = vmEditando(repository)
        advanceUntilIdle()
        vm.update { it.copy(internalNotes = "lo que escribí") }

        vm.submit(); advanceUntilIdle()

        assertEquals("lo que guardó otra persona", vm.draft.value.internalNotes)
        assertEquals(
            "Sin conexión: no sabemos si se guardó. Aquí ves la reserva como está guardada ahora.",
            vm.result.value?.exceptionOrNull()?.message,
        )
        // Lo que se toque ahora es otro cambio, sobre lo que tiene el SERVIDOR: otra llave.
        vm.submit(); advanceUntilIdle()
        org.junit.Assert.assertNotEquals(llaves[0], llaves[1])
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

    private fun hora(h: Int, vararg libres: String) =
        com.avoqado.pos.reservations.data.ReservationTimeSlot(java.time.LocalTime.of(h, 0), available = true, mesasLibres = libres.toSet())

    private fun TestScope.vmConHoras(repo: ReservationRepository): CreateReservationViewModel =
        vmEditando(repo, estado = SavedStateHandle(mapOf("date" to "2027-01-15", "time" to "20:00"))).also { advanceUntilIdle() }

    @Test
    fun `D27 - las mesas libres son las de la hora elegida, y cambian con ella`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        val vm = vmConHoras(repo)
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(listOf(hora(20, "m1"), hora(21, "m1", "m2")))
        vm.loadSlots(); advanceUntilIdle()

        assertEquals(MesasLibres.Son(setOf("m1")), vm.mesasLibres.value)
        vm.selectTime(java.time.LocalTime.of(21, 0)); advanceUntilIdle()
        assertEquals(MesasLibres.Son(setOf("m1", "m2")), vm.mesasLibres.value)
        vm.selectTime(java.time.LocalTime.of(23, 0)); advanceUntilIdle()
        assertEquals("una hora que el servidor no mandó no se adivina", MesasLibres.NoSeSabe, vm.mesasLibres.value)
    }

    @Test
    fun `D27 - sumar personas no las borra mientras vuelve a preguntar, y otro dia si`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        val vm = vmConHoras(repo)
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(listOf(hora(20, "m1")))
        vm.loadSlots(); advanceUntilIdle()
        val llega = CompletableDeferred<Unit>()
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } coAnswers { llega.await(); Result.success(listOf(hora(20, "m2"))) }

        vm.updatePartySize(4); runCurrent()
        assertEquals(MesasLibres.Son(setOf("m1")), vm.mesasLibres.value)
        vm.selectDate(java.time.LocalDate.of(2027, 1, 16)); runCurrent()
        assertEquals(MesasLibres.Revisando, vm.mesasLibres.value)
        llega.complete(Unit); advanceUntilIdle()
        assertEquals(MesasLibres.Son(setOf("m2")), vm.mesasLibres.value)
    }

    @Test
    fun `D27 - sin red no se sabe, aunque antes si se supiera`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        val vm = vmConHoras(repo)
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(listOf(hora(20, "m1")))
        vm.loadSlots(); advanceUntilIdle()
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.failure(java.net.UnknownHostException())
        vm.loadSlots(); advanceUntilIdle()
        assertEquals(MesasLibres.NoSeSabe, vm.mesasLibres.value)
    }

    @Test
    fun `D27 - al editar pregunta por el dia de la reserva sin contarla a ella, para que su mesa no salga ocupada`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        coEvery { repo.fetchOne("r1") } returns Result.success(reservaParaEditar)
        vmEditando(repo)
        advanceUntilIdle()
        coVerify { repo.availableSlots(java.time.LocalDate.of(2026, 11, 20), any(), any(), any(), any(), any(), "r1") }
    }

    /** El repositorio real se traga la cancelación y contesta `failure`: por eso el simulado va en `runCatching`. */
    @Test
    fun `D27 - una consulta reemplazada que termina despues no borra lo que ya se sabe`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        val vm = vmConHoras(repo)
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(listOf(hora(20, "m1")))
        vm.loadSlots(); advanceUntilIdle()
        val primera = CompletableDeferred<Unit>()
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            runCatching { primera.await(); listOf(hora(20, "m1")) }
        }
        vm.updatePartySize(2); runCurrent()
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(listOf(hora(20, "m2")))
        vm.updatePartySize(3); advanceUntilIdle()
        assertEquals(MesasLibres.Son(setOf("m2")), vm.mesasLibres.value)
    }

    @Test
    fun `D27 - la hora llena o que ya paso dice sus mesas, pero no se ofrece`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        val vm = vmConHoras(repo)
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(listOf(hora(19, "m1"), hora(20, "m2").copy(available = false, reason = "FULL")))
        vm.loadSlots(); advanceUntilIdle()
        assertEquals(MesasLibres.Son(setOf("m2")), vm.mesasLibres.value)
        assertEquals(listOf(java.time.LocalTime.of(19, 0)), vm.availableSlots.value?.map { it.time })

        vm.selectDate(java.time.LocalDate.of(2020, 1, 15)); advanceUntilIdle()
        assertEquals(MesasLibres.Son(setOf("m2")), vm.mesasLibres.value)
        assertEquals(emptyList<Any>(), vm.availableSlots.value)
    }

    @Test
    fun `D27 - si no se sabe si se creo, su propia mesa no sale ocupada`() = runTest(dispatcher) {
        val repo: ReservationRepository = mockk(relaxed = true)
        val vm = vmConHoras(repo)
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(listOf(hora(20, "m2")))
        coEvery { repo.createReservation(any(), any()) } returns
            Result.failure(ReservationRepository.UnknownOutcomeException(ReservationRepository.SIN_SABER_SI_SE_CREO))
        vm.update { it.copy(customerId = "c1", tableId = "m1") }
        vm.submit(); advanceUntilIdle()
        assertEquals(MesasLibres.NoSeSabe, vm.mesasLibres.value)
        vm.loadSlots(); advanceUntilIdle()
        assertEquals("tampoco al volver a preguntar", MesasLibres.NoSeSabe, vm.mesasLibres.value)
    }

    // MARK: - hz:b0318b41:D1: una mesa se reserva sin elegir servicio

    private fun TestScope.vmDelGiro(
        giro: String,
        repo: ReservationRepository = mockk(relaxed = true),
        editando: Boolean = false,
        mesasQueCargan: Boolean = true,
        walkin: Boolean = false,
    ): CreateReservationViewModel {
        val almacen: SecureStorage = mockk(relaxed = true)
        every { almacen.venueType } returns giro
        every { almacen.venueTimezone } returns "America/Mexico_City"
        val productos: ProductsRepository = mockk(relaxed = true)
        every { productos.products } returns MutableStateFlow(emptyList())
        coEvery { productos.fetchProducts(any()) } returns Unit
        val clientes: CustomersRepository = mockk(relaxed = true)
        coEvery { clientes.fetchCustomers() } returns Result.success(emptyList())
        val mesas: TablesRepository = mockk(relaxed = true)
        coEvery { mesas.fetchTables() } returns
            if (mesasQueCargan) Result.success(listOf(com.avoqado.pos.tables.data.Table("m1", "1", 4))) else Result.failure(Exception("sin red"))
        val staff: StaffRepository = mockk(relaxed = true)
        coEvery { staff.getActiveStaff() } returns Result.success(emptyList())
        coEvery { repo.reservationSettings() } returns
            Result.success(ReservationSettingsContract(scheduling = ReservationSchedulingContract(defaultDurationMin = 90)))
        coEvery { repo.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(emptyList())
        val estado = when {
            editando -> SavedStateHandle(mapOf("editingId" to "r1"))
            walkin -> SavedStateHandle(mapOf("walkin" to "true"))
            else -> SavedStateHandle()
        }
        return CreateReservationViewModel(repo, clientes, productos, mesas, staff, mockk(relaxed = true), almacen, estado)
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
    fun `D1 - en una estética sigue obligatorio`() = runTest(dispatcher) {
        assertEquals(false, vmDelGiro("SALON").servicioOpcional.value)
    }

    @Test
    fun `D1 - al editar no se exige si la reserva ya venía sin servicio, salvo el lugar de una clase`() = runTest(dispatcher) {
        fun repoCon(r: com.avoqado.pos.reservations.data.model.Reservation): ReservationRepository =
            mockk<ReservationRepository>(relaxed = true).also { coEvery { it.fetchOne("r1") } returns Result.success(r) }

        val mesa = vmDelGiro("SALON", repoCon(reservaParaEditar), editando = true)
        assertEquals(true, mesa.servicioOpcional.value)
        assertEquals("la duración es la de la reserva", 60, mesa.draft.value.durationMinutes)
        val lugar = repoCon(reservaParaEditar.copy(classSessionId = "k1"))
        assertEquals(false, vmDelGiro("RESTAURANT", lugar, editando = true).servicioOpcional.value)
        assertEquals("aunque no carguen las mesas", false, vmDelGiro("RESTAURANT", lugar, editando = true, mesasQueCargan = false).servicioOpcional.value)
    }

    @Test
    fun `D1 - quien llega sin apartar se guarda con la palabra del giro`() = runTest(dispatcher) {
        assertEquals("Sin reserva", vmDelGiro("BAR", walkin = true).draft.value.guestName)
        assertEquals("Sin cita", vmDelGiro("SALON", walkin = true).draft.value.guestName)
    }
}
