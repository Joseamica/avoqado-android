package com.avoqado.pos.reservations.presentation.create

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.WaitlistRepository
import com.avoqado.pos.reservations.data.model.CustomerLite
import com.avoqado.pos.reservations.data.model.ProductLite
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.tables.data.TablesRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** hz:ea4f509b:D6 · Sin red, «Editar reserva» sale lleno con lo último que la app vio de esa reserva. */
@OptIn(ExperimentalCoroutinesApi::class)
class EditarReservaSinRedTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository: ReservationRepository = mockk(relaxed = true)
    private val customers: CustomersRepository = mockk(relaxed = true)
    private val products: ProductsRepository = mockk(relaxed = true)
    private val tables: TablesRepository = mockk(relaxed = true)
    private val staff: StaffRepository = mockk(relaxed = true)
    private val secureStorage: SecureStorage = mockk(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { products.products } returns MutableStateFlow(emptyList())
        every { products.getProduct(any()) } returns null // catálogo sin bajar: el formulario se queda con lo de la reserva
        every { secureStorage.venueTimezone } returns "America/Mexico_City"
        val sinRed = IOException("Unable to resolve host")
        coEvery { customers.fetchCustomers() } returns Result.failure(sinRed)
        coEvery { tables.fetchTables() } returns Result.failure(sinRed)
        coEvery { staff.getActiveStaff() } returns Result.failure(sinRed)
        coEvery { repository.reservationSettings() } returns Result.failure(sinRed)
        coEvery { repository.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.failure(sinRed)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = CreateReservationViewModel(
        repository, customers, products, tables, staff, mockk<WaitlistRepository>(relaxed = true), secureStorage,
        SavedStateHandle(mapOf("editingId" to "r1")),
    )

    @Test
    fun `P1 sin red el formulario de editar sale lleno con la copia del aparato`() = runTest(dispatcher) {
        every { repository.lastKnown("r1") } returns reserva(partySize = 2, notes = "Ventana")
        coEvery { repository.fetchOne("r1") } returns Result.failure(IOException("Unable to resolve host"))

        val viewModel = vm()
        advanceUntilIdle()

        val d = viewModel.draft.value
        assertTrue(viewModel.isEditing.value)
        assertEquals("cust-1", d.customerId)
        assertEquals("Ana López", d.customerName)
        assertEquals("prod-1", d.productId)
        assertEquals("Clase de prueba", d.productName)
        assertEquals(2, d.partySize)
        assertEquals("Ventana", d.internalNotes)
        assertTrue(d.canSubmit)
    }

    @Test
    fun `P1 con red la copia del servidor reemplaza a la del aparato si la gerente no toco nada`() = runTest(dispatcher) {
        every { repository.lastKnown("r1") } returns reserva(partySize = 2, notes = "Ventana")
        coEvery { repository.fetchOne("r1") } returns Result.success(reserva(partySize = 4, notes = "Pasillo"))

        val viewModel = vm()
        advanceUntilIdle()

        assertEquals(4, viewModel.draft.value.partySize)
        assertEquals("Pasillo", viewModel.draft.value.internalNotes)
    }

    @Test
    fun `P1 con red el formulario espera la lectura del SERVIDOR y no ofrece la copia vieja para guardar`() = runTest(dispatcher) {
        // Codex r2 #1: con la copia sembrada al instante, «Guardar» podía mandar la nota vieja mientras la lectura venía en
        // camino y pisarle a otra persona la que acababa de escribir. Con red, la copia no se usa.
        every { repository.lastKnown("r1") } returns reserva(partySize = 2, notes = "Ventana")
        coEvery { repository.fetchOne("r1") } coAnswers { delay(1_000); Result.success(reserva(partySize = 2, notes = "Pasillo")) }

        val viewModel = vm()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(null, viewModel.draft.value.internalNotes)
        assertFalse(viewModel.draft.value.canSubmit)

        advanceUntilIdle()
        assertEquals("Pasillo", viewModel.draft.value.internalNotes)
    }

    @Test
    fun `P1 si el SERVIDOR no contesta en 5 s sale la copia y la lectura tardia no pisa lo que la gerente cambio`() = runTest(dispatcher) {
        every { repository.lastKnown("r1") } returns reserva(partySize = 2, notes = "Ventana")
        coEvery { repository.fetchOne("r1") } coAnswers { delay(8_000); Result.success(reserva(partySize = 4, notes = "Pasillo")) }

        val viewModel = vm()
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(2, viewModel.draft.value.partySize)
        assertEquals("Ventana", viewModel.draft.value.internalNotes)

        viewModel.updatePartySize(3)
        advanceUntilIdle()
        assertEquals(3, viewModel.draft.value.partySize)
        assertEquals("Ventana", viewModel.draft.value.internalNotes)
    }

    @Test
    fun `P2 si el SERVIDOR tarda y la gerente no toco nada, la lectura tardia reemplaza la copia`() = runTest(dispatcher) {
        every { repository.lastKnown("r1") } returns reserva(partySize = 2, notes = "Ventana")
        coEvery { repository.fetchOne("r1") } coAnswers { delay(8_000); Result.success(reserva(partySize = 4, notes = "Pasillo")) }

        val viewModel = vm()
        advanceUntilIdle()

        assertEquals(4, viewModel.draft.value.partySize)
        assertEquals("Pasillo", viewModel.draft.value.internalNotes)
    }

    @Test
    fun `P2 sin copia en el aparato y con red se llena con la del servidor como antes`() = runTest(dispatcher) {
        every { repository.lastKnown("r1") } returns null
        coEvery { repository.fetchOne("r1") } returns Result.success(reserva(partySize = 4, notes = "Pasillo"))

        val viewModel = vm()
        advanceUntilIdle()

        assertEquals(4, viewModel.draft.value.partySize)
    }

    private fun reserva(partySize: Int, notes: String) = Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-12-07T16:00:00.000Z", endsAt = "2026-12-07T17:00:00.000Z", duration = 60,
        customerId = "cust-1", customer = CustomerLite("cust-1", "Ana", "López"),
        productId = "prod-1", product = ProductLite("prod-1", "Clase de prueba"),
        partySize = partySize, internalNotes = notes,
        createdAt = "2026-12-01T00:00:00.000Z", updatedAt = "2026-12-01T00:00:00.000Z",
    )
}
