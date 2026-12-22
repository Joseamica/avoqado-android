package com.avoqado.pos.customers.presentation

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.articles.data.model.CreditBalanceItem
import com.avoqado.pos.articles.data.model.CreditBalanceProduct
import com.avoqado.pos.articles.data.model.CreditPurchaseBalance
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.pos.presentation.cart.CartCreditsCard
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val SE_DESCUENTA = "Se descontará 1 de Yoga. Esta acción no se puede deshacer."

/** hz:16b4e757:D3: la ventana «Canjear crédito» se queda hasta saber cómo terminó, en la ficha y en el carrito. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CanjearCreditoPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val saldo = MutableStateFlow(
        listOf(CreditPurchaseBalance(id = "compra-1", itemBalances = listOf(CreditBalanceItem("saldo-1", "p1", 5, 1, CreditBalanceProduct(name = "Yoga"))))),
    )
    private val enviando = MutableStateFlow<String?>(null)
    private val aviso = MutableStateFlow<AvisoDeCanje?>(null)
    private val fallo = MutableStateFlow(false)
    private val vm = mockk<CustomerCreditsViewModel>(relaxed = true) {
        every { balances } returns saldo
        every { isLoading } returns MutableStateFlow(false)
        every { busyBalanceId } returns enviando
        every { avisoDeCanje } returns aviso
        every { loadError } returns fallo
        every { canSell } returns true
        every { canRedeem } returns true
        every { puedeVerSaldo } returns true
        every { packs } returns MutableStateFlow(emptyList())
        every { lista } returns MutableStateFlow(CustomerCreditsViewModel.Lista.LEIDA)
        every { sellingPackId } returns MutableStateFlow(null)
        every { avisoDeVenta } returns MutableStateFlow(null)
        every { paquetesEnSuMaximo } returns MutableStateFlow(null)
    }

    private fun recorrer() {
        rule.onNodeWithText("Canjear").performClick()
        verify(exactly = 1) { vm.abrirCanje("saldo-1") }
        rule.onNodeWithText("Canjear crédito").assertIsDisplayed()
        rule.onNodeWithText(SE_DESCUENTA).assertIsDisplayed()
        rule.onAllNodesWithText("Canjear").onLast().performClick()
        verify(exactly = 1) { vm.redeem("saldo-1", "ana", any()) }

        // Mientras envía no se cierra, y no enseña lo del intento anterior.
        enviando.value = "saldo-1"
        aviso.value = AvisoDeCanje(CANJE_SIN_CONFIRMAR)
        rule.onNodeWithText("Canjear crédito").assertIsDisplayed()
        rule.onNodeWithText(CANJE_SIN_CONFIRMAR).assertDoesNotExist()

        // En la duda sigue abierta y lo dice, aunque al releer la lista haya quedado vacía o no se haya podido leer.
        enviando.value = null
        saldo.value = emptyList()
        rule.onNodeWithText(CANJE_SIN_CONFIRMAR).assertIsDisplayed()
        rule.onNodeWithText(SE_DESCUENTA).assertDoesNotExist()   // ese toque no descuenta otro
        fallo.value = true
        rule.onNodeWithText(CANJE_SIN_CONFIRMAR).assertIsDisplayed()
        rule.onNodeWithText("Canjear").performClick()
        verify(exactly = 2) { vm.redeem("saldo-1", "ana", any()) }
    }

    @Test fun `P1 en la ficha del cliente`() {
        rule.setContent { CustomerCreditsSection(Customer(id = "ana", firstName = "Ana"), vm) }
        recorrer()
    }

    @Test fun `P1 en el carrito`() {
        rule.setContent { CartCreditsCard("ana", vm) }
        recorrer()
    }

    @Test fun `hecho cierra la ventana`() {
        every { vm.redeem(any(), any(), any()) } answers { thirdArg<() -> Unit>()() }
        rule.setContent { CartCreditsCard("ana", vm) }
        rule.onNodeWithText("Canjear").performClick()
        rule.onAllNodesWithText("Canjear").onLast().performClick()
        rule.onNodeWithText("Canjear crédito").assertDoesNotExist()
    }
}
