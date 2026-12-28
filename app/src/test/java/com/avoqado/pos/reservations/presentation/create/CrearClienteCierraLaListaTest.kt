package com.avoqado.pos.reservations.presentation.create

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.tables.data.TablesRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:94a235df:D17: al crear un cliente desde la cita, quedaba elegido pero la lista «Cliente» seguía abierta. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class CrearClienteCierraLaListaTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val respuesta = CompletableDeferred<Result<Customer>>()
    private lateinit var vm: CreateReservationViewModel

    /** La pantalla entera: lo que se cierra es la hoja «Cliente», que vive en ella. */
    private fun montar(guardada: Reservation? = null) {
        // Un mock relajado no sabe fabricar un `Result`: cada llamada que devuelve uno va resuelta.
        val clientes: CustomersRepository = mockk(relaxed = true)
        coEvery { clientes.fetchCustomers() } returns Result.success(emptyList())
        coEvery { clientes.createCustomer(any()) } coAnswers { respuesta.await() }
        val productos: ProductsRepository = mockk(relaxed = true)
        every { productos.products } returns MutableStateFlow(emptyList())
        val mesas: TablesRepository = mockk(relaxed = true)
        coEvery { mesas.fetchTables() } returns Result.success(emptyList())
        val personal: StaffRepository = mockk(relaxed = true)
        coEvery { personal.getActiveStaff() } returns Result.success(emptyList())
        val reservas: ReservationRepository = mockk(relaxed = true)
        coEvery { reservas.reservationSettings() } returns Result.failure(IllegalStateException("sin ajustes en la prueba"))
        coEvery { reservas.availableSlots(any(), any(), any(), any(), any(), any(), any()) } returns Result.success(emptyList())
        if (guardada != null) coEvery { reservas.fetchOne(guardada.id) } returns Result.success(guardada)
        val estado = SavedStateHandle(if (guardada == null) emptyMap() else mapOf("editingId" to guardada.id))
        val guardado: SecureStorage = mockk(relaxed = true)
        every { guardado.venueTimezone } returns "America/Mexico_City"
        rule.runOnUiThread {
            vm = CreateReservationViewModel(reservas, clientes, productos, mesas, personal, mockk(relaxed = true), guardado, estado)
        }
        // La lista pide su buscador con hiltViewModel(): aquí ya está puesto, sin Hilt.
        val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }.also {
            ViewModelProvider(it, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    CustomersViewModel(clientes, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)) as T
            })[CustomersViewModel::class.java]
        }
        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) {
                AvoqadoTheme { CreateReservationScreen(onClose = {}, onOpenReservation = {}, viewModel = vm) }
            }
        }
        rule.waitForIdle()
    }

    private fun abrirLaLista() {
        montar()
        rule.onNodeWithText("Seleccionar cliente").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Buscar cliente").assertExists()
    }

    private fun abrirElAlta() {
        abrirLaLista()
        // Dentro de la hoja el toque no llega en Robolectric: se llama la acción del botón, como en `BuscarClienteEnTodoElNegocioTest`.
        rule.onNodeWithText("Crear cliente").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }

    private fun tocarCrear() {
        val campos = rule.onAllNodes(hasSetTextAction())
        // Los cuatro del alta van después del buscador de la lista.
        val total = campos.fetchSemanticsNodes().size
        campos[total - 4].performTextInput("Ana")
        campos[total - 1].performTextInput("ana@ejemplo.com")
        // El último «Crear» es el del alta; el primero es el del encabezado de la cita.
        rule.onAllNodesWithText("Crear").onLast().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertTrue("el alta va en camino", vm.isCreatingCustomer.value)
    }

    private fun contestar(resultado: Result<Customer>) {
        rule.runOnIdle { respuesta.complete(resultado) }
        rule.waitForIdle()
    }

    @Test fun `al crear el cliente se cierran el alta y la lista`() {
        abrirElAlta()
        tocarCrear()
        contestar(Result.success(Customer(id = "c1", firstName = "Ana")))
        rule.onNodeWithText("Buscar cliente").assertDoesNotExist()
        rule.onNodeWithText("Crear cliente").assertDoesNotExist()
        rule.onNodeWithText("Ana").assertIsDisplayed()
        assertEquals("c1", vm.draft.value.customerId)
    }

    /** hz:01434b10:D4: al editar, lo que queda vacío se borra; apagar y prender el interruptor no puede vaciarlo solo. */
    @Test fun `apagar y prender «Continuar como invitado» conserva lo escrito`() {
        abrirLaLista()
        rule.runOnIdle { vm.update { it.copy(isGuest = true, guestName = "Rosa", guestPhone = "5500000000", guestEmail = "rosa@ejemplo.com") } }
        val escrito = vm.draft.value
        for (prendido in listOf(false, true)) {
            rule.onNodeWithText("Continuar como invitado").performSemanticsAction(SemanticsActions.OnClick)
            rule.waitForIdle()
            assertEquals(escrito.copy(isGuest = prendido), vm.draft.value)
        }
    }

    @Test fun `si el alta falla no se cierra nada`() {
        abrirElAlta()
        tocarCrear()
        contestar(Result.failure(IllegalStateException("Ese correo ya existe")))
        rule.onNodeWithText("Ese correo ya existe").assertIsDisplayed()
        rule.onNodeWithText("Buscar cliente").assertExists()
        assertEquals(null, vm.draft.value.customerId)
    }

    // MARK: - hz:01434b10:D5: editar decía «actualizada» y dejaba al cliente de antes. Como en Square, el cliente ya no se cambia ahí.

    private fun guardada(customerId: String?, guestName: String?) = Reservation(
        id = "r1", venueId = "v", confirmationCode = "X", cancelSecret = "s", status = ReservationStatus.CONFIRMED,
        channel = ReservationChannel.DASHBOARD, startsAt = "2026-11-20T16:00:00.000Z", endsAt = "2026-11-20T17:00:00.000Z",
        duration = 60, createdAt = "x", updatedAt = "x", customerId = customerId, guestName = guestName,
    )

    @Test fun `al editar la de un cliente, «Cliente» no abre nada y dice qué hacer`() {
        montar(guardada(customerId = "c1", guestName = null))
        rule.runOnIdle { vm.update { it.copy(customerName = "Ana Prueba") } }
        rule.onNodeWithText("Para cambiar de cliente, cancela esta ${vm.cosa} y agenda otra.").assertIsDisplayed()
        rule.onNodeWithText("Ana Prueba").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Buscar cliente").assertDoesNotExist()
        rule.onNodeWithText("Nombre del invitado").assertDoesNotExist()
    }

    @Test fun `al editar la de un invitado se corrigen sus datos, sin lista ni «Crear cliente»`() {
        montar(guardada(customerId = null, guestName = "Rosa"))
        rule.onNodeWithText("Rosa").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Teléfono (opcional)").assertExists()
        for (no in listOf("Buscar cliente", "Crear cliente", "Continuar como invitado")) rule.onNodeWithText(no).assertDoesNotExist()
        rule.onAllNodes(hasSetTextAction())[1].performTextInput("5500000000")
        rule.runOnIdle { assertEquals("5500000000", vm.draft.value.guestPhone) }
    }

    /** Sin nombre no se abría como invitado: con el renglón fijo no habría cómo ponerle uno, ni guardar nada. */
    @Test fun `una reserva sin cliente ni nombre pide el nombre`() {
        montar(guardada(customerId = null, guestName = null))
        rule.onNodeWithText("Escribe el nombre para poder guardar.").assertIsDisplayed()
        rule.onNodeWithText("Seleccionar cliente").performClick()
        rule.waitForIdle()
        rule.onAllNodes(hasSetTextAction())[0].performTextInput("Rosa")
        rule.runOnIdle { assertEquals(true to "Rosa", vm.draft.value.let { it.isGuest to it.guestName }) }
    }
}
