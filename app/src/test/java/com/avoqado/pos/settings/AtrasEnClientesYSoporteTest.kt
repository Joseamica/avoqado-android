package com.avoqado.pos.settings

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.presentation.BorradorDeCliente
import com.avoqado.pos.customers.presentation.CustomerCreditsViewModel
import com.avoqado.pos.customers.presentation.CustomerStampsViewModel
import com.avoqado.pos.customers.presentation.CustomersScreen
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.customers.presentation.EstadoDeSellos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.settings.presentation.SupportScreen
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:94a235df:D10: en «Más › Clientes» y «Más › Soporte» nadie atendía «Atrás»: se iba a otra pestaña en vez de hacer lo de la flecha. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class AtrasEnClientesYSoporteTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var salidas = 0
    private var alFondo = 0
    private var formulario by mutableStateOf(false)
    private val guardando = MutableStateFlow(false)
    private var alta by mutableStateOf<Long?>(null)

    private fun montar(pantalla: @Composable () -> Unit) {
        rule.activity.runOnUiThread {
            rule.activity.onBackPressedDispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { alFondo++ }   // en la app: el «atrás» de la pestaña «Más»
            })
        }
        rule.setContent { AvoqadoTheme { pantalla() } }
        rule.waitForIdle()
    }

    private fun clientes(tableta: Boolean) {
        val vm = mockk<CustomersViewModel>(relaxed = true) {
            every { customers } returns MutableStateFlow(listOf(Customer(id = "c1", firstName = "Ana", lastName = "Ruiz")))
            every { isLoading } returns MutableStateFlow(false)
            every { avisoDeGuardados } returns MutableStateFlow(null)
            every { avisoDeMasResultados } returns MutableStateFlow(null)
            every { avisoSinPermiso } returns MutableStateFlow(null)
            every { clienteEliminado } returns MutableStateFlow(null)
            every { clienteEnEdicion } returns MutableStateFlow(null)
            every { isSaving } returns guardando
            every { altaTerminada } returns MutableStateFlow(null)
            every { borrador } returns BorradorDeCliente()
            every { formularioAbierto } answers { formulario }
            every { cerrarFormulario() } answers { formulario = false }
            every { altaDelFormulario } answers { alta }
        }
        // La ficha pide sellos y membresías con hiltViewModel(): aquí ya están puestos, sin Hilt.
        val sellos = mockk<CustomerStampsViewModel>(relaxed = true) {
            every { estado } returns MutableStateFlow(EstadoDeSellos.Oculto)
            every { resultado } returns MutableStateFlow(null)
            every { ajusteAbierto } returns MutableStateFlow(null)
            every { guardando } returns MutableStateFlow(false)
        }
        val membresias = mockk<CustomerCreditsViewModel>(relaxed = true) {
            every { balances } returns MutableStateFlow(emptyList())
            every { isLoading } returns MutableStateFlow(false)
            every { busyBalanceId } returns MutableStateFlow(null)
            every { loadError } returns MutableStateFlow(false)
        }
        val dueno = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        val puestos = ViewModelProvider(dueno, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = listOf(sellos, membresias).first(modelClass::isInstance) as T
        })
        puestos["sellos-del-cliente-c1", CustomerStampsViewModel::class.java]
        puestos[CustomerCreditsViewModel::class.java]
        montar {
            CompositionLocalProvider(LocalViewModelStoreOwner provides dueno) {
                CustomersScreen(isTablet = tableta, onDismiss = { salidas++ }, viewModel = vm)
            }
        }
    }

    private fun atras() {
        rule.waitForIdle()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun comprobar(salidasEsperadas: Int) {
        assertEquals(salidasEsperadas, salidas)
        assertEquals("«atrás» no llega a la pestaña", 0, alFondo)
    }

    @Test fun `en telefono atras regresa del detalle a la lista y de la lista a Mas`() {
        clientes(tableta = false)
        rule.onNodeWithText("Ana Ruiz").performClick()
        rule.onNodeWithText("Editar").assertExists()

        atras()
        rule.onNodeWithText("Editar").assertDoesNotExist()
        comprobar(0)

        atras()
        comprobar(1)
    }

    @Test fun `en tableta atras hace lo de la flecha, sale de Clientes`() {
        clientes(tableta = true)
        rule.onNodeWithText("Ana Ruiz").performClick()
        atras()
        comprobar(1)
    }

    @Test fun `en Crear cliente atras cierra solo el formulario, y mientras guarda no hace nada`() {
        clientes(tableta = true)
        rule.runOnIdle { formulario = true; alta = 1L; guardando.value = true }
        atras()
        assertEquals("sigue el formulario", true, formulario)
        comprobar(0)

        rule.runOnIdle { guardando.value = false }
        atras()
        assertEquals(false, formulario)
        comprobar(0)
    }

    @Test fun `en telefono atras regresa de la seccion de Soporte a la lista y de ahi a Mas`() {
        montar { SupportScreen(isTablet = false, onDismiss = { salidas++ }) }
        rule.onNodeWithText("Tutoriales").performClick()
        rule.onNodeWithText("Atención al cliente").assertDoesNotExist()

        atras()
        rule.onNodeWithText("Atención al cliente").assertExists()
        comprobar(0)

        atras()
        comprobar(1)
    }

    @Test fun `en tableta atras sale de Soporte, como su flecha`() {
        montar { SupportScreen(isTablet = true, onDismiss = { salidas++ }) }
        atras()
        comprobar(1)
    }
}
