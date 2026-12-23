package com.avoqado.pos.designsystem.components

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.cashdrawer.presentation.PERMISO_RETIRAR
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.dactilar.ajustes.PaginaDelLectorViewModel
import com.avoqado.pos.dactilar.ajustes.TextosDelLector
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:a3cf9914:D28 (r3 #9): en pantalla, un código sin el permiso deja ver qué no autoriza, el renglón de lo que se autoriza sigue
 * igual y el PIN queda vacío (el aviso sólo se pinta con el PIN vacío y «Autorizar» se apaga).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TecladoRechazoEnPantallaTest {

    @get:Rule val rule = createComposeRule()

    private fun teclearYAutorizar() {
        listOf("1", "2", "3", "4").forEach { rule.onNodeWithText(it).performClick() }
        rule.onNodeWithText("Autorizar").performClick()
        rule.waitForIdle()
    }

    @Test
    fun `retiro con un codigo sin el permiso dice que no autoriza retirar y conserva su renglon`() {
        // Como lo arma la caja: la etiqueta del retiro va en el renglón, el permiso es el del retiro.
        val etiqueta = "Retiro de \$5,000.00 · Bajada"
        rule.setContent {
            ManagerOverrideSheet(
                prompt = ManagerOverrideCoordinator.Prompt(id = 1, permission = PERMISO_RETIRAR, actionLabel = etiqueta),
                venueId = null,
                onSubmit = { _, _ -> OverrideResult.Insufficient },
                onDismiss = {},
                title = "Autorizar retiro",
                description = "$etiqueta. Pide a un encargado su código.",
            )
        }

        teclearYAutorizar()

        rule.onNodeWithText("Ese código no autoriza «retirar efectivo de la caja»").assertExists()
        rule.onNodeWithText("$etiqueta. Pide a un encargado su código.").assertExists()
        rule.onNodeWithText("Autorizar").assertIsNotEnabled()
    }

    @Test
    fun `huella con un codigo sin el permiso dice que no autoriza editar al equipo y conserva su contexto`() {
        // Como lo arma la página del lector (PaginaDelLectorViewModel.pedirAutorizacion): acción, permiso y contexto.
        rule.setContent {
            ManagerOverrideSheet(
                prompt = ManagerOverrideCoordinator.Prompt(
                    id = 2,
                    permission = PaginaDelLectorViewModel.PERMISO,
                    actionLabel = TextosDelLector.ACTIVAR,
                    contexto = "Activar el lector de huellas en esta caja",
                ),
                venueId = null,
                onSubmit = { _, _ -> OverrideResult.Insufficient },
                onDismiss = {},
            )
        }

        teclearYAutorizar()

        rule.onNodeWithText("Ese código no autoriza «editar a alguien del equipo»").assertExists()
        rule.onNodeWithText("Activar el lector de huellas en esta caja. Pide a un encargado su código.").assertExists()
        rule.onNodeWithText("Autorizar").assertIsNotEnabled()
    }
}
