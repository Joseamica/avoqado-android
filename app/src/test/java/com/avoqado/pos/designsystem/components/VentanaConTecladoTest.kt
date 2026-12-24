package com.avoqado.pos.designsystem.components

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * hz:d5513640:D3 (N86, 23-dic): Mesa › Acciones › «Importe personalizado»: el MESERO toca el campo, sale el teclado y le tapa «Agregar».
 * Aquí el teclado se finge con sus medidas; que cada Android las mande de verdad se ve en el aparato.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class VentanaConTecladoTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var cerrada = 0

    private fun abrir(contenido: @Composable () -> Unit = { DosCampos() }) {
        rule.setContent { AvoqadoTheme { Ventana(contenido) } }
        rule.waitForIdle()
    }

    @Composable
    private fun Ventana(contenido: @Composable () -> Unit) = AvoqadoDialog(
        title = "Importe personalizado",
        description = "Se agrega al tiempo seleccionado y se envía a la cuenta con la ronda.",
        onDismiss = { cerrada++ },
        actionButton = { PrimaryButton(text = "Agregar", onClick = {}, fullWidth = true, modifier = Modifier.testTag("accion")) },
        content = contenido,
    )

    @Composable
    private fun DosCampos() {
        var concepto by remember { mutableStateOf("") }
        var monto by remember { mutableStateOf("") }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Concepto (opcional)")
            AvoqadoPillTextField(concepto, { concepto = it }, "Ej. descorche", Modifier.testTag("concepto"))
            Text("Monto (pesos)")
            AvoqadoPillTextField(monto, { monto = it }, "0.00", Modifier.testTag("monto"))
        }
    }

    /** [atras]: como la N86 y la PAX (Android 9 y 10), donde el teclado se le avisa a la pantalla de atrás y no a la ventana. */
    private fun teclado(alto: Dp, atras: Boolean = false) {
        rule.runOnIdle {
            val vista = if (atras) rule.activity.window.decorView else ShadowDialog.getLatestDialog().window!!.decorView
            val px = with(Density(vista.context)) { alto.roundToPx() }
            ViewCompat.dispatchApplyWindowInsets(
                vista,
                WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, px))
                    .setVisible(WindowInsetsCompat.Type.ime(), px > 0).build(),
            )
        }
        rule.waitForIdle()
    }

    private fun enteroArribaDe(tag: String, limite: Dp) {
        val entero = rule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        val visto = rule.onNodeWithTag(tag).getBoundsInRoot()
        assertEquals("«$tag» sale recortado", entero.bottom - entero.top, visto.bottom - visto.top)
        assertTrue("«$tag» termina en ${visto.bottom} y el teclado empieza en $limite", visto.bottom <= limite)
    }

    @Test
    fun `en la N86 el teclado solo se le avisa a la pantalla de atras y el boton queda arriba`() {
        // Como MainActivity (enableEdgeToEdge): sin esto, el marco de la pantalla se queda con el dato del teclado y no lo pasa.
        rule.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false) }
        abrir()
        rule.onNodeWithTag("monto").performClick()
        teclado(223.dp, atras = true)
        enteroArribaDe("monto", 640.dp - 223.dp)
        enteroArribaDe("accion", 640.dp - 223.dp)

        teclado(0.dp, atras = true)
        enteroArribaDe("accion", 640.dp)
    }

    /** El recibo de una cuenta abierta: una ventana dentro de otra. En la N86 ninguna de las dos se entera del teclado. */
    @Test
    fun `una ventana dentro de otra tambien se acomoda en la N86`() {
        rule.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false) }
        rule.setContent {
            val teclado = WindowInsets.ime
            val vista = LocalView.current
            CompositionLocalProvider(LocalPantallaPrincipal provides PantallaPrincipal(teclado, vista)) {
                AvoqadoTheme { Dialog(onDismissRequest = {}, DialogProperties(usePlatformDefaultWidth = false)) { Ventana { DosCampos() } } }
            }
        }
        rule.onNodeWithTag("monto").performClick()
        teclado(223.dp, atras = true)
        enteroArribaDe("monto", 640.dp - 223.dp)
        enteroArribaDe("accion", 640.dp - 223.dp)
    }

    @Test fun `en un telefono el teclado no tapa el boton ni el campo`() {
        abrir()
        rule.onNodeWithTag("monto").performClick()
        teclado(280.dp)
        enteroArribaDe("accion", 360.dp)
        enteroArribaDe("monto", 360.dp)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-xhdpi", fontScale = 1.3f)
    fun `con la letra grande tampoco`() {
        abrir()
        rule.onNodeWithTag("monto").performClick()
        teclado(280.dp)
        enteroArribaDe("accion", 360.dp)
        enteroArribaDe("monto", 360.dp)
    }

    /** La D3 acostada: 533 dp de alto y el teclado se lleva más de la mitad. */
    @Test
    @Config(qualifiers = "w853dp-h533dp-land-hdpi")
    fun `en la caja acostada se ven el campo que se escribe y el boton`() {
        abrir()
        rule.onNodeWithTag("monto").performClick()
        listOf(40, 120, 210, 290).forEach { teclado(it.dp) } // Android 11 en adelante lo sube en varios cuadros (SAMSUNG, 23-dic)
        enteroArribaDe("accion", 243.dp)
        enteroArribaDe("monto", 243.dp)
    }

    @Test fun `al salir y guardarse el teclado no se pierde lo escrito ni el cursor`() {
        abrir()
        rule.onNodeWithTag("monto").performClick()
        val campo = rule.onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused())
        campo.performTextInput("12")
        teclado(280.dp)
        campo.assertIsFocused().performTextInput("5")
        teclado(0.dp)
        campo.assertIsFocused().assertTextContains("125")
    }

    /** SAMSUNG, 23-dic: con el teclado ya puesto, tocar el otro campo cerraba la app y lo tecleado no se escribía. */
    @Test fun `con el teclado puesto se pasa de un campo a otro`() {
        abrir()
        rule.onNodeWithTag("monto").performClick()
        teclado(280.dp)
        rule.onNodeWithTag("concepto").performClick()
        rule.onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performTextInput("Pan")
        rule.onNodeWithTag("monto").performClick()
        rule.onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performTextInput("90")
        rule.onNodeWithText("Pan").assertExists()
        rule.onNodeWithText("90").assertExists()
        teclado(0.dp)
        rule.onNodeWithTag("concepto").performClick()
        rule.onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).assertTextContains("Pan")
    }

    @Test fun `una lista propia del contenido convive con el teclado`() {
        abrir {
            Column(Modifier.verticalScroll(rememberScrollState())) { repeat(40) { Text("Descuento $it") } }
        }
        teclado(280.dp)
        enteroArribaDe("accion", 360.dp)
    }

    @Test fun `tocar fuera cierra y tocar la tarjeta no`() {
        abrir()
        rule.onNodeWithText("Importe personalizado").performClick()
        assertEquals(0, cerrada)
        // El margen de 20 dp junto a la tarjeta: ahí cae el pulgar en un teléfono, y se perdía lo escrito.
        val margen = rule.onNodeWithTag("accion").getUnclippedBoundsInRoot()
        rule.onNode(androidx.compose.ui.test.isRoot() and androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasTestTag("accion")))
            .performTouchInput { click(Offset(8.dp.toPx(), margen.top.toPx())) }
        assertEquals(0, cerrada)
        rule.onNode(androidx.compose.ui.test.isRoot() and androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasTestTag("accion")))
            .performTouchInput { click(Offset(centerX, 10f)) }
        assertEquals(1, cerrada)
    }
}
