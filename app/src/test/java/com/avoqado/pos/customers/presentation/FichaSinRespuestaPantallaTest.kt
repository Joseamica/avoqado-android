package com.avoqado.pos.customers.presentation

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.articles.data.model.CreditPurchaseBalance
import com.avoqado.pos.customers.data.model.Customer
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:1f4cd856:D2: sin red, la ficha decía «Sin paquetes activos» de una clienta que sí tenía. La CAJERA podía cobrarle otro paquete o
 * negarle su clase. «No se pudo leer» y «no tiene» son dos cosas distintas y se dicen distinto.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FichaSinRespuestaPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val fallo = MutableStateFlow(false)
    private val saldo = MutableStateFlow(emptyList<CreditPurchaseBalance>())
    private val lista = MutableStateFlow(CustomerCreditsViewModel.Lista.CARGANDO)
    private val vm = mockk<CustomerCreditsViewModel>(relaxed = true) {
        every { balances } returns saldo
        every { isLoading } returns MutableStateFlow(false)
        every { busyBalanceId } returns MutableStateFlow(null)
        every { loadError } returns fallo
        every { canSell } returns true
        every { canRedeem } returns true
        every { puedeVerSaldo } returns true
        every { packs } returns MutableStateFlow(emptyList())
        every { lista } returns this@FichaSinRespuestaPantallaTest.lista
        every { sellingPackId } returns MutableStateFlow(null)
        every { avisoDeVenta } returns MutableStateFlow(null)
        every { paquetesEnSuMaximo } returns MutableStateFlow(null)
    }

    private fun pintar() = rule.setContent { CustomerCreditsSection(Customer(id = "ana", firstName = "Ana"), vm) }

    @Test
    fun `P1 si no se pudieron leer sus paquetes no dice que no tiene, y deja reintentar`() {
        fallo.value = true
        pintar()

        rule.onNodeWithText("Sin paquetes activos").assertDoesNotExist()
        rule.onNodeWithText(PAQUETES_SIN_LEER).assertExists()
        rule.onNodeWithText("Reintentar").performClick()

        verify(exactly = 2) { vm.load("ana") }   // al abrir la ficha y al tocar «Reintentar»
    }

    @Test
    fun `si el servidor contesta que no tiene, lo sigue diciendo`() {
        pintar()

        rule.onNodeWithText("Sin paquetes activos").assertExists()
        rule.onNodeWithText("Reintentar").assertDoesNotExist()
    }

    /** hz:b81d3c03:D3: visto en la D3 (17-dic) con el ANFITRIÓN: decía «revisa la conexión» y era su puesto. */
    @Test
    fun `P1 sin permiso de ver membresias dice que es su puesto, no la conexion`() {
        every { vm.puedeVerSaldo } returns false
        fallo.value = true   // aunque algo hubiera marcado fallo, manda el puesto
        pintar()

        rule.onNodeWithText(MEMBRESIAS_SIN_PERMISO).assertExists()
        rule.onNodeWithText(PAQUETES_SIN_LEER).assertDoesNotExist()
        rule.onNodeWithText("Sin paquetes activos").assertDoesNotExist()
        rule.onNodeWithText("Reintentar").assertDoesNotExist()
    }

    /** hz:b81d3c03:D3 (Codex r1 #2): en el CARRITO, sin permiso de ver, la tarjeta lo dice en vez de desaparecer. */
    @Test
    fun `P2 el carrito dice que el puesto no puede ver membresias`() {
        every { vm.puedeVerSaldo } returns false
        rule.setContent { com.avoqado.pos.pos.presentation.cart.CartCreditsCard("ana", vm) }

        rule.onNodeWithText(MEMBRESIAS_SIN_PERMISO).assertExists()
        rule.onNodeWithText("No se pudieron cargar los créditos del cliente. Toca para reintentar.").assertDoesNotExist()
    }

    /** Visto en la D3 (16-dic): sin red, «Vender paquete» decía que el negocio no tiene ninguno. */
    @Test
    fun `P1 Vender paquete sin poder leer la lista tampoco dice que no hay`() {
        pintar()
        rule.onNodeWithText("Vender paquete").performClick()
        rule.onNodeWithText("Cargando paquetes…").assertExists()

        lista.value = CustomerCreditsViewModel.Lista.FALLO
        rule.waitForIdle()
        rule.onNodeWithText("No hay paquetes disponibles").assertDoesNotExist()
        rule.onNodeWithText(LISTA_SIN_LEER).assertExists()
        rule.onNodeWithText("Reintentar").performClick()
        verify(exactly = 2) { vm.abrirVenta("ana") }   // al abrir la ventana y al tocar «Reintentar»

        lista.value = CustomerCreditsViewModel.Lista.SIN_PERMISO
        rule.waitForIdle()
        rule.onNodeWithText("No hay paquetes disponibles").assertDoesNotExist()
        rule.onNodeWithText("Tu puesto no tiene permiso para ver los paquetes.").assertExists()

        lista.value = CustomerCreditsViewModel.Lista.LEIDA
        rule.waitForIdle()
        rule.onNodeWithText("No hay paquetes disponibles").assertExists()
    }
}
