package com.avoqado.pos.customers.presentation

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.avoqado.pos.articles.data.ResultadoDeCanje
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

private const val YA = "Lupita ya descontó 1 de Yoga a las 9:55 a.m. Quedan 2."
private const val SE_DESCONTARA = "Se descontará 1 de Yoga. Esta acción no se puede deshacer."

/** hz:16b4e757:D3: la ventana «Canjear crédito» se queda hasta saber cómo terminó, en la ficha y en el carrito. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CanjearCreditoPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val yoga = CreditBalanceItem("saldo-1", "p1", 5, 3, CreditBalanceProduct(name = "Yoga"))
    private val saldo = MutableStateFlow(listOf(CreditPurchaseBalance(id = "compra-1", itemBalances = listOf(yoga))))
    private val enviando = MutableStateFlow<String?>(null)
    private val resultado = MutableStateFlow<ResultadoDeCanje?>(null)
    private val fallo = MutableStateFlow(false)
    private val vm = mockk<CustomerCreditsViewModel>(relaxed = true) {
        every { balances } returns saldo
        every { isLoading } returns MutableStateFlow(false)
        every { busyBalanceId } returns enviando
        every { ultimoCanje } returns resultado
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

    /** Una persona tarda más que el segundo toque de un doble toque en leer la pregunta. */
    private fun leerla() {
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(600)
    }

    private fun recorrer() {
        rule.onNodeWithText("Canjear").performClick()
        verify(exactly = 1) { vm.abrirCanje() }
        rule.onNodeWithText(SE_DESCONTARA).assertIsDisplayed()
        rule.onAllNodesWithText("Canjear").onLast().performClick()
        verify(exactly = 1) { vm.redeem("saldo-1", "ana", any()) }

        // Mientras envía no se cierra: quien la cerraba no se enteraba de cómo terminó.
        enviando.value = "saldo-1"
        rule.onNodeWithContentDescription("Cerrar").performClick()
        rule.onNodeWithText("Canjear crédito").assertIsDisplayed()

        // En la duda sigue abierta y lo dice, aunque al releer la lista haya quedado vacía o no se haya podido leer.
        enviando.value = null
        resultado.value = ResultadoDeCanje.SinConfirmar
        saldo.value = emptyList()
        rule.onNodeWithText(CANJE_SIN_CONFIRMAR).assertIsDisplayed()
        // Codex código r8 #2: ese crédito pudo ya descontarse; decir a la vez que «se descontará» confunde.
        rule.onNodeWithText(SE_DESCONTARA).assertDoesNotExist()
        fallo.value = true
        rule.onNodeWithText(CANJE_SIN_CONFIRMAR).assertIsDisplayed()
        rule.onNodeWithText("Canjear").performClick()
        verify(exactly = 2) { vm.redeem("saldo-1", "ana", any()) }

        resultado.value = ResultadoDeCanje.SinRed
        rule.onNodeWithText(CANJE_SIN_RED).assertIsDisplayed()
        rule.onNodeWithText(SE_DESCONTARA).assertIsDisplayed()
        resultado.value = ResultadoDeCanje.Error("Los créditos han expirado")
        rule.onNodeWithText("Los créditos han expirado").assertIsDisplayed()
        rule.onNodeWithText(SE_DESCONTARA).assertDoesNotExist()

        // «¿Es otro?»: en lugar de la ventana, no encima.
        rule.mainClock.autoAdvance = false
        resultado.value = ResultadoDeCanje.Repetido(YA, "mov-1")
        rule.mainClock.advanceTimeBy(440)
        rule.onNodeWithText("¿Es otro?").assertIsDisplayed()
        rule.onNodeWithText(YA).assertIsDisplayed()
        rule.onNodeWithText("Canjear crédito").assertDoesNotExist()

        // El segundo toque de un doble toque no la contesta, caiga donde caiga: hasta medio segundo después de que SE VE (cada toque gasta un cuadro).
        rule.onNodeWithText("Sí, canjear otro").performClick()
        rule.onNodeWithText("No, ya quedó").performClick()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        verify(exactly = 0) { vm.siEsOtro(any(), any(), any(), any()) }
        rule.onNodeWithText("¿Es otro?").assertIsDisplayed()

        leerla()
        // Codex código r14: si ya llegó otra pregunta y la pantalla todavía no la pinta, el «Sí» es sobre la que se leyó.
        rule.mainClock.autoAdvance = false
        resultado.value = ResultadoDeCanje.Repetido(YA, "mov-2")
        rule.onNodeWithText("Sí, canjear otro").performSemanticsAction(SemanticsActions.OnClick) // sin dejar pasar un cuadro
        verify(exactly = 1) { vm.siEsOtro(ResultadoDeCanje.Repetido(YA, "mov-1"), "saldo-1", "ana", any()) }
        // Y la nueva empieza de cero: tampoco la contesta el segundo toque.
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithText("Sí, canjear otro").performClick()
        verify(exactly = 1) { vm.siEsOtro(any(), any(), any(), any()) }
        leerla()
        rule.onNodeWithText("No, ya quedó").performClick()
        rule.onNodeWithText("¿Es otro?").assertDoesNotExist()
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

    @Test fun `hecho cierra la ventana, venga de Canjear o del si`() {
        every { vm.redeem(any(), any(), any()) } answers { thirdArg<() -> Unit>()() }
        every { vm.siEsOtro(any(), any(), any(), any()) } answers { lastArg<() -> Unit>()() }
        rule.setContent { CartCreditsCard("ana", vm) }
        rule.onNodeWithText("Canjear").performClick()
        rule.onAllNodesWithText("Canjear").onLast().performClick()
        rule.onNodeWithText("Canjear crédito").assertDoesNotExist()

        rule.onNodeWithText("Canjear").performClick()
        resultado.value = ResultadoDeCanje.Repetido(YA, "mov-1")
        leerla()
        rule.onNodeWithText("Sí, canjear otro").performClick()
        rule.onNodeWithText("¿Es otro?").assertDoesNotExist()
    }
}
