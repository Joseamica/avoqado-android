package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.inventory.data.model.StockItem
import com.avoqado.pos.inventory.presentation.AddItemsPopup
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:a66e7173:D7 (Codex r1) — con «Agregar artículos» abierto, la lista de existencias se vuelve a bajar. El selector guardaba el
 * artículo ENTERO: al cambiarle «En mano» ya no era «el mismo», se le borraba la palomita, el botón seguía en «Agregar (1)» y al
 * marcarlo otra vez decía «Agregar (2)»: dos renglones del mismo artículo. Ahora guarda el id y agrega lo de la lista vigente.
 */
@OptIn(ExperimentalTestApi::class)
class SelectorDeArticulosEnLaEscenaTest {
    private val folder = Files.createTempDirectory("selector-de-articulos")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    private fun galleta(enMano: Double) = StockItem(id = "p1", name = "Galleta", onHand = enMano, unit = "UNIT")

    @Composable private fun escena(contenido: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(1280.dp, 800.dp, 1f),
            LocalView provides View(context), LocalEsEscritorio provides true,
        ) { AvoqadoTheme(darkTheme = false, content = contenido) }
    }

    @Test fun `an item ticked before the stock list is read again stays ticked and is added once, as it is now`() = runComposeUiTest {
        var lista by mutableStateOf(listOf(galleta(7.0)))
        var agregados: List<StockItem>? = null
        setContent {
            escena { AddItemsPopup(stockItems = lista, existingIds = emptySet(), isLoading = false, onAdd = { agregados = it }, onDismiss = {}) }
        }
        onNodeWithText("Galleta").performClick()
        onNodeWithText("Agregar (1)").assertExists()

        lista = listOf(galleta(12.0)) // la relectura llega con el selector abierto: otro aparato recibió mercancía
        waitForIdle()

        onNode(isToggleable()).assertIsOn()
        onNodeWithText("Agregar (1)").performClick()
        assertEquals(listOf(galleta(12.0)), agregados)
    }

    /**
     * Codex r3: el servidor manda una sola página de artículos. Si entre que el encargado marca uno y llega la relectura un alta
     * lo recorre a la página siguiente, ya no viene en la lista: lo que ya marcó no se le puede ir de entre las manos.
     */
    @Test fun `an item ticked that the list read again no longer brings stays ticked and is still added`() = runComposeUiTest {
        var lista by mutableStateOf(listOf(galleta(7.0)))
        var agregados: List<StockItem>? = null
        setContent {
            escena { AddItemsPopup(stockItems = lista, existingIds = emptySet(), isLoading = false, onAdd = { agregados = it }, onDismiss = {}) }
        }
        onNodeWithText("Galleta").performClick()

        lista = listOf(StockItem(id = "p0", name = "Agua", onHand = 3.0, unit = "UNIT")) // un alta la recorrió fuera de la página
        waitForIdle()

        onNodeWithText("Agua").assertExists()
        onNodeWithText("Galleta").assertExists()
        onNodeWithText("Agregar (1)").performClick()
        assertEquals(listOf(galleta(7.0)), agregados)
    }

    @Test fun `tapping it again after the list is read again unticks it instead of adding a second copy`() = runComposeUiTest {
        var lista by mutableStateOf(listOf(galleta(7.0)))
        setContent {
            escena { AddItemsPopup(stockItems = lista, existingIds = emptySet(), isLoading = false, onAdd = {}, onDismiss = {}) }
        }
        onNodeWithText("Galleta").performClick()
        lista = listOf(galleta(12.0))
        waitForIdle()

        onNodeWithText("Galleta").performClick()

        onNode(isToggleable()).assertIsOff()
        onNodeWithText("Agregar (0)").assertExists()
    }
}
