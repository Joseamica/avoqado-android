package com.avoqado.pos.reservations.presentation.create.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.presentation.create.CreateReservationViewModel
import com.avoqado.pos.tables.data.TablesRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** hz:94a235df:D13: «Crear cliente» de una reserva se cerraba con el alta en curso: el cliente quedaba elegido igual y un fallo no se veía. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class CrearClienteDeReservaGuardandoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val respuesta = CompletableDeferred<Result<Customer>>()
    private var abierto by mutableStateOf(true)
    private lateinit var vm: CreateReservationViewModel

    private fun montar() {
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
        val guardado: SecureStorage = mockk(relaxed = true)
        every { guardado.venueTimezone } returns "America/Mexico_City"
        rule.runOnUiThread {
            vm = CreateReservationViewModel(reservas, clientes, productos, mesas, personal, mockk(relaxed = true), guardado, SavedStateHandle())
        }
        rule.setContent {
            AvoqadoTheme { if (abierto) CustomerQuickCreateSheet(viewModel = vm, onDismiss = { abierto = false }) }
        }
        rule.waitForIdle()
    }

    private fun tocarCrear() {
        val campos = rule.onAllNodes(hasSetTextAction())
        campos[0].performTextInput("Ana")
        campos[3].performTextInput("ana@ejemplo.com")
        rule.onNodeWithText("Crear").performClick()
        rule.waitForIdle()
        assertTrue("el alta va en camino", vm.isCreatingCustomer.value)
    }

    private fun contestar(resultado: Result<Customer>) {
        rule.runOnIdle { respuesta.complete(resultado) }
        rule.waitForIdle()
    }

    private val salidas = listOf<Pair<String, () -> Unit>>(
        "la X" to { rule.onNodeWithContentDescription("Cerrar").performClick() },
        "tocar fuera" to {
            rule.onNode(isRoot() and hasAnyDescendant(hasContentDescription("Cerrar"))).performTouchInput { click(Offset(10f, height / 2f)) }
        },
        "atrás" to { rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() } },
    )

    private fun noSaleCon(cual: Int) {
        montar()
        tocarCrear()
        val (nombre, salir) = salidas[cual]
        salir()
        rule.waitForIdle()
        assertTrue("$nombre lo cerró mientras guardaba", abierto)
        rule.onNodeWithText("Crear cliente").assertIsDisplayed()
    }

    @Test fun `la X no lo cierra mientras guarda`() = noSaleCon(0)
    @Test fun `tocar fuera no lo cierra mientras guarda`() = noSaleCon(1)
    @Test fun `atras no lo cierra mientras guarda`() = noSaleCon(2)

    @Test fun `al salir bien se cierra solo y el cliente queda elegido`() {
        montar()
        tocarCrear()
        contestar(Result.success(Customer(id = "c1", firstName = "Ana")))
        assertFalse(abierto)
        assertEquals("c1", vm.draft.value.customerId)
    }

    @Test fun `si falla se ve el motivo y ya se puede cerrar`() {
        montar()
        tocarCrear()
        salidas.forEach { it.second(); rule.waitForIdle() }
        contestar(Result.failure(IllegalStateException("Ese correo ya existe")))
        assertTrue(abierto)
        rule.onNodeWithText("Ese correo ya existe").assertIsDisplayed()
        salidas[0].second()
        rule.waitForIdle()
        assertFalse(abierto)
    }

    @Test fun `sin guardar las tres salidas lo cierran`() {
        montar()
        salidas.forEach { (nombre, salir) ->
            rule.runOnIdle { abierto = true }
            rule.waitForIdle()
            salir()
            rule.waitForIdle()
            assertFalse("$nombre no lo cerró", abierto)
        }
    }
}
