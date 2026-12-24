package com.avoqado.pos.pos.presentation.product

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.presentation.scanner.BarcodeScannerView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** hz:310453f8:D12: con la ficha del producto (tableta) o el escáner abiertos, «atrás» minimizaba el POS en vez de cerrarlos. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class AtrasCierraFichaYEscanerTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var abierto by mutableStateOf(true)
    private var alFondo = 0

    private fun montar(pantalla: @androidx.compose.runtime.Composable () -> Unit) {
        rule.activity.runOnUiThread {
            rule.activity.onBackPressedDispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { alFondo++ }   // en el aparato lo hace `atrasNoCierraLaCaja`
            })
        }
        rule.setContent { AvoqadoTheme { if (abierto) pantalla() } }
        rule.waitForIdle()
    }

    private fun ficha(tableta: Boolean = true) = montar {
        ProductDetailPanel(
            isTablet = tableta,
            product = Product(id = "p1", name = "Agua", priceValue = 20.0),
            onAddToCart = { _, _, _, _, _, _, _, _ -> },
            onDismiss = { abierto = false },
        )
    }

    /** Toca un botón de la ficha y comprueba que de verdad entró: en la hoja de teléfono un toque fuera de pantalla no hace nada. */
    private fun entrarA(boton: String) {
        rule.onNodeWithText(boton).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.onNodeWithText("Agregar al carrito").assertDoesNotExist()
    }

    private fun atras() {
        rule.waitForIdle()   // el «atrás» de la sub-vista se prende al recomponer
        rule.runOnUiThread {   // en teléfono la ficha es una hoja: «atrás» llega a SU ventana
            val ventana = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as ComponentDialog?
            (ventana?.onBackPressedDispatcher ?: rule.activity.onBackPressedDispatcher).onBackPressed()
        }
        rule.waitForIdle()
    }

    @Test fun `atras cierra la ficha sin mandar la app al fondo`() {
        ficha()
        atras()
        assertFalse(abierto)
        assertEquals(0, alFondo)
    }

    @Test fun `en Cortesia atras regresa a la ficha, como su flecha`() {
        ficha()
        entrarA("Cortesía")
        atras()
        assertTrue("sigue la ficha", abierto)
        rule.onNodeWithText("Nota del producto").assertExists()
        atras()
        assertFalse(abierto)
        assertEquals(0, alFondo)
    }

    /** Como Esc en WINDOWS (D10/D20): la nota sin guardar no se pierde por un «atrás». */
    @Test fun `con una nota a medio escribir atras no la borra ni saca a la cajera`() {
        ficha()
        entrarA("Nota del producto")
        rule.onNode(hasSetTextAction()).performTextInput("sin hielo")
        atras()
        assertTrue(abierto)
        rule.onNodeWithText("sin hielo").assertExists()
        assertEquals(0, alFondo)
    }

    @Test fun `en la nota sin cambios atras regresa a la ficha`() {
        ficha()
        entrarA("Nota del producto")
        atras()
        assertTrue(abierto)
        rule.onNodeWithText("Cortesía").assertExists()
    }

    @Test fun `en telefono atras en Cortesia regresa a la ficha, no cierra la hoja`() {
        ficha(tableta = false)
        entrarA("Cortesía")
        atras()
        assertTrue("sigue la ficha", abierto)
        rule.onNodeWithText("Nota del producto").assertExists()
        atras()
        assertFalse(abierto)
    }

    /** Robolectric no reproduce que en Android 16 Material le gane al de adentro: se vigila que las dos hojas le quiten su «atrás». */
    @Test fun `las hojas de telefono de la ficha y de la nota de mesa atienden su propio atras`() {
        val base = "src/main/java/com/avoqado/pos/"
        val ficha = File(base + "pos/presentation/product/ProductDetailPanel.kt").readText()
        assertTrue("alAtras = " in ficha.substringAfter("// iPhone-style: bottom sheet").substringBefore("ProductDetailContent("))
        assertTrue("alAtras = " in File(base + "tables/presentation/NotaDeLineaPendiente.kt").readText())
    }

    @Test fun `atras cierra el escaner sin mandar la app al fondo`() {
        montar { BarcodeScannerView(onBarcodeScanned = {}, onDismiss = { abierto = false }, lectorIntegrado = true) }
        rule.onNodeWithContentDescription("Cerrar escaner").assertExists()
        atras()
        assertFalse(abierto)
        assertEquals(0, alFondo)
    }
}
