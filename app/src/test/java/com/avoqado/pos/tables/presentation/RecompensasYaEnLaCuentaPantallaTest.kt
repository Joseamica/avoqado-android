package com.avoqado.pos.tables.presentation

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.CustomerLoyalty
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:4df35876:D1 (Codex r4 #1): un canje cuya respuesta se perdió sí entró. Al volver, «Recompensas» enseña ese descuento antes de dejar
 * canjear otra vez: quien repite lo hace viéndolo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RecompensasYaEnLaCuentaPantallaTest {
    @get:Rule val compose = createComposeRule()

    private val saldo = CustomerLoyalty(
        customerId = "ana", customerName = "Ana", active = true, balance = 500, redemptionRate = 0.01, minPointsRedeem = 100,
        balanceValue = 5.0, maxRedeemablePoints = 500, maxRedeemableValue = 5.0, canRedeem = true,
    )

    private fun pintar(leido: CustomerLoyalty?, aplicados: List<AppliedOrderDiscount>) = compose.setContent { AvoqadoTheme {
        RewardsDialog(leido, motivo = null, aviso = null, enLinea = true, onDismiss = {}, onRedeem = { _, _ -> }, aplicados = aplicados)
    } }

    @Test fun `el canje que ya entró se ve junto a Canjear`() {
        pintar(saldo, listOf(AppliedOrderDiscount("d1", "Recompensas — 500 puntos", 5.0), AppliedOrderDiscount("d2", "Cumpleaños", 10.0)))
        compose.onNodeWithText("Ya en la cuenta: Recompensas — 500 puntos (−\$5.00), Cumpleaños (−\$10.00)").assertExists()
        compose.onNodeWithText("Canjear").assertIsEnabled()
    }

    @Test fun `sin descuentos no dice nada`() {
        pintar(saldo, emptyList())
        compose.onNodeWithText("Ya en la cuenta", substring = true).assertDoesNotExist()
    }

    @Test fun `mientras se lee la cuenta no enseña descuentos que pueden ser viejos`() {
        pintar(null, listOf(AppliedOrderDiscount("d1", "Recompensas — 500 puntos", 5.0)))
        compose.onNodeWithText("Ya en la cuenta", substring = true).assertDoesNotExist()
    }
}
