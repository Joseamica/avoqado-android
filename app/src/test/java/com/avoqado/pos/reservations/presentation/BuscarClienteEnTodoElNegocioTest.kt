package com.avoqado.pos.reservations.presentation

import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.PaginaDeClientes
import com.avoqado.pos.customers.domain.AVISO_SERVIDOR_FALLO_CLIENTES
import com.avoqado.pos.customers.domain.AVISO_SIN_RED_CLIENTES
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.AddAttendeeRequest
import com.avoqado.pos.reservations.data.model.AddToWaitlistRequest
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionAttendee
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.classsessions.ClassSessionDetailScreen
import com.avoqado.pos.reservations.presentation.classsessions.ClassSessionDetailViewModel
import com.avoqado.pos.reservations.presentation.classsessions.RenglonesParaInscribir
import com.avoqado.pos.reservations.presentation.create.CreateReservationViewModel
import com.avoqado.pos.reservations.presentation.create.sections.CustomerSection
import com.avoqado.pos.reservations.presentation.waitlist.WaitlistScreen
import com.avoqado.pos.reservations.presentation.waitlist.WaitlistViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * hz:99e19f75:D12: con más de 50 clientes, «Buscar cliente» de una clase, de una cita y de la lista de espera filtraba sólo los 50 más
 * nuevos, y quien se dio de alta antes no salía. Ahora lo busca el SERVIDOR, con la misma búsqueda de «Clientes».
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class BuscarClienteEnTodoElNegocioTest {

    @get:Rule val compose = createComposeRule()

    /** Lo que trae la primera página y tiene guardado el aparato. «Zulema» es la 55: sólo la conoce el SERVIDOR. */
    private val primeros = (1..50).map { Customer(id = "c$it", firstName = "Nombre$it") }
    private val zulema = Customer(id = "c55", firstName = "Zulema")
    private val zulma = Customer(id = "c62", firstName = "Zulma")

    /** Una por cada búsqueda que salió, en orden; la prueba la contesta cuando quiere. La llamada HTTP no se interrumpe al cancelar. */
    private val busquedas = mutableListOf<Triple<String?, Boolean, CompletableDeferred<Result<PaginaDeClientes>>>>()
    private val guardados = primeros.toMutableList()
    private val clientes = mockk<CustomersRepository>(relaxed = true) {
        coEvery { fetchCustomers(any(), any()) } returns Result.success(primeros)
        every { clientesGuardados() } answers { guardados.toList() }
        coEvery { buscarClientes(any(), any()) } coAnswers {
            val respuesta = CompletableDeferred<Result<PaginaDeClientes>>()
            busquedas += Triple(firstArg(), secondArg(), respuesta)
            withContext(NonCancellable) { respuesta.await() }
        }
    }
    private val zona = mockk<SecureStorage>(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" }

    /** Las pantallas piden el buscador con hiltViewModel(): aquí ya está puesto, sin Hilt. */
    private val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }.also {
        ViewModelProvider(it, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                CustomersViewModel(clientes, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)) as T
        })[CustomersViewModel::class.java]
    }
    private val buscadorDeClientes get() = ViewModelProvider(dueno)[CustomersViewModel::class.java]

    private fun pintar(contenido: @Composable () -> Unit) {
        compose.setContent { CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) { AvoqadoTheme(content = contenido) } }
        compose.waitForIdle()
    }

    private fun SemanticsNodeInteraction.tocar() {
        performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun pasar(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
    }

    /** Lo que tarda en aceptar un toque la lista que se acaba de acomodar. */
    private fun dejarLeer() {
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
    }

    private fun buscador() = compose.onAllNodes(hasSetTextAction())[0]
    private fun escribir(texto: String) {
        buscador().performTextReplacement(texto)
        compose.waitForIdle()
    }

    private fun contestar(i: Int, respuesta: Result<PaginaDeClientes>) {
        busquedas[i].third.complete(respuesta)
        pasar(1)
    }

    private fun encontro(vararg c: Customer, total: Int = c.size) = Result.success(PaginaDeClientes(c.toList(), total, false))
    private fun seVe(texto: String) = compose.onNodeWithText(texto).assertExists()
    private fun noSeVe(texto: String) = compose.onNodeWithText(texto).assertDoesNotExist()

    // MARK: - Las tres hojas

    private val inscritos = mutableListOf<AddAttendeeRequest>()

    private fun abrirAgregarAsistente() {
        val clase = Json { ignoreUnknownKeys = true }.decodeFromString(
            ClassSession.serializer(),
            """{"id":"s1","venueId":"v1","productId":"p1","product":{"id":"p1","name":"Clase"},"startsAt":"2026-10-28T14:51:00.000Z",
                "endsAt":"2026-10-28T15:51:00.000Z","duration":60,"capacity":10,"reservations":[],"enrolled":0}""",
        )
        val vm = ClassSessionDetailViewModel(
            repository = mockk<ClassSessionRepository> {
                every { changes } returns MutableSharedFlow()
                coEvery { fetchOne("s1", any()) } returns Result.success(clase)
                coEvery { addAttendee("s1", capture(inscritos)) } returns Result.success(ClassSessionAttendee(id = "r1"))
            },
            customersRepository = clientes,
            staffRepository = mockk { coEvery { getActiveStaff(any()) } returns Result.success(emptyList()) },
            secureStorage = zona,
            classCheckoutSeed = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(mapOf("sessionId" to "s1")),
            reservationRepository = mockk(),
            capabilityProvider = { ReservationsCapability(true, true, true, true) },
            connectivity = mockk(relaxed = true) {
                every { isConnected } returns MutableStateFlow(true)
                every { isServerReachable } returns MutableStateFlow(true)
                every { isFullyConnected } returns true
            },
        )
        pintar { ClassSessionDetailScreen({}, {}, onChargeSeeded = null, viewModel = vm) }
        compose.onNodeWithText("Asistentes (0/10)").tocar()
        compose.onNodeWithText("Agregar asistente").tocar()
        dejarLeer() // la hoja sale cuando dejan de tocar (hz:01434b10:D2)
    }

    private fun abrirClienteDeLaCita(): CreateReservationViewModel {
        val vm = CreateReservationViewModel(
            mockk<ReservationRepository>(relaxed = true) {
                coEvery { reservationSettings() } returns Result.failure(IllegalStateException("sin ajustes en la prueba"))
                coEvery { availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(emptyList())
            },
            clientes,
            mockk(relaxed = true) { every { products } returns MutableStateFlow(emptyList()) },
            mockk(relaxed = true) { coEvery { fetchTables() } returns Result.success(emptyList()) },
            mockk(relaxed = true) { coEvery { getActiveStaff() } returns Result.success(emptyList()) },
            mockk(relaxed = true),
            zona,
            SavedStateHandle(),
        )
        pintar { CustomerSection(vm) }
        return vm
    }

    private val altas = mutableListOf<AddToWaitlistRequest>()

    private fun abrirListaDeEspera() {
        val vm = WaitlistViewModel(
            repository = mockk(relaxed = true) {
                every { changes } returns MutableSharedFlow()
                coEvery { fetchEntries(any()) } returns Result.success(emptyList())
                coEvery { addEntry(capture(altas)) } returns Result.failure(IllegalStateException("aqui acaba la prueba"))
            },
            customersRepository = clientes,
            secureStorage = zona,
        )
        pintar { WaitlistScreen(onClose = {}, onPromote = {}, viewModel = vm) }
        compose.onNode(hasText("Agregar a la lista de espera") and hasClickAction()).tocar()
        compose.onNode(isToggleable()).tocar() // «Invitado» apagado = cliente registrado
    }

    @Test
    fun `clase - escribir el nombre de alguien fuera de los 50 mas nuevos lo encuentra y lo inscribe`() {
        abrirAgregarAsistente()
        escribir("Zulema")
        pasar(300)
        assertEquals(listOf("Zulema"), busquedas.map { it.first })
        contestar(0, encontro(zulema))
        compose.onNode(hasText("Zulema") and !hasSetTextAction()).assertExists()
        dejarLeer()
        compose.onAllNodesWithContentDescription("Solo inscribir").onFirst().tocar()
        assertEquals(listOf("c55"), inscritos.map { it.customerId })
        assertEquals("a quien se encontró buscando también se le usa su paquete (D3)", true, inscritos.single().usePackage)
    }

    /** hz:b0318b41:D7: sin respuesta decía «No hay clientes registrados», y RECEPCIÓN daba de alta otra vez a quien ya estaba. */
    @Test
    fun `cita - si los clientes no cargaron lo dice, y Reintentar los trae`() {
        coEvery { clientes.fetchCustomers(any(), any()) } returns Result.failure(UnknownHostException())
        abrirClienteDeLaCita()
        compose.onNodeWithText("No pudimos cargar los clientes.").assertExists()
        compose.onNodeWithText("No hay clientes registrados").assertDoesNotExist()

        coEvery { clientes.fetchCustomers(any(), any()) } returns Result.success(primeros)
        compose.onNodeWithText("Reintentar").tocar()
        compose.onNodeWithText("No pudimos cargar los clientes.").assertDoesNotExist()
        compose.onNodeWithText("Nombre1").assertExists()
    }

    @Test
    fun `cita - un negocio sin clientes si dice que no hay`() {
        coEvery { clientes.fetchCustomers(any(), any()) } returns Result.success(emptyList())
        abrirClienteDeLaCita()
        compose.onNodeWithText("No hay clientes registrados").assertExists()
        compose.onNodeWithText("Reintentar").assertDoesNotExist()
    }

    @Test
    fun `cita - escribir el nombre de alguien fuera de los 50 mas nuevos lo encuentra y lo elige`() {
        val vm = abrirClienteDeLaCita()
        escribir("Zulema")
        pasar(300)
        assertEquals(listOf("Zulema"), busquedas.map { it.first })
        contestar(0, encontro(zulema))
        dejarLeer()
        compose.onNode(hasText("Zulema") and hasClickAction() and !hasSetTextAction()).tocar()
        assertEquals("c55", vm.draft.value.customerId)
    }

    @Test
    fun `lista de espera - escribir el nombre de alguien fuera de los 50 mas nuevos lo encuentra y lo agrega`() {
        abrirListaDeEspera()
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("Zulema")
        pasar(300)
        assertEquals(listOf("Zulema"), busquedas.map { it.first })
        contestar(0, encontro(zulema))
        dejarLeer()
        compose.onNode(hasText("Zulema") and hasClickAction() and !hasSetTextAction()).tocar()
        compose.onNode(hasText("Agregar") and hasClickAction()).tocar()
        assertEquals(listOf("c55"), altas.map { it.customerId })
    }

    // MARK: - La lista se acomoda sola al contestar el SERVIDOR (auditoría r1 #1)

    /** Lo guardado enseña a Zulema en el primer renglón; el SERVIDOR manda arriba a Zulma, más nueva, y Zulema baja uno. */
    private fun buscarAZulemaConZulmaEnCamino() {
        guardados += zulema
        escribir("Zul")
        pasar(300)
        seVe("Zulema")
    }

    @Test
    fun `clase - un toque justo cuando la lista se acomoda no inscribe a otra persona`() {
        abrirAgregarAsistente()
        buscarAZulemaConZulmaEnCamino()
        dejarLeer()
        contestar(0, encontro(zulma, zulema))
        compose.onAllNodesWithContentDescription("Solo inscribir").onFirst().tocar()
        assertEquals("el toque iba para Zulema", emptyList<String>(), inscritos.map { it.customerId })
        dejarLeer()
        compose.onAllNodesWithContentDescription("Solo inscribir").onFirst().tocar()
        assertEquals("ya se pudo leer", listOf("c62"), inscritos.map { it.customerId })
    }

    /** Los renglones solos, sin la hoja: a una ventana encima no le llega aquí un toque de verdad (con [tocar] se salta el dedo). */
    @Test
    fun `clase - con el dedo ya puesto, soltar es de la persona que se toco, no de quien se metio en su renglon`() {
        var visibles by mutableStateOf(listOf(zulema))
        val tocados = mutableListOf<String>()
        pintar { Column { RenglonesParaInscribir(visibles, onInscribir = { tocados += it.id }, onInscribirYCobrar = null) } }
        fun mas() = compose.onAllNodesWithContentDescription("Solo inscribir").onFirst()

        mas().performTouchInput { down(center) }
        mas().performTouchInput { up() }
        compose.waitForIdle()
        assertEquals("con la lista quieta, el dedo si inscribe", listOf("c55"), tocados)

        val raiz = compose.onRoot()
        val punto = mas().fetchSemanticsNode().boundsInRoot.center
        raiz.performTouchInput { down(punto) }
        visibles = listOf(zulma, zulema)
        compose.waitForIdle()
        raiz.performTouchInput { up() }
        compose.waitForIdle()
        assertEquals("se toco a Zulema; ese lugar ya es de Zulma (c62)", listOf("c55", "c55"), tocados)
    }

    /** r2 #1: la hoja crece al vaciarse el texto y el segundo toque cae en el botón de un renglón. */
    @Test
    fun `clase - borrar con doble toque en la X no inscribe a nadie`() {
        abrirAgregarAsistente()
        escribir("Zulema")
        pasar(300)
        contestar(0, encontro())
        dejarLeer()
        buscador().performTextClearance()
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("Solo inscribir").onFirst().tocar()
        assertEquals(emptyList<String>(), inscritos.map { it.customerId })
        dejarLeer()
        compose.onAllNodesWithContentDescription("Solo inscribir").onFirst().tocar()
        assertEquals("ya se pudo leer", listOf("c1"), inscritos.map { it.customerId })
    }

    @Test
    fun `cita - un toque justo cuando la lista se acomoda no elige a otra persona`() {
        val vm = abrirClienteDeLaCita()
        buscarAZulemaConZulmaEnCamino()
        dejarLeer()
        contestar(0, encontro(zulma, zulema))
        compose.onNode(hasText("Zulma") and hasClickAction() and !hasSetTextAction()).tocar()
        assertEquals(null, vm.draft.value.customerId)
        dejarLeer()
        compose.onNode(hasText("Zulma") and hasClickAction() and !hasSetTextAction()).tocar()
        assertEquals("c62", vm.draft.value.customerId)
    }

    /** r2 #2: esa hoja no dice a quién tiene elegida, así que buscar a otra persona suelta a la de antes. */
    @Test
    fun `lista de espera - buscar a otra persona suelta a la elegida, y un toque ignorado no agrega a la de antes`() {
        abrirListaDeEspera()
        dejarLeer()
        compose.onNode(hasText("Nombre1") and hasClickAction()).tocar()
        val agregar = compose.onNode(hasText("Agregar") and hasClickAction())
        agregar.assertIsEnabled()
        buscarAZulemaConZulmaEnCamino()
        agregar.assertIsNotEnabled()
        dejarLeer()
        contestar(0, encontro(zulma, zulema))
        compose.onNode(hasText("Zulma") and hasClickAction() and !hasSetTextAction()).tocar()
        agregar.assertIsNotEnabled()
        dejarLeer()
        compose.onNode(hasText("Zulma") and hasClickAction() and !hasSetTextAction()).tocar()
        agregar.tocar()
        assertEquals(listOf("c62"), altas.map { it.customerId })
    }

    @Test
    fun `si el servidor manda la misma lista que ya se veia, el toque cuenta de inmediato`() {
        abrirAgregarAsistente()
        buscarAZulemaConZulmaEnCamino()
        dejarLeer()
        contestar(0, encontro(zulema))
        compose.onAllNodesWithContentDescription("Solo inscribir").onFirst().tocar()
        assertEquals(listOf("c55"), inscritos.map { it.customerId })
    }

    @Test
    fun `el aviso de sin conexion de una busqueda no sigue ahi al empezar otra`() {
        abrirAgregarAsistente()
        escribir("Zulema")
        pasar(300)
        contestar(0, Result.failure(UnknownHostException()))
        seVe(AVISO_SIN_RED_CLIENTES)
        buscador().performTextClearance()
        compose.waitForIdle()
        escribir("Zulma")
        noSeVe(AVISO_SIN_RED_CLIENTES)
    }

    // MARK: - Lo que se ve mientras tanto (las tres hojas pintan lo mismo)

    @Test
    fun `mientras busca dice Buscando cliente y nunca Sin resultados, y no abre el PIN de gerente`() {
        abrirAgregarAsistente()
        escribir("Zulema")
        seVe("Buscando cliente…")
        pasar(300)
        seVe("Buscando cliente…") // red lenta: la respuesta todavia no llega
        noSeVe("Sin resultados para \"Zulema\"")
        assertEquals("en segundo plano: un 403 no abre el PIN", listOf(true), busquedas.map { it.second })
        contestar(0, encontro())
        noSeVe("Buscando cliente…")
        seVe("Sin resultados para \"Zulema\"")
    }

    @Test
    fun `una respuesta vieja que llega tarde no pisa a la nueva, y dos busquedas seguidas acaban en la segunda`() {
        abrirAgregarAsistente()
        escribir("Zulem")
        pasar(300)
        escribir("Zulm")
        pasar(300)
        assertEquals(listOf("Zulem", "Zulm"), busquedas.map { it.first })
        contestar(1, encontro(zulma))
        contestar(0, encontro(zulema))
        seVe("Zulma")
        noSeVe("Zulema")
    }

    @Test
    fun `teclear rapido pregunta una sola vez`() {
        abrirAgregarAsistente()
        listOf("Z", "Zu", "Zul").forEach { escribir(it); pasar(100) }
        assertTrue(busquedas.isEmpty())
        pasar(300)
        assertEquals(listOf("Zul"), busquedas.map { it.first })
    }

    @Test
    fun `sin red busca entre lo guardado en el aparato y lo dice, tambien si el servidor se queda colgado`() {
        abrirAgregarAsistente()
        listOf(UnknownHostException(), SocketTimeoutException()).forEachIndexed { i, fallo ->
            escribir("Nombre4$i")
            pasar(300)
            assertTrue("la barra de carga sigue mientras no contesta", buscadorDeClientes.isLoading.value)
            contestar(i, Result.failure(fallo))
            seVe(AVISO_SIN_RED_CLIENTES)
            compose.onNode(hasText("Nombre4$i") and !hasSetTextAction()).assertExists()
            assertFalse("ya contestó: no se queda cargando", buscadorDeClientes.isLoading.value)
        }
    }

    @Test
    fun `si el servidor falla dice que no pudo buscar ahi, no que no hay red`() {
        abrirAgregarAsistente()
        escribir("Zulema")
        pasar(300)
        contestar(0, Result.failure(IllegalStateException("Error 500")))
        seVe(AVISO_SERVIDOR_FALLO_CLIENTES)
        noSeVe(AVISO_SIN_RED_CLIENTES)
    }

    @Test
    fun `sin permiso de ver clientes (403) busca en lo guardado y dice que el servidor no contesto`() {
        abrirAgregarAsistente()
        escribir("Nombre44")
        pasar(300)
        contestar(0, Result.failure(retrofit2.HttpException(retrofit2.Response.error<Any>(403, "".toResponseBody(null)))))
        seVe(AVISO_SERVIDOR_FALLO_CLIENTES)
        compose.onNode(hasText("Nombre44") and !hasSetTextAction()).assertExists()
        noSeVe(AVISO_SIN_RED_CLIENTES)
    }

    @Test
    fun `borrar lo escrito regresa la lista de siempre, aunque la respuesta llegue despues`() {
        abrirAgregarAsistente()
        seVe("Nombre1")
        escribir("Zulema")
        pasar(300)
        noSeVe("Nombre1")
        buscador().performTextClearance()
        compose.waitForIdle()
        contestar(0, encontro(zulema))
        seVe("Nombre1")
        noSeVe("Zulema")
        noSeVe("Buscando cliente…")
        pasar(1_000)
        assertEquals("sin texto no se pregunta nada", 1, busquedas.size)
    }

    @Test
    fun `cuando hay mas de los que caben dice cuantos y pide escribir mas`() {
        abrirAgregarAsistente()
        escribir("Zul")
        pasar(300)
        contestar(0, encontro(zulema, zulma, total = 120))
        seVe("2 de 120: escribe más para afinar")
    }

    @Test
    fun `cita - quien se acaba de crear sale con el texto que se habia buscado`() {
        val vm = abrirClienteDeLaCita()
        escribir("Zulema")
        pasar(300)
        contestar(0, encontro())
        seVe("Sin resultados para \"Zulema\"")
        coEvery { clientes.createCustomer(any()) } answers { guardados.add(zulema); Result.success(zulema) }
        vm.createCustomer(mockk())
        pasar(1)
        compose.onNode(hasText("Zulema") and hasClickAction() and !hasSetTextAction()).assertExists()
        noSeVe("Sin resultados para \"Zulema\"")
    }

    /** hz:b0318b41:D7: la lista que llega tarde repite la búsqueda. Si ésa falla, quien ya se encontró sigue: el repositorio la guarda. */
    @Test
    fun `cita - la lista que llega tarde con Reintentar no borra lo que ya se encontro`() {
        coEvery { clientes.fetchCustomers(any(), any()) } returns Result.failure(UnknownHostException())
        abrirClienteDeLaCita()
        val tarde = CompletableDeferred<Result<List<Customer>>>()
        coEvery { clientes.fetchCustomers(any(), any()) } coAnswers { tarde.await() }
        compose.onNodeWithText("Reintentar").tocar()
        escribir("Zulema")
        pasar(300)
        guardados += zulema
        contestar(0, encontro(zulema))
        tarde.complete(Result.success(primeros))
        pasar(1) // la lista llega y repite la búsqueda, que espera sus 300 ms
        pasar(300)
        contestar(1, Result.failure(UnknownHostException()))
        compose.onNode(hasText("Zulema") and hasClickAction() and !hasSetTextAction()).assertExists()
    }

    /** Codex r2 #1: el orden contrario. Si la búsqueda falló sin nadie guardado, la lista que llega después sí la completa. */
    @Test
    fun `cita - si la busqueda fallo, la lista que llega tarde ensena a quien se buscaba`() {
        guardados.clear()
        coEvery { clientes.fetchCustomers(any(), any()) } returns Result.failure(UnknownHostException())
        abrirClienteDeLaCita()
        val tarde = CompletableDeferred<Result<List<Customer>>>()
        coEvery { clientes.fetchCustomers(any(), any()) } coAnswers { tarde.await() }
        compose.onNodeWithText("Reintentar").tocar()
        escribir("Zulema")
        pasar(300)
        contestar(0, Result.failure(UnknownHostException()))
        seVe("Sin resultados para \"Zulema\"")
        guardados += zulema
        tarde.complete(Result.success(listOf(zulema)))
        pasar(300)
        compose.onNode(hasText("Zulema") and hasClickAction() and !hasSetTextAction()).assertExists()
    }
}
