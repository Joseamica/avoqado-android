package com.avoqado.pos.escritorio.ajustes

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.settings.MoreMenuScreen
import com.avoqado.pos.settings.ajustes.IdsDeAjustes
import com.avoqado.pos.settings.ajustes.SeccionDeAjustes
import kotlin.test.AfterTest
import kotlin.test.Test

/** «Más» de verdad (ANDROID y WINDOWS): «Ajustes» y los accesos de «Este aparato» abren la pantalla en dos columnas. */
@OptIn(ExperimentalTestApi::class)
class AjustesDesdeMasTest {
    private val banco = BancoDeEscritorio("Avoqado POS ajustes desde mas")
    @AfterTest fun soltar() = banco.soltar()

    private fun ComposeUiTest.mas(esEscritorio: Boolean = false) {
        banco.preparar()
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio,
                LocalLifecycleOwner provides RaizDeEscritorio,
                LocalEsEscritorio provides esEscritorio,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) { AvoqadoTheme(darkTheme = false) { MoreMenuScreen(onLogout = {}) } }
            }
        }
    }

    private fun ComposeUiTest.tocarEnMas(texto: String) = onNodeWithText(texto).performScrollTo().performClick()
    private fun ComposeUiTest.izquierda(m: SemanticsMatcher) = onNode(m and hasAnyAncestor(hasTestTag("ajustes-izquierda")))
    private fun ComposeUiTest.derecha(m: SemanticsMatcher) = onNode(m and hasAnyAncestor(hasTestTag("ajustes-derecha")))

    @Test fun `Ajustes abre la pantalla nueva y no la hoja`() = runComposeUiTest {
        mas()
        tocarEnMas("Ajustes")
        onNodeWithTag("ajustes-izquierda").assertExists()
        onNodeWithText("Lo que se configura una vez y no se toca durante el turno.").assertDoesNotExist()   // la hoja de antes

        onNodeWithContentDescription("Cerrar ajustes").performClick()
        onNodeWithTag("ajustes-izquierda").assertDoesNotExist()
        onNodeWithText("Más").assertExists()
    }

    @Test fun `el acceso de impresoras abre directo en Impresoras`() = runComposeUiTest {
        mas()
        // Los accesos van bajo el título de su sección en Ajustes; «Este aparato» allá es otra cosa (Modo, Personalizar menú…).
        onNodeWithText(SeccionDeAjustes.HARDWARE.titulo).performScrollTo().assertExists()
        tocarEnMas("Impresoras y cajón")
        onNodeWithTag("ajustes-titulo").assertTextEquals("Impresoras y cajón")
        izquierda(hasTestTag("ajuste:${IdsDeAjustes.IMPRESORAS}")).assertExists()   // los vecinos de Hardware a la izquierda
    }

    @Test fun `en WINDOWS la maquina de efectivo esta en Este aparato`() = runComposeUiTest {
        mas(esEscritorio = true)
        tocarEnMas("Ajustes")
        izquierda(hasText("Este aparato")).performClick()
        derecha(hasTestTag("ajuste:${IdsDeAjustes.MAQUINA_DE_EFECTIVO}") and hasText("Máquina de efectivo")).assertExists()
    }
}
