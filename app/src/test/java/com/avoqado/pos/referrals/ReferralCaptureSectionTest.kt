package com.avoqado.pos.referrals

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.referrals.domain.model.ValidationResult
import com.avoqado.pos.referrals.presentation.ReferralCaptureSection
import com.avoqado.pos.referrals.presentation.ReferralCaptureUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:f0195707:D2: la tarjeta «¿Te recomendó alguien?» no le ofrece a la cajera una salida que no existe. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReferralCaptureSectionTest {
    @get:Rule val compose = createComposeRule()

    private var otroCodigo = 0

    private fun tarjeta(estado: ReferralCaptureUiState, enLaCuenta: Boolean = true) = compose.setContent {
        AvoqadoTheme {
            ReferralCaptureSection(
                code = "ANA-2026", uiState = estado, customerSelected = true,
                onCodeChange = {}, onValidate = {}, onClear = { otroCodigo++ }, descuentoEnLaCuenta = enLaCuenta,
            )
        }
    }

    @Test
    fun `cliente que ya compro - dice que es para la primera compra y deja intentar otro codigo`() {
        tarjeta(ReferralCaptureUiState.Invalid(ValidationResult.Reason.EXISTING_CUSTOMER))

        compose.onNodeWithText("El código es para la primera compra de un cliente.").assertExists()
        compose.onAllNodesWithText("manager", substring = true, ignoreCase = true).assertCountEquals(0)
        compose.onAllNodesWithText("Forzar", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Intentar otro código").assertIsEnabled().performClick()
        assertEquals(1, otroCodigo)
    }

    @Test
    fun `codigo valido - dice cuanto descuento se aplico`() {
        tarjeta(ReferralCaptureUiState.Valid("Ana", 15))

        compose.onNodeWithText("Referido por Ana").assertExists()
        compose.onNodeWithText("Se aplicó 15% de descuento").assertExists()
    }

    @Test
    fun `otro descuento lo reemplazo - sigue referido pero no dice que se aplico`() {
        tarjeta(ReferralCaptureUiState.Valid("Ana", 15), enLaCuenta = false)

        compose.onNodeWithText("Referido por Ana").assertExists()
        compose.onAllNodesWithText("Se aplicó", substring = true).assertCountEquals(0)
    }
}
