package com.avoqado.pos.reservations.presentation.waitlist

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.reservations.data.WaitlistApi
import com.avoqado.pos.reservations.data.WaitlistRepository
import com.avoqado.pos.reservations.data.apiErrorMessage
import com.avoqado.pos.reservations.data.model.AddToWaitlistRequest
import com.avoqado.pos.reservations.data.model.WaitlistEntry
import com.avoqado.pos.reservations.data.model.WaitlistStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.SerializationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@OptIn(ExperimentalCoroutinesApi::class)
class WaitlistViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `D9 - Quitar que el SERVIDOR rechaza lo dice en vez de quedarse callado (Codex r4 4)`() = runTest(dispatcher) {
        val repository: WaitlistRepository = mockk(relaxed = true)
        every { repository.changes } returns MutableSharedFlow()
        coEvery { repository.fetchEntries(any()) } returns Result.success(emptyList())
        coEvery { repository.removeEntry("w1") } returns Result.failure(IllegalStateException("No tienes permiso para cancelar reservaciones"))
        val customers: CustomersRepository = mockk(relaxed = true)
        coEvery { customers.fetchCustomers() } returns Result.success(emptyList())
        val vm = WaitlistViewModel(repository, customers, mockk<SecureStorage>(relaxed = true))
        advanceUntilIdle()

        vm.removeEntry("w1"); advanceUntilIdle()

