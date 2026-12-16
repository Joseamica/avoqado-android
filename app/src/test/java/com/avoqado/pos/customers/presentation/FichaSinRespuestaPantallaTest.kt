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
    private val vm = mockk<CustomerCreditsViewModel>(relaxed = true) {
        every { balances } returns saldo
        every { isLoading } returns MutableStateFlow(false)
        every { busyBalanceId } returns MutableStateFlow(null)
        every { loadError } returns fallo
        every { canManageCustomers } returns false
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
}
