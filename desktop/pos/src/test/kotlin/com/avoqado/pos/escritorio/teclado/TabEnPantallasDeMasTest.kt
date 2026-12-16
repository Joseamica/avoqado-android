package com.avoqado.pos.escritorio.teclado

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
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

    /** Una tableta que se usa con el dedo: ahí cada botón decide solo que no toma el foco. */
    private object ConElDedo : InputModeManager {
        override val inputMode = InputMode.Touch
        override fun requestInputMode(inputMode: InputMode) = false
    }

    private fun ComposeUiTest.mas(modo: InputModeManager? = null) {
        banco.preparar()
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio,
                LocalLifecycleOwner provides RaizDeEscritorio,
                LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) {
                    CompositionLocalProvider(LocalInputModeManager provides (modo ?: LocalInputModeManager.current)) {
                        AvoqadoTheme(darkTheme = false) { MoreMenuScreen(onLogout = {}) }
                    }
                }
            }
        }
    }

    private fun ComposeUiTest.enfocadosDelMenu() =
        onAllNodes(isFocused() and hasAnyAncestor(hasTestTag("menu-de-mas"))).fetchSemanticsNodes().size

    /** Cuántos de [tabs] toques de Tab cayeron en el menú de «Más», y cuántos controles distintos tocó fuera de él. */
    private fun ComposeUiTest.recorrer(tabs: Int): Pair<Int, Int> {
        var menu = 0
        val fuera = mutableSetOf<Int>()
        repeat(tabs) {
            onAllNodes(isRoot()).onFirst().performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
            if (enfocadosDelMenu() > 0) menu++ else fuera += onAllNodes(isFocused()).fetchSemanticsNodes().map { it.id }
        }
        return menu to fuera.size
    }

    private fun probar(entrada: String) = runComposeUiTest {
        mas()
        onNodeWithText(entrada).performScrollTo().performClick()
        waitForIdle()
        assertEquals(0, enfocadosDelMenu(), "el renglón que abrió «$entrada» suelta el foco")
        val (menu, fuera) = recorrer(40)
        assertEquals(0, menu, "con «$entrada» abierta, Tab no llega a los botones de «Más»")
        assertTrue(fuera > 2, "Tab sí recorre «$entrada»")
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

    // Codex r1: poner `canFocus = true` en la columna le ganaba a esa regla y el botón se quedaba marcado al volver al dedo.
    @Test fun `con el dedo los botones del menu siguen sin tomar el foco`() = runComposeUiTest {
        mas(ConElDedo)
        assertEquals(0, recorrer(5).first)
    }

    @Test fun `toda pantalla que se pinta encima apaga el foco del menu`() {
        val fuente = File("../../app/src/main/java/com/avoqado/pos/settings/MoreMenuScreen.kt").readText()
        // Estas cuatro abren su propia ventana (hoja o diálogo), que ya aísla el teclado.
        val conVentanaPropia = setOf("showVenueSwitcher", "showTimeClock", "showSwitchUser", "showChangeMode")
        val banderas = Regex("""var (show\w+) by""").findAll(fuente).map { it.groupValues[1] }.toSet()
        val encima = Regex("""\n    if \((show\w+)\)""").findAll(fuente).map { it.groupValues[1] }
            .filter { it in banderas && it !in conVentanaPropia }.toSet()
        val apagan = fuente.substringAfter("val hayPantallaEncima =", "").substringBefore("\n    }\n")
        assertEquals(14, encima.size, "$encima")
        assertEquals(emptySet(), encima.filterNot { Regex("""\b$it\b""").containsMatchIn(apagan) }.toSet())
    }
}
