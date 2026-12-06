package com.avoqado.pos.reservations.presentation.classsessions

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClassSessionApi
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException

/**
 * D3 (hz:3306cf47:D3): sin red, el detalle de una clase se quedaba en «Cargando clase...» para siempre. Ahora enseña la
 * copia del Calendario (sólo para ver) o dice qué pasó con «Reintentar», y se recarga solo al volver la red.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClassSessionDetalleSinRedTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun clase(inscritos: Int) = json.decodeFromString(
        ClassSession.serializer(),
        """{"id":"s1","venueId":"v1","productId":"p1","product":{"id":"p1","name":"Yoga"},
           "startsAt":"2026-12-06T14:00:00.000Z","endsAt":"2026-12-06T15:00:00.000Z","duration":60,"capacity":10,
           "reservations":[],"enrolled":$inscritos}""",
    )

    private val sinRed = Result.failure<ClassSession>(UnknownHostException("Unable to resolve host"))

    private val red = MutableStateFlow(true)
    private val servidor = MutableStateFlow(true)

    private val repo: ClassSessionRepository = mockk<ClassSessionRepository>().also {
        every { it.changes } returns MutableSharedFlow()
        every { it.ultimaVista("s1") } returns null
    }

    private fun vm() = ClassSessionDetailViewModel(
        repository = repo,
        customersRepository = mockk<CustomersRepository>().also { coEvery { it.fetchCustomers(any()) } returns Result.success(emptyList()) },
        staffRepository = mockk<StaffRepository>().also { coEvery { it.getActiveStaff(any()) } returns Result.success(emptyList()) },
        secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueTimezone } returns "America/Mexico_City" },
        classCheckoutSeed = ClassCheckoutSeed(),
        savedStateHandle = SavedStateHandle(mapOf("sessionId" to "s1")),
        reservationRepository = mockk(),
        capabilityProvider = { ReservationsCapability(true, true, true, true) },
        connectivity = mockk<ConnectivityMonitor>(relaxed = true).also {
            every { it.isConnected } returns red
            every { it.isServerReachable } returns servidor
            every { it.isFullyConnected } returns (red.value && servidor.value)
        },
    )

    @Test
    fun `sin red con la clase en el Calendario - ensena esa copia con su aviso`() = runTest(scheduler) {
        val copia = clase(inscritos = 3)
        every { repo.ultimaVista("s1") } returns copia
        coEvery { repo.fetchOne("s1", any()) } returns sinRed
        // La bandera dice «en línea» (vieja): lo decide la petición que falló, no la bandera.
        val vm = vm()
        advanceUntilIdle()

        assertSame(copia, vm.session.value)
        assertEquals(FalloDeLectura.SIN_RED, vm.aviso.value?.fallo)
        assertEquals(ClassSessionDetailViewModel.SIN_RED_CON_COPIA, vm.aviso.value?.texto)
    }

    @Test
    fun `sin red y sin copia - dice que se vera al volver la red, nunca se queda cargando`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns sinRed
        val vm = vm()
        advanceUntilIdle()

        assertNull(vm.session.value)
        assertEquals(FalloDeLectura.SIN_RED, vm.aviso.value?.fallo)
        assertEquals(ClassSessionDetailViewModel.SIN_RED_SIN_COPIA, vm.aviso.value?.texto)
    }

    @Test
    fun `el servidor contesto que no - dice su motivo y no ensena la copia aunque la bandera diga sin red`() = runTest(scheduler) {
        every { repo.ultimaVista("s1") } returns clase(inscritos = 3)
        coEvery { repo.fetchOne("s1", any()) } returns Result.failure(IllegalStateException("Sesión no encontrada"))
        servidor.value = false
        val vm = vm()
        advanceUntilIdle()

        assertNull(vm.session.value)
        assertEquals(FalloDeLectura.SERVIDOR, vm.aviso.value?.fallo)
        assertEquals("Sesión no encontrada", vm.aviso.value?.texto)
    }

    @Test
    fun `al volver la red se recarga sola y quita el aviso`() = runTest(scheduler) {
        val alDia = clase(inscritos = 5)
        every { repo.ultimaVista("s1") } returns clase(inscritos = 3)
        coEvery { repo.fetchOne("s1", any()) } returnsMany listOf(sinRed, Result.success(alDia))
        servidor.value = false
        val vm = vm()
        advanceUntilIdle()
        assertEquals(3, vm.session.value?.enrolled)

        servidor.value = true
        advanceUntilIdle()

        assertSame(alDia, vm.session.value)
        assertNull(vm.aviso.value)
        coVerify(exactly = 2) { repo.fetchOne("s1", any()) }
    }

    @Test
    fun `Reintentar sin red sigue diciendo lo mismo`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns sinRed
        val vm = vm()
        advanceUntilIdle()

        vm.refresh()
        advanceUntilIdle()

        assertNull(vm.session.value)
        assertEquals(ClassSessionDetailViewModel.SIN_RED_SIN_COPIA, vm.aviso.value?.texto)
    }

    @Test
    fun `con la clase al dia, una recarga que falla no la cambia`() = runTest(scheduler) {
        val alDia = clase(inscritos = 5)
        coEvery { repo.fetchOne("s1", any()) } returnsMany listOf(Result.success(alDia), sinRed)
        val vm = vm()
        advanceUntilIdle()

        vm.refresh(background = true)
        advanceUntilIdle()

        assertSame(alDia, vm.session.value)
        assertNull(vm.aviso.value)
    }

    @Test
    fun `el repositorio guarda la ultima copia buena del Calendario y del detalle`() = runTest(scheduler) {
        val api = mockk<ClassSessionApi>()
        val repositorio = ClassSessionRepository(api, mockk(relaxed = true))
        coEvery { api.list(any(), any(), any(), any(), any(), any()) } returns Result.success(listOf(clase(inscritos = 3)))
        coEvery { api.get("s1", any()) } returnsMany listOf(Result.success(clase(inscritos = 5)), sinRed)

        assertNull(repositorio.ultimaVista("s1"))
        repositorio.fetchList("2026-12-06", "2026-12-06")
        assertEquals(3, repositorio.ultimaVista("s1")?.enrolled)
        repositorio.fetchOne("s1")
        assertEquals(5, repositorio.ultimaVista("s1")?.enrolled)
        repositorio.fetchOne("s1")
        assertEquals("una falla no borra la copia", 5, repositorio.ultimaVista("s1")?.enrolled)
    }
}
