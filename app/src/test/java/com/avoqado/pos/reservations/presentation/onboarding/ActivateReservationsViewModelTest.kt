package com.avoqado.pos.reservations.presentation.onboarding

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.settings.domain.CambioDeModo
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.ResultadoDelCambio
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActivateReservationsViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun storageWith(planTier: String?, planExempt: Boolean = false): SecureStorage {
        val storage: SecureStorage = mockk(relaxed = true)
        every { storage.planSnapshot } returns null
        every { storage.planTier } returns planTier
        every { storage.planExempt } returns planExempt
        return storage
    }

    /** Un PosModeManager que dice estar en [mode] y registra los switchMode. */
    private fun posModeIn(mode: com.avoqado.pos.settings.domain.PosMode): com.avoqado.pos.settings.domain.PosModeManager {
        val m: com.avoqado.pos.settings.domain.PosModeManager = mockk(relaxed = true)
        every { m.currentMode } returns MutableStateFlow(mode)
        return m
    }

    /** El candado del modo (Tanda B): por default cambia; cada prueba puede decirle que no. */
    private val cambio: CambioDeModo = mockk { coEvery { cambiar(any(), any()) } returns ResultadoDelCambio.Cambiado }

    /** El SERVIDOR lo guarda para todas las cajas; cada prueba puede decirle que no. */
    private val api: ReservationApi = mockk { coEvery { ponerCalendarioEnLasCajas() } returns Result.success(Unit) }

    // MARK: - hz:d3f49dab:D1 · es de la sucursal: primero el «sí» del SERVIDOR

    private fun activarCon(respuesta: Result<Unit>): Pair<SecureStorage, ActivateReservationsUiState> {
        val storage = storageWith(planTier = "PRO")
        coEvery { api.ponerCalendarioEnLasCajas() } returns respuesta
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeIn(PosMode.RETAIL), cambio, api)
        vm.activate()
        dispatcher.scheduler.advanceUntilIdle()
        return storage to vm.state.value
    }

    @Test
    fun `sin internet lo dice y no prende nada, y se puede volver a intentar`() = runTest(dispatcher) {
        val (storage, s) = activarCon(Result.failure(java.net.UnknownHostException("sin red")))
        assertFalse(s.didSucceed); assertFalse(s.isActivating)
        assertEquals(SIN_INTERNET_PARA_ACTIVAR, s.error)
        verify(exactly = 0) { storage.reservationsEnabled = any() }
        coVerify(exactly = 0) { cambio.cambiar(any(), any()) }
    }

    @Test
    fun `si no se supo la respuesta no dice que no hay internet`() = runTest(dispatcher) {
        val (storage, s) = activarCon(Result.failure(java.net.SocketTimeoutException("timeout")))
        assertEquals(NO_SE_SUPO_SI_SE_ACTIVO, s.error)
        verify(exactly = 0) { storage.reservationsEnabled = any() }
    }

    @Test
    fun `sin permiso lo dice en español y no prende nada`() = runTest(dispatcher) {
        val (storage, s) = activarCon(
            Result.failure(ReservationApiException(403, "Permission 'reservations:configure' required", required = "reservations:configure")),
        )
        assertFalse(s.didSucceed)
        assertEquals(SIN_PERMISO_PARA_ACTIVAR, s.error)
        verify(exactly = 0) { storage.reservationsEnabled = any() }
    }

    @Test
    fun `si cambiaron de sucursal mientras contestaba, no se le prende a la nueva`() = runTest(dispatcher) {
        val storage = storageWith(planTier = "PRO")
        var sucursal = "spa"
        every { storage.venueId } answers { sucursal }
        coEvery { api.ponerCalendarioEnLasCajas() } answers { sucursal = "tienda"; Result.success(Unit) }
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeIn(PosMode.RETAIL), cambio, api)
        vm.activate()
        advanceUntilIdle()
        verify(exactly = 0) { storage.reservationsEnabled = any() }
        coVerify(exactly = 0) { cambio.cambiar(any(), any()) }
    }

    @Test
    fun `activate desde Retail persiste el flag y mueve el dispositivo a Reservas`() = runTest(dispatcher) {
        val storage = storageWith(planTier = null) // fail-open: plan unknown
        val posModeManager = posModeIn(com.avoqado.pos.settings.domain.PosMode.RETAIL)
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeManager, cambio, api)

        vm.activate()
        advanceUntilIdle()

        val s = vm.state.value
        assertTrue(s.didSucceed)
        assertEquals(false, s.isActivating)
        verify { storage.reservationsEnabled = true }
        // Una estética que empieza a tomar citas sí quiere la agenda al frente, por el candado del modo y sin abrir el PIN.
        coVerify { cambio.cambiar(PosMode.RESERVATIONS, false) }
        verify(exactly = 0) { posModeManager.switchMode(any(), any()) } // el modo lo escribe el candado, nunca esta pantalla
    }

    @Test
    fun `P1 activar reservas sin el permiso del modo activa igual y no cambia el modo`() = runTest(dispatcher) {
        val storage = storageWith(planTier = "PRO")
        val posModeManager = posModeIn(PosMode.RETAIL)
        coEvery { cambio.cambiar(any(), any()) } returns ResultadoDelCambio.Aviso("sin permiso")
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeManager, cambio, api)

        vm.activate()
        advanceUntilIdle()

        assertTrue(vm.state.value.didSucceed)
        assertEquals(null, vm.state.value.error) // el aviso del modo no se le enseña aquí: las reservas sí quedaron
        verify { storage.reservationsEnabled = true }
        coVerify { cambio.cambiar(PosMode.RESERVATIONS, false) }
        verify(exactly = 0) { posModeManager.switchMode(any(), any()) }
    }

    @Test
    fun `activate NO saca del modo Restaurante — Mesas y Calendario conviven`() = runTest(dispatcher) {
        // 🔴 El bug: activar reservas movía SIEMPRE el dispositivo a modo
        // Reservas, y como Mesas sólo se pinta en modo RESTAURANT, el plano
        // desaparecía de la barra. Un restaurante perdía las mesas por tomar
        // citas. Medido en el iPad el 2026-08-04.
        val storage = storageWith(planTier = "PRO")
        val posModeManager = posModeIn(com.avoqado.pos.settings.domain.PosMode.RESTAURANT)
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeManager, cambio, api)

        vm.activate()
        advanceUntilIdle()

        assertTrue(vm.state.value.didSucceed)
        verify { storage.reservationsEnabled = true }      // el calendario SÍ se activa
        verify(exactly = 0) { posModeManager.switchMode(any(), any()) }  // …sin tocar el modo
        coVerify(exactly = 0) { cambio.cambiar(any(), any()) }
    }

    @Test
    fun `activate ignored after success`() = runTest(dispatcher) {
        val storage = storageWith(planTier = null)
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeIn(com.avoqado.pos.settings.domain.PosMode.RETAIL), cambio, api)

        vm.activate(); advanceUntilIdle()
        vm.activate(); advanceUntilIdle()

        // setter only called once for each prop
        verify(exactly = 1) { storage.reservationsEnabled = true }
    }

    // MARK: - Plan gating (RESERVATIONS, Pro)

    @Test
    fun `activate refuses on FREE plan and never flips local toggle`() = runTest(dispatcher) {
        val storage = storageWith(planTier = "FREE")
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeIn(com.avoqado.pos.settings.domain.PosMode.RETAIL), cambio, api)

        assertFalse(vm.hasReservationsFeature)

        vm.activate()
        advanceUntilIdle()

        val s = vm.state.value
        assertFalse(s.didSucceed)
        assertNotNull(s.error)
        verify(exactly = 0) { storage.reservationsEnabled = true }
        verify(exactly = 0) { storage.reservationsEnabled = true }
    }

    @Test
    fun `activate works on PRO plan`() = runTest(dispatcher) {
        val storage = storageWith(planTier = "PRO")
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeIn(com.avoqado.pos.settings.domain.PosMode.RETAIL), cambio, api)

        assertTrue(vm.hasReservationsFeature)

        vm.activate()
        advanceUntilIdle()

        assertTrue(vm.state.value.didSucceed)
        verify { storage.reservationsEnabled = true }
    }

    @Test
    fun `activate works on exempt FREE venue (grandfathered)`() = runTest(dispatcher) {
        val storage = storageWith(planTier = "FREE", planExempt = true)
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeIn(com.avoqado.pos.settings.domain.PosMode.RETAIL), cambio, api)

        assertTrue(vm.hasReservationsFeature)

        vm.activate()
        advanceUntilIdle()

        assertTrue(vm.state.value.didSucceed)
    }

    @Test
    fun `requiredTierLabel is Pro`() {
        val storage = storageWith(planTier = "FREE")
        val vm = ActivateReservationsViewModel(storage, PlanManager(storage), posModeIn(com.avoqado.pos.settings.domain.PosMode.RETAIL), cambio, api)
        assertEquals("Pro", vm.requiredTierLabel)
    }
}
