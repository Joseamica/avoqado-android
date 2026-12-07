package com.avoqado.pos.reservations.presentation.create

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.WaitlistRepository
import com.avoqado.pos.reservations.data.model.CustomerLite
import com.avoqado.pos.reservations.data.model.ProductLite
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.tables.data.TablesRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * hz:ea4f509b:D6 (founder, 7-dic: «Editar/crear con internet») · «Editar reserva» y «Nueva reserva» sólo guardan con red. Sin red
 * el formulario lo dice y «Guardar» queda en gris; un corte a media petición se dice como «Sin confirmar» y lo escrito se queda.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EditarReservaSinRedTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository: ReservationRepository = mockk(relaxed = true)
    private val customers: CustomersRepository = mockk(relaxed = true)
    private val products: ProductsRepository = mockk(relaxed = true)
    private val tables: TablesRepository = mockk(relaxed = true)
    private val staff: StaffRepository = mockk(relaxed = true)
    private val secureStorage: SecureStorage = mockk(relaxed = true)
    private val red = MutableStateFlow(true)
    private val servidor = MutableStateFlow(true)
    private val connectivity: ConnectivityMonitor = mockk {
        every { isConnected } returns red
        every { isServerReachable } returns servidor
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { products.products } returns MutableStateFlow(emptyList())
        every { products.getProduct(any()) } returns null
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

    private fun editar() = CreateReservationViewModel(
        repository, customers, products, tables, staff, mockk<WaitlistRepository>(relaxed = true), secureStorage, connectivity,
        SavedStateHandle(mapOf("editingId" to "r1")),
    )

    private fun crear() = CreateReservationViewModel(
        repository, customers, products, tables, staff, mockk<WaitlistRepository>(relaxed = true), secureStorage, connectivity,
        SavedStateHandle(mapOf("walkin" to "true")),
    )

    @Test
    fun `P1 sin red editar no lee ni deja guardar y lo dice`() = runTest(dispatcher) {
        red.value = false

        val viewModel = editar()
        advanceUntilIdle()

        assertTrue(viewModel.sinRed.value)
        assertFalse(viewModel.cargada.value)
        viewModel.submit()
        advanceUntilIdle()
        coVerify(exactly = 0) { repository.fetchOne(any(), any(), any()) }
        coVerify(exactly = 0) { repository.updateReservation(any(), any()) }
    }

    @Test
    fun `P1 al volver la red se lee la reserva y ya se puede guardar`() = runTest(dispatcher) {
        red.value = false
        coEvery { repository.fetchOne("r1") } returns Result.success(reserva(partySize = 2, notes = "Ventana"))
        val viewModel = editar()
        advanceUntilIdle()

        red.value = true
        advanceUntilIdle()

        assertFalse(viewModel.sinRed.value)
        assertTrue(viewModel.cargada.value)
        assertEquals(2, viewModel.draft.value.partySize)
        assertEquals("Ventana", viewModel.draft.value.internalNotes)
    }

    @Test
    fun `P1 cuando vuelve solo el SERVIDOR tambien se vuelve a leer`() = runTest(dispatcher) {
        servidor.value = false
        coEvery { repository.fetchOne("r1") } returns Result.success(reserva(partySize = 2, notes = "Ventana"))
        val viewModel = editar()
        advanceUntilIdle()
        assertFalse(viewModel.cargada.value)

        servidor.value = true
        advanceUntilIdle()

        assertTrue(viewModel.cargada.value)
    }

    @Test
    fun `P2 si el SERVIDOR contesta con error al leer lo dice y no deja guardar`() = runTest(dispatcher) {
        coEvery { repository.fetchOne("r1") } returns Result.failure(ReservationApiException(500, "Error interno"))

        val viewModel = editar()
        advanceUntilIdle()

        assertFalse(viewModel.cargada.value)
        assertTrue(viewModel.errorDeCarga.value != null)
        viewModel.submit()
        advanceUntilIdle()
        coVerify(exactly = 0) { repository.updateReservation(any(), any()) }
    }

    @Test
    fun `P1 con red editar guarda como siempre`() = runTest(dispatcher) {
        coEvery { repository.fetchOne("r1") } returns Result.success(reserva(partySize = 2, notes = "Ventana"))
        coEvery { repository.updateReservation("r1", any()) } returns Result.success(reserva(partySize = 3, notes = "Ventana"))
        val viewModel = editar()
        advanceUntilIdle()

        viewModel.updatePartySize(3)
        viewModel.submit()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.updateReservation("r1", match { it.partySize == 3 && it.internalNotes == "Ventana" }) }
        assertTrue(viewModel.result.value?.isSuccess == true)
    }

    @Test
    fun `P1 si la red se cae al guardar la edicion se dice sin confirmar y lo escrito se queda`() = runTest(dispatcher) {
        coEvery { repository.fetchOne("r1") } returns Result.success(reserva(partySize = 2, notes = "Ventana"))
        coEvery { repository.updateReservation("r1", any()) } returns Result.failure(SocketTimeoutException("timeout"))
        val viewModel = editar()
        advanceUntilIdle()

        viewModel.updatePartySize(3)
        viewModel.submit()
        advanceUntilIdle()

        val aviso = viewModel.result.value?.exceptionOrNull() as CreateReservationViewModel.AvisoAlGuardar
        assertEquals("Sin confirmar", aviso.titulo)
        assertEquals(CreateReservationViewModel.EDICION_SIN_CONFIRMAR, aviso.message)
        assertEquals(3, viewModel.draft.value.partySize)
        assertFalse(viewModel.isSubmitting.value)
    }

    @Test
    fun `P1 si se pierde la respuesta de un alta no se repite sola y dice que revise el calendario`() = runTest(dispatcher) {
        coEvery { repository.createReservation(any()) } returns Result.failure(SocketTimeoutException("timeout"))
        val viewModel = crear()
        advanceUntilIdle()

        viewModel.submit()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.createReservation(any()) }
        val aviso = viewModel.result.value?.exceptionOrNull() as CreateReservationViewModel.AvisoAlGuardar
        assertEquals("Sin confirmar", aviso.titulo)
        assertEquals(CreateReservationViewModel.ALTA_SIN_CONFIRMAR, aviso.message)
    }

    @Test
    fun `P1 sin red crear no se guarda y lo dice con su titulo`() = runTest(dispatcher) {
        coEvery { repository.createReservation(any()) } returns
            Result.failure(ReservationRepository.OfflineRequiredException(ReservationRepository.SIN_RED_EDITAR_O_CREAR))
        val viewModel = crear()
        advanceUntilIdle()

        viewModel.submit()
        advanceUntilIdle()

        val aviso = viewModel.result.value?.exceptionOrNull() as CreateReservationViewModel.AvisoAlGuardar
        assertEquals("Sin conexión", aviso.titulo)
        assertEquals(ReservationRepository.SIN_RED_EDITAR_O_CREAR, aviso.message)
    }

    @Test
    fun `P2 que crear diga sin red solo depende de la red`() {
        assertTrue(CreateReservationViewModel.avisoAlGuardar(SesionSinRenovar("sin red"), editando = false)!!.titulo == "Sin conexión")
        assertNull(CreateReservationViewModel.avisoAlGuardar(ReservationApiException(409, "Horario lleno"), editando = false))
        assertNull(CreateReservationViewModel.avisoAlGuardar(null, editando = true))
    }

    // MARK: - Codex r5 (founder, 7-dic: «Arreglar los raros»)

    @Test
    fun `P1 r5-3 si la lectura se corta con internet sale Reintentar y vuelve a leer`() = runTest(dispatcher) {
        // Llegaron los encabezados (el SERVIDOR quedó «alcanzable») y el cuerpo se quedó parado hasta el tiempo límite: la red
        // no cambia, así que nada volvía a leer y «Cargando la reserva…» se quedaba fijo.
        coEvery { repository.fetchOne("r1") } returnsMany listOf(
            Result.failure(SocketTimeoutException("timeout")),
            Result.success(reserva(partySize = 2, notes = "Ventana")),
        )
        val viewModel = editar()
        advanceUntilIdle()

        assertFalse(viewModel.cargada.value)
        assertEquals(CreateReservationViewModel.NO_SE_LEYO_LA_RESERVA, viewModel.errorDeCarga.value)

        viewModel.reintentarCarga()
        advanceUntilIdle()

        assertTrue(viewModel.cargada.value)
        assertNull(viewModel.errorDeCarga.value)
        assertEquals(2, viewModel.draft.value.partySize)
    }

    @Test
    fun `P1 r5-4 un 504 o 502 del intermediario se dice sin confirmar`() {
        val alta = CreateReservationViewModel.avisoAlGuardar(ReservationApiException(504, "Gateway Timeout"), editando = false)!!
        assertEquals("Sin confirmar", alta.titulo)
        assertEquals(CreateReservationViewModel.ALTA_SIN_CONFIRMAR, alta.message)
        assertEquals("Sin confirmar", CreateReservationViewModel.avisoAlGuardar(ReservationApiException(502, "Bad Gateway"), editando = true)!!.titulo)
        // Un 503 o un 500 dicen que no lo aceptó: «No se pudo guardar» con su texto, como hoy.
        assertNull(CreateReservationViewModel.avisoAlGuardar(ReservationApiException(503, "Service Unavailable"), editando = false))
    }

    @Test
    fun `P1 r5-4 si no se pudo resolver el nombre ni conectar no salio nada y se dice sin conexion`() {
        assertEquals("Sin conexión", CreateReservationViewModel.avisoAlGuardar(java.net.UnknownHostException("api"), editando = false)!!.titulo)
        assertEquals("Sin conexión", CreateReservationViewModel.avisoAlGuardar(java.net.ConnectException("refused"), editando = true)!!.titulo)
        // OkHttp ya había mandado un intento antes de fallar al reconectar: ése pudo llegar.
        val trasReintento = java.net.ConnectException("refused").apply { addSuppressed(java.net.SocketException("Connection reset")) }
        assertEquals("Sin confirmar", CreateReservationViewModel.avisoAlGuardar(trasReintento, editando = false)!!.titulo)
        assertEquals("Sin confirmar", CreateReservationViewModel.avisoAlGuardar(SocketTimeoutException("timeout"), editando = false)!!.titulo)
    }

    @Test
    fun `P1 r6-10 si el SERVIDOR contesta con error al leer, el ping que vuelve no relee solo y queda Reintentar`() = runTest(dispatcher) {
        // El 503 de la lectura apaga la bandera del SERVIDOR y el ping la prende ~10 s después aunque la ruta siga fallando: antes cada
        // vuelta borraba el error y volvía a leer, y «Reintentar» aparecía y desaparecía.
        coEvery { repository.fetchOne("r1") } returnsMany listOf(
            Result.failure(ReservationApiException(503, "Servicio no disponible")),
            Result.success(reserva(partySize = 2, notes = "Ventana")),
        )
        val viewModel = editar()
        advanceUntilIdle()

        servidor.value = false
        advanceUntilIdle()
        servidor.value = true
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.fetchOne("r1") }
        assertFalse(viewModel.cargada.value)
        assertTrue(viewModel.errorDeCarga.value != null)

        viewModel.reintentarCarga()
        advanceUntilIdle()

        assertTrue(viewModel.cargada.value)
    }

    @Test
    fun `P1 r6-9 una falla de certificado antes de mandar un alta se dice sin conexion`() {
        val aviso = CreateReservationViewModel.avisoAlGuardar(javax.net.ssl.SSLHandshakeException("Trust anchor not found"), editando = false)!!
        assertEquals("Sin conexión", aviso.titulo)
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
