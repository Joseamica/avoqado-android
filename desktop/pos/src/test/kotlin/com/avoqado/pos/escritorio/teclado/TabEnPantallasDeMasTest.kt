package com.avoqado.pos.escritorio.teclado

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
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
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * hz:f12ba928:D2: la cajera abría un corte desde «Más» › Caja, y con Tab, Tab, Enter se oprimía «Cerrar sesión» del menú, que sigue
 * vivo DEBAJO de la pantalla abierta: la caja de encima tapaba los toques pero no el teclado. «Más» de verdad, con Tab de verdad.
 */
@OptIn(ExperimentalTestApi::class)
class TabEnPantallasDeMasTest {
    private val banco = BancoDeEscritorio("Avoqado POS tab en mas")
    @AfterTest fun soltar() = banco.soltar()

    private fun ComposeUiTest.mas() {
        banco.preparar()
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio,
                LocalLifecycleOwner provides RaizDeEscritorio,
                LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) { AvoqadoTheme(darkTheme = false) { MoreMenuScreen(onLogout = {}) } }
            }
        }
    }

    private fun ComposeUiTest.enfocadosDelMenu() =
        onAllNodes(isFocused() and hasAnyAncestor(hasTestTag("menu-de-mas"))).fetchSemanticsNodes().size

    /** Cuántos de [tabs] toques de Tab cayeron en el menú de «Más», y cuántos en cualquier otro control. */
    private fun ComposeUiTest.recorrer(tabs: Int): Pair<Int, Int> {
        var menu = 0
        var fuera = 0
        repeat(tabs) {
            onAllNodes(isRoot()).onFirst().performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
            if (enfocadosDelMenu() > 0) menu++ else fuera += onAllNodes(isFocused()).fetchSemanticsNodes().size
        }
        return menu to fuera
    }

    private fun probar(entrada: String) = runComposeUiTest {
        mas()
        onNodeWithText(entrada).performScrollTo().performClick()
        waitForIdle()
        assertEquals(0, enfocadosDelMenu(), "el renglón que abrió «$entrada» suelta el foco")
        val (menu, fuera) = recorrer(40)
        assertEquals(0, menu, "con «$entrada» abierta, Tab no llega a los botones de «Más»")
        assertTrue(fuera > 0, "Tab sí recorre «$entrada»")
    }

    @Test fun `con Cuentas abierta Tab no llega al menu de atras`() = probar("Cuentas")
    @Test fun `con Atencion al cliente abierta Tab no llega al menu de atras`() = probar("Atención al cliente")

    @Test fun `al cerrar la pantalla el menu se vuelve a recorrer con Tab`() = runComposeUiTest {
        mas()
        onNodeWithText("Ajustes").performScrollTo().performClick()
        waitForIdle()
        assertEquals(0, recorrer(10).first)
        onNodeWithContentDescription("Cerrar ajustes").performClick()
        waitForIdle()
        assertTrue(recorrer(5).first > 0)
    }

    @Test fun `sin nada encima el menu se sigue recorriendo con Tab`() = runComposeUiTest {
        mas()
        assertTrue(onAllNodesWithText("Cerrar sesión").fetchSemanticsNodes().isNotEmpty())
        assertTrue(recorrer(5).first > 0)
    }

    @Test fun `toda pantalla que se pinta encima apaga el foco del menu`() {
        val fuente = File("../../app/src/main/java/com/avoqado/pos/settings/MoreMenuScreen.kt").readText()
        val encima = Regex("""if \((show\w+)\) \{\s+val \w+ = remember \{ MutableInteractionSource\(\) \}|if \((showPreparationService)\)""")
            .findAll(fuente).map { it.groupValues[1] + it.groupValues[2] }.toSet()
        val apagan = fuente.substringAfter("val hayPantallaEncima =", "").substringBefore("\n    }\n")
        assertEquals(13, encima.size, "$encima")
        assertEquals(emptySet(), encima.filterNot { Regex("""\b$it\b""").containsMatchIn(apagan) }.toSet())
    }
}
