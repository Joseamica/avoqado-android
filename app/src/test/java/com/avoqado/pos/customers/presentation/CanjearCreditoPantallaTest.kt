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

private fun seDescuenta(cuenta: String) = "Se descontará 1 de Yoga ($cuenta). Esta acción no se puede deshacer."
private val SE_DESCUENTA = seDescuenta("quedan 3")

/** hz:16b4e757:D3: la ventana «Canjear crédito» se queda hasta saber cómo terminó, en la ficha y en el carrito. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CanjearCreditoPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val yoga = CreditBalanceItem("saldo-1", "p1", 5, 3, CreditBalanceProduct(name = "Yoga"))
    private val saldo = MutableStateFlow(listOf(CreditPurchaseBalance(id = "compra-1", itemBalances = listOf(yoga))))
    private val enviando = MutableStateFlow<String?>(null)
    private val aviso = MutableStateFlow(AvisoDeCanje())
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
        every { abrirCanje(any()) } answers { aviso.value = AvisoDeCanje(quedan = firstArg<CreditBalanceItem>().remainingQuantity) }
    }

    private fun recorrer() {
        rule.onNodeWithText("Canjear").performClick()
        verify(exactly = 1) { vm.abrirCanje(yoga) }
        rule.onNodeWithText("Canjear crédito").assertIsDisplayed()
        rule.onNodeWithText(SE_DESCUENTA).assertIsDisplayed()
        rule.onAllNodesWithText("Canjear").onLast().performClick()
        verify(exactly = 1) { vm.redeem("saldo-1", "ana", any()) }

        // Mientras envía no se cierra, y no enseña el «no» del intento anterior.
        enviando.value = "saldo-1"
        aviso.value = AvisoDeCanje(texto = "No tienes permiso", esError = true)
        rule.onNodeWithText("Canjear crédito").assertIsDisplayed()
        rule.onNodeWithText("No tienes permiso").assertDoesNotExist()

        // Terminando uno en duda, tampoco mientras envía dice que va a descontar otro (Codex r1 #7).
        aviso.value = AvisoDeCanje(enDuda = true, texto = "No tienes permiso", esError = true)
        rule.onNodeWithText(CANJE_SIN_CONFIRMAR).assertIsDisplayed()
        rule.onNodeWithText(SE_DESCUENTA).assertDoesNotExist()
        enviando.value = null
        rule.onNodeWithText("No tienes permiso").assertIsDisplayed()

        // En la duda sigue abierta y lo dice, aunque al releer la lista haya quedado vacía o no se haya podido leer.
        saldo.value = emptyList()
        rule.onNodeWithText(CANJE_SIN_CONFIRMAR).assertIsDisplayed()
        rule.onNodeWithText(SE_DESCUENTA).assertDoesNotExist()   // ese toque no descuenta otro
        fallo.value = true
        rule.onNodeWithText(CANJE_SIN_CONFIRMAR).assertIsDisplayed()
        rule.onNodeWithText("Canjear").performClick()
        verify(exactly = 2) { vm.redeem("saldo-1", "ana", any()) }

        // El SERVIDOR dijo que ya quedaba otro número: la ventana lo enseña aunque la lista siga sin leerse.
        aviso.value = AvisoDeCanje(quedan = 1, texto = "Este saldo cambió", esError = true)
        rule.onNodeWithText(seDescuenta("queda 1")).assertIsDisplayed()
    }

    @Test fun `P1 en la ficha del cliente`() {
        rule.setContent { CustomerCreditsSection(Customer(id = "ana", firstName = "Ana"), vm) }
        recorrer()
    }

    @Test fun `P1 en el carrito`() {
        rule.setContent { CartCreditsCard("ana", vm) }
        recorrer()
    }

    @Test fun `un Ilimitado dice cuantos usos lleva, y ya anulado no ensena su numero por dentro`() {
        val ilimitado = CreditBalanceItem("saldo-9", "p1", 99_999, 99_995, CreditBalanceProduct(name = "Yoga"), unlimited = true)
        saldo.value = listOf(CreditPurchaseBalance(id = "compra-9", itemBalances = listOf(ilimitado)))
        rule.setContent { CartCreditsCard("ana", vm) }
        rule.onNodeWithText("Canjear").performClick()
        rule.onNodeWithText("Se registrará 1 uso del Ilimitado de Yoga (lleva 4). Esta acción no se puede deshacer.").assertIsDisplayed()
        aviso.value = AvisoDeCanje(quedan = 0, texto = "Este paquete cambió", esError = true)
        rule.onNodeWithText("Se registrará 1 uso del Ilimitado de Yoga. Esta acción no se puede deshacer.").assertIsDisplayed()
    }

    @Test fun `hecho cierra la ventana`() {
        every { vm.redeem(any(), any(), any()) } answers { thirdArg<() -> Unit>()() }
        rule.setContent { CartCreditsCard("ana", vm) }
        rule.onNodeWithText("Canjear").performClick()
        rule.onAllNodesWithText("Canjear").onLast().performClick()
        rule.onNodeWithText("Canjear crédito").assertDoesNotExist()
    }
}
