package com.avoqado.pos.reservations.presentation.classsessions

import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException

/**
 * D3 (hz:3306cf47:D3): sin red, el detalle de una clase se quedaba en «Cargando clase...» para siempre. Ahora dice qué
 * pasó con «Reintentar» y se recarga solo (en segundo plano) al volver la red.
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
    }

    private fun vm(
        clientes: CustomersRepository = mockk<CustomersRepository>().also { coEvery { it.fetchCustomers(any(), any()) } returns Result.success(emptyList()) },
    ) = ClassSessionDetailViewModel(
        repository = repo,
        customersRepository = clientes,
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
    fun `sin red - dice Sin conexion aunque la bandera diga en linea, nunca se queda cargando`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns sinRed
        // La bandera dice «en línea» (vieja): lo decide la petición que falló, no la bandera.
        val vm = vm()
        advanceUntilIdle()
        // Con la bandera en «en línea», el aviso pide la clase UNA vez más, sola (la red pudo volver antes del fallo); no más.
        coVerify(exactly = 1) { repo.fetchOne("s1", false) }
        coVerify(exactly = 1) { repo.fetchOne("s1", true) }

        assertNull(vm.session.value)
        assertEquals(FalloDeLectura.SIN_RED, vm.aviso.value?.fallo)
        assertEquals(ClassSessionDetailViewModel.SIN_RED, vm.aviso.value?.texto)
    }

    @Test
    fun `el servidor contesto que no - dice su motivo aunque la bandera diga sin red`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns Result.failure(IllegalStateException("Sesión no encontrada"))
        servidor.value = false
        val vm = vm()
        advanceUntilIdle()

        assertNull(vm.session.value)
        assertEquals(FalloDeLectura.SERVIDOR, vm.aviso.value?.fallo)
        assertEquals("Sesión no encontrada", vm.aviso.value?.texto)
    }

    @Test
    fun `al volver la red se recarga sola en segundo plano y quita el aviso`() = runTest(scheduler) {
        val alDia = clase(inscritos = 5)
        coEvery { repo.fetchOne("s1", false) } returns sinRed
        coEvery { repo.fetchOne("s1", true) } returns Result.success(alDia)
        servidor.value = false
        val vm = vm()
        advanceUntilIdle()
        assertEquals(FalloDeLectura.SIN_RED, vm.aviso.value?.fallo)

        servidor.value = true
        advanceUntilIdle()

        assertSame(alDia, vm.session.value)
        assertNull(vm.aviso.value)
        // En segundo plano: nadie la tocó, un 403 no abre el PIN de gerente encima de otra pantalla.
        coVerify(exactly = 1) { repo.fetchOne("s1", true) }
    }

    @Test
    fun `con la red de siempre no hay recarga extra al abrir`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns Result.success(clase(inscritos = 2))
        vm()
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.fetchOne("s1", any()) }
    }

    @Test
    fun `Reintentar vuelve a pedir la clase y, sin red, sigue diciendo lo mismo`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns sinRed
        val vm = vm()
        advanceUntilIdle()

        vm.refresh()
        advanceUntilIdle()

        coVerify(exactly = 2) { repo.fetchOne("s1", false) }
        assertNull(vm.session.value)
        assertEquals(ClassSessionDetailViewModel.SIN_RED, vm.aviso.value?.texto)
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
    fun `la red vuelve ANTES de que falle la lectura - igual se pide sola`() = runTest(scheduler) {
        val lenta = CompletableDeferred<Result<ClassSession>>()
        coEvery { repo.fetchOne("s1", false) } coAnswers { lenta.await() }
        coEvery { repo.fetchOne("s1", true) } returns Result.success(clase(inscritos = 3))
        servidor.value = false
        val vm = vm()
        advanceUntilIdle()

        servidor.value = true // la red vuelve mientras la primera lectura sigue en el aire
        advanceUntilIdle()
        lenta.complete(sinRed) // y luego falla
        advanceUntilIdle()

        assertEquals(3, vm.session.value?.enrolled)
        assertNull(vm.aviso.value)
        coVerify(exactly = 1) { repo.fetchOne("s1", true) }
    }

    @Test
    fun `con red y un fallo que no es de red - no se reintenta solo`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns Result.failure(IllegalStateException("No tienes permiso para esta acción"))
        vm()
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.fetchOne("s1", any()) }
    }

    @Test
    fun `una lectura a la vez - dos toques en Reintentar y un cambio, una sola lectura mas al terminar y en segundo plano`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns sinRed
        servidor.value = false // sin la bandera, la recarga sola no se mete en la cuenta
        val vm = vm()
        advanceUntilIdle()
        val enCamino = CompletableDeferred<Result<ClassSession>>()
        coEvery { repo.fetchOne("s1", false) } coAnswers { enCamino.await() }
        coEvery { repo.fetchOne("s1", true) } returns sinRed

        vm.refresh() // «Reintentar»
        vm.refresh() // «Reintentar» otra vez: no sale otra en primer plano (otro PIN)
        vm.refresh(background = true) // un cambio
        enCamino.complete(sinRed)
        advanceUntilIdle()

        coVerify(exactly = 2) { repo.fetchOne("s1", false) } // la de abrir + el primer «Reintentar»
        coVerify(exactly = 1) { repo.fetchOne("s1", true) } // UNA más por los otros dos, sin PIN
    }

    @Test
    fun `un cambio mientras se lee - se ensena la lectura de despues del cambio`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns Result.success(clase(inscritos = 9))
        val vm = vm()
        advanceUntilIdle()
        val llena = CompletableDeferred<Result<ClassSession>>()
        coEvery { repo.fetchOne("s1", any()) } coAnswers { llena.await() } coAndThen { Result.success(clase(inscritos = 9)) }

        vm.refresh(background = true) // tras inscribir
        vm.refresh(background = true) // una CLIENTA cancela su lugar mientras tanto
        llena.complete(Result.success(clase(inscritos = 10)))
        advanceUntilIdle()

        assertEquals(9, vm.session.value?.enrolled)
        assertTrue(vm.session.value?.isFull == false)
    }

    @Test
    fun `al abrir Agregar asistente pide los clientes si no llegaron`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns sinRed
        val clientes = mockk<CustomersRepository>()
        coEvery { clientes.fetchCustomers(any(), any()) } returns Result.failure(UnknownHostException("sin red"))
        val vm = vm(clientes)
        advanceUntilIdle()

        vm.cargarClientesSiFaltan()
        advanceUntilIdle()

        coVerify(exactly = 2) { clientes.fetchCustomers(any(), any()) }
    }

    @Test
    fun `con la consulta de clientes en camino, abrir Agregar asistente no pide otra`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns Result.success(clase(inscritos = 2))
        val enCamino = CompletableDeferred<Result<List<com.avoqado.pos.customers.data.model.Customer>>>()
        val clientes = mockk<CustomersRepository>()
        coEvery { clientes.fetchCustomers(any(), any()) } coAnswers { enCamino.await() }
        val vm = vm(clientes)
        advanceUntilIdle()

        vm.cargarClientesSiFaltan()
        advanceUntilIdle()

        coVerify(exactly = 1) { clientes.fetchCustomers(any(), any()) }
    }

    @Test
    fun `un toque en Reintentar mientras va la recarga sola - la siguiente va en primer plano, una sola vez`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns sinRed
        servidor.value = false
        val vm = vm()
        advanceUntilIdle()
        val sola = CompletableDeferred<Result<ClassSession>>()
        coEvery { repo.fetchOne("s1", true) } coAnswers { sola.await() }

        vm.refresh(background = true) // la recarga sola (la red volvió)
        vm.refresh() // RECEPCIÓN toca «Reintentar»: puede pedir el PIN
        vm.refresh() // y otra vez: no es un segundo PIN
        sola.complete(sinRed)
        advanceUntilIdle()

        coVerify(exactly = 2) { repo.fetchOne("s1", false) } // la de abrir + UNA por los toques
        coVerify(exactly = 1) { repo.fetchOne("s1", true) }
    }

    @Test
    fun `clientes - si la consulta falla por la red con la hoja abierta, no se pide sola, y al volver a abrir la hoja si`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns Result.success(clase(inscritos = 2))
        val enCamino = CompletableDeferred<Result<List<com.avoqado.pos.customers.data.model.Customer>>>()
        val clientes = mockk<CustomersRepository>()
        coEvery { clientes.fetchCustomers(any(), any()) } coAnswers { enCamino.await() } coAndThen { Result.success(emptyList()) }
        val vm = vm(clientes)
        advanceUntilIdle()

        vm.cargarClientesSiFaltan() // abre la hoja con la primera en camino: no sale otra
        enCamino.complete(Result.failure(UnknownHostException("sin red")))
        advanceUntilIdle()
        coVerify(exactly = 1) { clientes.fetchCustomers(any(), any()) } // nada se pide solo

        vm.cargarClientesSiFaltan() // la vuelve a abrir
        advanceUntilIdle()
        coVerify(exactly = 2) { clientes.fetchCustomers(any(), any()) }
        // En segundo plano: si es un 403, no abre el PIN (tampoco con la hoja ya cerrada).
        coVerify(exactly = 1) { clientes.fetchCustomers(any(), true) }
    }

    @Test
    fun `clientes - un 403 (PIN cancelado) no se repite, tampoco al abrir Agregar asistente`() = runTest(scheduler) {
        coEvery { repo.fetchOne("s1", any()) } returns Result.success(clase(inscritos = 2))
        val clientes = mockk<CustomersRepository>()
        coEvery { clientes.fetchCustomers(any(), any()) } returns Result.failure(IllegalStateException("No tienes permiso para esta acción"))
        val vm = vm(clientes)
        advanceUntilIdle()

        vm.cargarClientesSiFaltan() // para inscribir a un invitado: sin otro PIN
        advanceUntilIdle()

        coVerify(exactly = 1) { clientes.fetchCustomers(any(), any()) }
    }
}
