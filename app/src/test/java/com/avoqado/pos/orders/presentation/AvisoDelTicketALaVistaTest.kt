package com.avoqado.pos.orders.presentation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.orders.data.model.OrderPaymentInfo
import com.avoqado.pos.transactions.data.model.ResultadoDeReimpresion
import com.avoqado.pos.transactions.data.model.TonoDelAviso
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * hz:d97109a2:D2: en la tablet, el aviso («Ticket impreso», «Sin conexión…») va debajo de los botones de cada cobro y quedaba bajo el
 * borde: la cajera tocaba «Imprimir ticket de la venta» y no veía nada.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w900dp-h540dp-land")
class AvisoDelTicketALaVistaTest {

    @get:Rule val rule = createComposeRule()

    private var imprimiendo by mutableStateOf(false)
    private var aviso by mutableStateOf<ResultadoDeReimpresion?>(null)

    private fun pintar() = rule.setContent {
        AvoqadoTheme(darkTheme = true) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // Los productos y el total: el botón principal queda a la vista y lo de abajo no.
                Spacer(Modifier.height(440.dp))
                ImprimirTicketSection(
                    TicketDelPedido(
                        cobros = listOf(OrderPaymentInfo(id = "p1", amount = 45.0, method = "CASH"), OrderPaymentInfo(id = "p2", amount = 100.0, method = "CASH")),
                        imprimiendo = imprimiendo, aviso = aviso, onImprimir = {}, onImprimirVenta = { imprimiendo = true },
                    ),
                )
            }
        }
    }

    @Test
    fun `al imprimir se ve que esta imprimiendo y luego su resultado sin deslizar`() {
        pintar()
        rule.onNodeWithText("Imprimir ticket de la venta").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Imprimiendo ticket…").assertIsDisplayed()

        aviso = ResultadoDeReimpresion("Sin conexión. Imprime el ticket cuando vuelva el internet.", TonoDelAviso.AVISO)
        imprimiendo = false
        rule.waitForIdle()
        rule.onNodeWithText("Sin conexión. Imprime el ticket cuando vuelva el internet.").assertIsDisplayed()
    }

    @Test
    fun `volver a la cuenta con un aviso viejo no mueve la pantalla`() {
        aviso = ResultadoDeReimpresion("Ticket impreso", TonoDelAviso.EXITO)
        pintar()
        rule.onNodeWithText("Ticket impreso").assertExists().assertIsNotDisplayed()
    }
}
