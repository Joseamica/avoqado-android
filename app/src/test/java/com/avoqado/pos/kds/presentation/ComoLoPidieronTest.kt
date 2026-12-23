package com.avoqado.pos.kds.presentation

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:f9598584:D1 (Codex r1 #7): dos «1 × Flan» del mismo tiempo se distinguen por sus extras y su nota. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ComoLoPidieronTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `la hoja de liberar dice los extras y la nota, y nada si no hay`() {
        val flan = PreparationLine("a", productName = "Flan", quantity = 1, preparation = PreparationCounts(HELD = 1))
        compose.setContent { AvoqadoTheme { androidx.compose.foundation.layout.Column {
            ComoLoPidieron(flan)
            ComoLoPidieron(flan.copy(id = "b", modifiers = listOf("Con helado"), notes = "sin caramelo"))
        } } }
        compose.onNodeWithText("Con helado").assertExists()
        compose.onAllNodesWithText("Nota: ", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Nota: sin caramelo").assertExists()
    }
}