        assertEquals("No tienes permiso para cancelar reservaciones", vm.state.value.avisoAlQuitar)
        vm.descartarAvisoAlQuitar()
        assertNull(vm.state.value.avisoAlQuitar)
    }

    @Test
    fun `D9 - dos toques de Quitar sobre la misma fila mandan uno (Codex r5 2)`() = runTest(dispatcher) {
        val repository: WaitlistRepository = mockk(relaxed = true)
        every { repository.changes } returns MutableSharedFlow()
        coEvery { repository.fetchEntries(any()) } returns Result.success(emptyList())
        coEvery { repository.removeEntry("w1") } returns Result.success(Unit)
        val customers: CustomersRepository = mockk(relaxed = true)
        coEvery { customers.fetchCustomers() } returns Result.success(emptyList())
        val vm = WaitlistViewModel(repository, customers, mockk<SecureStorage>(relaxed = true))
        advanceUntilIdle()

        vm.removeEntry("w1"); vm.removeEntry("w1"); advanceUntilIdle()

        io.mockk.coVerify(exactly = 1) { repository.removeEntry("w1") }
        assertNull(vm.state.value.avisoAlQuitar)
    }

    // hz:446f6f48:D5 · «Agregar»: con la red lenta, tres toques dejaban tres filas iguales; y un fallo no se decía.

    private val ana = AddToWaitlistRequest(guestName = "Ana", desiredStartAt = "2026-12-23T18:00:00Z")
    private val anotada = WaitlistEntry(
        id = "w9", venueId = "v", guestName = "Ana", desiredStartAt = ana.desiredStartAt,
        status = WaitlistStatus.WAITING, position = 1, createdAt = "...", updatedAt = "...",
    )

    private fun repositorio(): WaitlistRepository = mockk(relaxed = true) {
        every { changes } returns MutableSharedFlow()
        coEvery { fetchEntries(any()) } returns Result.success(emptyList())
    }

    /** La pantalla ya abierta: pidió su lista una vez. */
    private fun TestScope.abierta(repository: WaitlistRepository): WaitlistViewModel {
        val customers: CustomersRepository = mockk(relaxed = true)
        coEvery { customers.fetchCustomers() } returns Result.success(emptyList())
        return WaitlistViewModel(repository, customers, mockk<SecureStorage>(relaxed = true)).also { advanceUntilIdle() }
    }

    /** El aviso que deja un alta que termina en [fallo]. [recargas]: cuántas veces más se pide la lista. */
    private fun TestScope.avisoTras(fallo: Throwable, recargas: Int): Pair<String, String>? {
        val repository = repositorio()
        coEvery { repository.addEntry(any()) } returns Result.failure(fallo)
        val vm = abierta(repository)

        vm.addEntry(ana) { _, _ -> }; advanceUntilIdle()

        assertFalse("$fallo", vm.state.value.agregando)
        coVerify(exactly = 1 + recargas) { repository.fetchEntries(any()) }
        return vm.state.value.avisoAlAgregar
    }

    @Test
    fun `D5 - dos y tres toques de Agregar mientras va el primero mandan uno`() = runTest(dispatcher) {
        val respuesta = CompletableDeferred<Result<WaitlistEntry>>()
        val repository = repositorio()
        coEvery { repository.addEntry(any()) } coAnswers { respuesta.await() }
        val vm = abierta(repository)
        val desenlaces = mutableListOf<Boolean>()
        fun tocar() = vm.addEntry(ana) { ok, _ -> desenlaces += ok }

        tocar(); tocar(); advanceUntilIdle() // el segundo cae antes de que el botón se apague
        coVerify(exactly = 1) { repository.addEntry(any()) }
        tocar(); advanceUntilIdle() // el tercero, con el primero todavía sin respuesta
        coVerify(exactly = 1) { repository.addEntry(any()) }
        assertTrue(vm.state.value.agregando)

        respuesta.complete(Result.success(anotada)); advanceUntilIdle()
        assertEquals(listOf(true), desenlaces)
        assertFalse(vm.state.value.agregando)
    }

    @Test
    fun `D5 - tras agregar a una persona se puede agregar a otra`() = runTest(dispatcher) {
        val repository = repositorio()
        coEvery { repository.addEntry(any()) } returns Result.success(anotada)
        val vm = abierta(repository)

        vm.addEntry(ana) { _, _ -> }; advanceUntilIdle()
        vm.addEntry(ana.copy(guestName = "Beto")) { _, _ -> }; advanceUntilIdle()

        coVerify(exactly = 1) { repository.addEntry(match { it.guestName == "Ana" }) }
        coVerify(exactly = 1) { repository.addEntry(match { it.guestName == "Beto" }) }
        assertNull(vm.state.value.avisoAlAgregar)
    }

    @Test
    fun `D5 - tras agregar o quitar, la lista se pide una sola vez`() = runTest(dispatcher) {
        // Con el repositorio de verdad, que ya avisa del cambio. Pedirla dos veces le sacaba dos PIN seguidos a la CAJERA sin permiso.
        val api: WaitlistApi = mockk {
            coEvery { list(any()) } returns Result.success(emptyList())
            coEvery { add(any()) } returns Result.success(anotada)
            coEvery { remove(any()) } returns Result.success(Unit)
        }
        val vm = abierta(WaitlistRepository(api))

        vm.addEntry(ana) { _, _ -> }; advanceUntilIdle()
        coVerify(exactly = 2) { api.list(any()) } // al abrir y tras agregar
        vm.removeEntry("w9"); advanceUntilIdle()
        coVerify(exactly = 3) { api.list(any()) }
    }

    @Test
    fun `D5 - un rechazo del SERVIDOR se dice con su texto, se cierra y se puede volver a intentar`() = runTest(dispatcher) {
        val llena = "La lista de espera esta llena"
        val repository = repositorio()
        coEvery { repository.addEntry(any()) } returnsMany listOf(Result.failure(IllegalStateException(llena)), Result.success(anotada))
        val vm = abierta(repository)
        val desenlaces = mutableListOf<Pair<Boolean, String?>>()

        vm.addEntry(ana) { ok, motivo -> desenlaces += ok to motivo }; advanceUntilIdle()
        assertEquals("No se pudo agregar" to llena, vm.state.value.avisoAlAgregar)
        vm.descartarAvisoAlAgregar()
        assertNull(vm.state.value.avisoAlAgregar)

        vm.addEntry(ana) { ok, motivo -> desenlaces += ok to motivo }; advanceUntilIdle()
        assertEquals(listOf(false to llena, true to null), desenlaces)
        assertNull(vm.state.value.avisoAlAgregar)
    }

    @Test
    fun `D5 - sin red de verdad dice que no se pudo agregar`() = runTest(dispatcher) {
        assertEquals(
            "No se pudo agregar" to "Sin conexión. Revisa la red e inténtalo de nuevo.",
            avisoTras(UnknownHostException("Unable to resolve host"), recargas = 0),
        )
    }

    @Test
    fun `D5 - lo que la app no dejo salir por la sesion trae su texto y no es una duda`() = runTest(dispatcher) {
        assertEquals(
            "No se pudo agregar" to "Sin conexión: no se pudo renovar la sesión.",
            avisoTras(SesionSinRenovar("red:UnknownHostException"), recargas = 0),
        )
        assertEquals(
            "No se pudo agregar" to "La sesión cambió: no sale con la de otra persona",
            avisoTras(SesionCambiada(), recargas = 0),
        )
    }

    @Test
    fun `D5 - si se mando y no hubo respuesta no dice que fallo, y vuelve a pedir la lista`() = runTest(dispatcher) {
        val sinRespuesta = listOf(
            SocketTimeoutException("timeout"),
            IOException("unexpected end of stream on http://10.0.0.1/..."),
            SocketException("Connection reset"),
            // Contestó un intermediario, o un 2xx que no se entiende: el SERVIDOR pudo anotarlo (`ReservationRepository.esDudosa`).
            IllegalStateException(apiErrorMessage(502, "<html><h1>Bad Gateway</h1></html>")),
            SerializationException("Field 'id' is required"),
        )
        for (fallo in sinRespuesta) {
            assertEquals(
                "$fallo",
                "No se pudo confirmar" to "No hubo respuesta, pero puede que sí haya quedado. Cuando vuelva la conexión, abre otra vez la lista de " +
                    "espera y revisa si ya está antes de agregarlo de nuevo.",
                avisoTras(fallo, recargas = 1),
            )
        }
    }

    @Test
    fun `D5 - un rechazo sin JSON no ensena su jerga`() = runTest(dispatcher) {
        assertEquals(
            "No se pudo agregar" to "No se pudo agregar a la lista de espera. Inténtalo de nuevo.",
            avisoTras(IllegalStateException(apiErrorMessage(413, "<html><h1>Request Entity Too Large</h1></html>")), recargas = 0),
        )
    }

    @Test
    fun `D5 - si algo lanza a media alta, se puede volver a agregar`() = runTest(dispatcher) {
        val repository = repositorio()
        coEvery { repository.addEntry(any()) } throws CancellationException("se cortó")
        val vm = abierta(repository)

        repeat(2) { vm.addEntry(ana) { _, _ -> }; advanceUntilIdle() }

        coVerify(exactly = 2) { repository.addEntry(any()) }
        assertFalse(vm.state.value.agregando)
    }

    // hz:446f6f48:D9 · «Quitar»: el renglón dice «Quitando…» mientras contesta y sale en cuanto queda.

    private val beto = anotada.copy(id = "w10", guestName = "Beto", position = 2)

    @Test
    fun `D9 (hz446f6f48) - al quedar sale de la lista en ese momento, sin volver a verse con sus botones`() = runTest(dispatcher) {
        val respuesta = CompletableDeferred<Result<Unit>>()
        val repository = repositorio()
        coEvery { repository.fetchEntries(any()) } returns Result.success(listOf(anotada, beto))
        coEvery { repository.removeEntry("w9") } coAnswers { respuesta.await() }
        val vm = abierta(repository)

        vm.removeEntry("w9"); advanceUntilIdle()
        assertEquals(setOf("w9"), vm.state.value.quitando)
        assertEquals(listOf(anotada, beto), vm.state.value.entries)

        val pintados = mutableListOf<WaitlistUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect { pintados += it } }
        respuesta.complete(Result.success(Unit)); advanceUntilIdle()

        assertEquals(listOf(beto), vm.state.value.entries)
        assertEquals(emptySet<String>(), vm.state.value.quitando)
        assertTrue(pintados.none { ui -> ui.entries.any { it.id == "w9" } && "w9" !in ui.quitando })
        coVerify(exactly = 1) { repository.fetchEntries(any()) } // sólo la de abrir: no salió por una recarga
    }

    @Test
    fun `D9 (hz446f6f48) - si falla deja de decir Quitando, la persona sigue y se puede volver a intentar`() = runTest(dispatcher) {
        val respuesta = CompletableDeferred<Result<Unit>>()
        val repository = repositorio()
        coEvery { repository.fetchEntries(any()) } returns Result.success(listOf(anotada, beto))
        coEvery { repository.removeEntry("w9") } coAnswers { respuesta.await() } coAndThen { Result.success(Unit) }
        val vm = abierta(repository)

        vm.removeEntry("w9"); advanceUntilIdle()
        assertEquals(setOf("w9"), vm.state.value.quitando)
        respuesta.complete(Result.failure(UnknownHostException("Unable to resolve host"))); advanceUntilIdle()
        assertEquals("Sin conexión. Revisa la red e inténtalo de nuevo.", vm.state.value.avisoAlQuitar)
        assertEquals(emptySet<String>(), vm.state.value.quitando)
        assertEquals(listOf(anotada, beto), vm.state.value.entries)

        vm.removeEntry("w9"); advanceUntilIdle()
        coVerify(exactly = 2) { repository.removeEntry("w9") }
        assertEquals(listOf(beto), vm.state.value.entries)
    }

    /** Con la pantalla ya abierta en [primera]; las lecturas que siguen las contesta la prueba, en el orden que quiera. */
    private fun TestScope.abiertaConLecturas(
        primera: List<WaitlistEntry>,
        lecturas: MutableList<CompletableDeferred<Result<List<WaitlistEntry>>>>,
    ): WaitlistViewModel {
        val api: WaitlistApi = mockk {
            coEvery { list(any()) } coAnswers { CompletableDeferred<Result<List<WaitlistEntry>>>().also { lecturas += it }.await() }
            coEvery { remove(any()) } returns Result.success(Unit)
        }
        val vm = abierta(WaitlistRepository(api))
        lecturas.last().complete(Result.success(primera)); advanceUntilIdle()
        return vm
    }

    /** Visto en una tableta con 3 s de demora: Elsa salió, regresó 2 s con sus botones y volvió a salir. */
    @Test
    fun `D9 (hz446f6f48) - una lista pedida antes de la baja que llega tarde no regresa a la persona`() = runTest(dispatcher) {
        val caro = beto.copy(id = "w11", guestName = "Caro", position = 3)
        val lecturas = mutableListOf<CompletableDeferred<Result<List<WaitlistEntry>>>>()
        val vm = abiertaConLecturas(listOf(anotada, beto, caro), lecturas)

        vm.removeEntry("w10"); advanceUntilIdle()
        vm.removeEntry("w9"); advanceUntilIdle()
        assertEquals(3, lecturas.size) // la de abrir y una por cada baja
        lecturas[1].complete(Result.success(listOf(anotada, caro))); advanceUntilIdle()
        assertEquals(listOf(caro), vm.state.value.entries)

        lecturas[2].complete(Result.success(listOf(caro))); advanceUntilIdle()
        assertEquals(listOf(caro), vm.state.value.entries)
        assertFalse(vm.state.value.isLoading)
    }

    @Test
    fun `D9 (hz446f6f48) - la respuesta tardia de otro filtro no pinta sus renglones`() = runTest(dispatcher) {
        val promovida = beto.copy(status = WaitlistStatus.PROMOTED)
        val lecturas = mutableListOf<CompletableDeferred<Result<List<WaitlistEntry>>>>()
        val vm = abiertaConLecturas(listOf(anotada), lecturas)

        vm.setFilter(WaitlistStatus.PROMOTED); advanceUntilIdle()
        vm.setFilter(WaitlistStatus.WAITING); advanceUntilIdle()
        lecturas[2].complete(Result.success(listOf(anotada))); advanceUntilIdle()
        lecturas[1].complete(Result.success(listOf(promovida))); advanceUntilIdle()

        assertEquals(listOf(anotada), vm.state.value.entries)
        assertFalse(vm.state.value.isLoading)
    }

    /** Dos toques en el mismo filtro piden lo mismo dos veces: una cajera autoriza el primer PIN y cierra el segundo, o la red falla a ratos. */
    @Test
    fun `D9 (hz446f6f48) - tocar dos veces un filtro no tira la lectura que si sirvio`() = runTest(dispatcher) {
        val promovida = beto.copy(status = WaitlistStatus.PROMOTED)
        val lecturas = mutableListOf<CompletableDeferred<Result<List<WaitlistEntry>>>>()
        val vm = abiertaConLecturas(listOf(anotada), lecturas)

        repeat(2) { vm.setFilter(WaitlistStatus.PROMOTED); advanceUntilIdle() }
        lecturas[1].complete(Result.success(listOf(promovida))); advanceUntilIdle()
        lecturas[2].complete(Result.failure(UnknownHostException("Unable to resolve host"))); advanceUntilIdle()

        assertEquals(listOf(promovida), vm.state.value.entries)
        assertFalse(vm.state.value.isLoading)
    }
}
