package com.avoqado.pos.escritorio

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.navigation.MainTab
import com.avoqado.pos.navigation.TabletTabBar
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * La barra de abajo con texto de verdad: con siete pestañas en 600 dp se cortaba «Más». Aquí se mide en cada ancho que ningún nombre se
 * corte ni se encime, y que las iniciales abran «Cambiar usuario». Con `-Pavoqado.evidencia=<carpeta>` deja una foto de cada caso.
 */
@OptIn(ExperimentalTestApi::class)
class BarraDeAbajoEnLaEscenaTest {
    private val siete = listOf(
        MainTab.CALENDAR, MainTab.TABLES, MainTab.CHECKOUT, MainTab.INVENTORY, MainTab.TRANSACTIONS, MainTab.NOTIFICATIONS, MainTab.MORE,
    )
    private val folder = Files.createTempDirectory("barra-de-abajo")
    private val context = ContextoDeEscritorio(folder)
    @AfterTest fun cleanup() { folder.toFile().deleteRecursively() }

    private var elegida by mutableStateOf(MainTab.CHECKOUT)
    private var usuario = 0
    private var reloj = 0

    private fun ComposeUiTest.barra(ancho: Int, oscuro: Boolean = false, letra: Float = 1f, iniciales: String? = "AM", tabs: List<MainTab> = siete, alto: Int = 800) =
        setContent {
            CompositionLocalProvider(
                LocalContext provides context, LocalConfiguration provides configuracionDeAndroid(ancho.dp, alto.dp, 1f),
                LocalView provides View(context), LocalEsEscritorio provides true, LocalDensity provides Density(1f, letra),
            ) {
                AvoqadoTheme(darkTheme = oscuro) {
                    Box(Modifier.width(ancho.dp).testTag("barra")) {
                        TabletTabBar(tabs, elegida, { elegida = it }, { reloj++ }, iniciales, { usuario++ }, pendingPaymentCount = 3, notificacionesSinLeer = 12)
                    }
                }
            }
        }

    private fun ComposeUiTest.marco(nombre: String): Rect =
        onNodeWithText(nombre, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.cortado(nombre: String): Boolean {
        val r = mutableListOf<TextLayoutResult>()
        onNodeWithText(nombre, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(r)
        return r.single().let { it.didOverflowWidth || it.didOverflowHeight || it.lineCount > 1 }
    }

    private fun ComposeUiTest.foto(nombre: String) {
        val carpeta = System.getProperty("avoqado.evidencia") ?: return
        ImageIO.write(onNodeWithTag("barra").captureToImage().toAwtImage(), "png", File(carpeta).apply { mkdirs() }.resolve("$nombre.png"))
    }

    @Test fun `ningun nombre se corta ni se encima en ningun ancho`() {
        for (ancho in listOf(600, 673, 720, 800, 960, 1280)) for (letra in listOf(1f, 1.3f)) for (oscuro in listOf(false, true)) {
            runDesktopComposeUiTest(width = ancho, height = 200) {
                barra(ancho, oscuro, letra)
                waitForIdle()
                val caso = "$ancho dp, letra $letra, oscuro $oscuro"
                val iniciales = onNodeWithContentDescription("Cambiar usuario").fetchSemanticsNode().boundsInRoot
                val marcos = siete.map { it.shortLabel to marco(it.shortLabel) }
                siete.forEach { assertFalse(cortado(it.shortLabel), "«${it.shortLabel}» se corta ($caso)") }
                assertTrue(marcos.first().second.left >= iniciales.right, "se encima con las iniciales ($caso)")
                assertTrue(marcos.last().second.right <= ancho, "se sale por la derecha ($caso)")
                marcos.zipWithNext { a, b -> assertTrue(a.second.right <= b.second.left, "«${a.first}» y «${b.first}» se enciman ($caso)") }
                foto("$ancho-letra$letra-${if (oscuro) "oscuro" else "claro"}")
            }
        }
    }

    @Test fun `las iniciales abren Cambiar usuario y el reloj el checador`() = runDesktopComposeUiTest(width = 1280, height = 200) {
        barra(1280)
        onNodeWithText("AM", useUnmergedTree = true).assertExists()
        for (boton in listOf("Cambiar usuario", "Reloj checador")) {
            val marco = onNodeWithContentDescription(boton).fetchSemanticsNode().boundsInRoot
            assertTrue(marco.width >= 48f && marco.height >= 48f, "$boton mide $marco")
            onNodeWithContentDescription(boton).performClick()
        }
        assertEquals(1, usuario)
        assertEquals(1, reloj)
    }

    @Test fun `acostado un telefono la barra no se come la pantalla y los nombres caben`() = runDesktopComposeUiTest(width = 720, height = 200) {
        barra(720, alto = 360)
        assertTrue(onNodeWithTag("barra").fetchSemanticsNode().boundsInRoot.height <= 45f)
        siete.forEach { assertFalse(cortado(it.shortLabel), "«${it.shortLabel}» se corta") }
        foto("720-acostado-claro")
    }

    @Test fun `sin nombre ni correo el boton sigue`() = runDesktopComposeUiTest(width = 1280, height = 200) {
        barra(1280, iniciales = null)
        onNodeWithContentDescription("Cambiar usuario").performClick()
        assertEquals(1, usuario)
    }

    @Test fun `elegir otra pestana no mueve a las demas`() {
        for (ancho in listOf(600, 1280)) runDesktopComposeUiTest(width = ancho, height = 200) {
            elegida = MainTab.CHECKOUT
            barra(ancho)
            val antes = siete.map { onNodeWithContentDescription(it.label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot }
            onNodeWithText("Inventario").performClick()
            waitForIdle()
            assertEquals(MainTab.INVENTORY, elegida)
            onNodeWithText("Inventario").assertIsSelected()
            assertEquals(antes, siete.map { onNodeWithContentDescription(it.label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot })
        }
    }

    @Test fun `con lo que trae un negocio comun van al centro de la barra`() = runDesktopComposeUiTest(width = 1280, height = 200) {
        val seis = siete - MainTab.CALENDAR
        barra(1280, tabs = seis)
        val izquierda = onNodeWithContentDescription("Mesas", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left - 18
        val derecha = marco("Más").right + 18
        assertEquals(640f, (izquierda + derecha) / 2, 2f)
        onNodeWithText("3", useUnmergedTree = true).assertExists() // la insignia de Cobrar
        onNodeWithText("9+", useUnmergedTree = true).assertExists() // la de Alertas, con 12 sin leer
        foto("1280-seis-claro")
    }
}
