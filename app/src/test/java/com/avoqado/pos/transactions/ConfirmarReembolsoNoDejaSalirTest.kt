package com.avoqado.pos.transactions

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.transactions.data.PendingRefund
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.presentation.TransactionDetailPanel
import com.avoqado.pos.transactions.presentation.TransactionsViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:801a9cf9:D2: «Confirmar estado» se toca en el detalle, también cuando la venta no abrió: hasta saber cómo quedó no se sale. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class ConfirmarReembolsoNoDejaSalirTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @After fun soltar() { PantallaDelPos.guardandoAlta.value = false }

    @Test fun `mientras se confirma cubre la pantalla, y el que sale de la hoja lo cubre ella`() {
        val enCamino = MutableStateFlow<PendingRefund?>(null)
        val enLaHoja = MutableStateFlow(false)
        val modelo = mockk<TransactionsViewModel>(relaxed = true) {
            every { selectedTransaction } returns MutableStateFlow<Transaction?>(null)
            every { isLoadingDetail } returns MutableStateFlow(false)
            every { detalleNoDisponible } returns MutableStateFlow<String?>("No se pudo abrir esta venta.")
            every { reembolsoPendiente } returns enCamino
            every { avisoDeReembolso } returns MutableStateFlow<String?>(null)
            every { reembolsoEnCamino } returns enCamino
            every { issueRefundSheetVisible } returns enLaHoja
        }
        rule.setContent { AvoqadoTheme { TransactionDetailPanel(modelo) } }
        val texto = rule.onNodeWithText("Confirmando el reembolso de $300.00…")
        texto.assertDoesNotExist()

        enCamino.value = PendingRefund("venue", "payment", "{}", "llave", "Ana", importeCents = 30000)
        rule.waitForIdle()
        texto.assertIsDisplayed()
        assertTrue("ni las pestañas ni la persona cambian", PantallaDelPos.guardandoAlta.value)

        enLaHoja.value = true
        rule.waitForIdle()
        texto.assertDoesNotExist()

        enLaHoja.value = false
        enCamino.value = null
        rule.waitForIdle()
        texto.assertDoesNotExist()
        assertFalse(PantallaDelPos.guardandoAlta.value)
    }
}
