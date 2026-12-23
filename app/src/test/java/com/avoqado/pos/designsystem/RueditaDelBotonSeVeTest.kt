package com.avoqado.pos.designsystem

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.AuthButton
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:23ae0a89:D4: el botón que está trabajando se apaga, y su ruedita se tiene que ver sobre ese gris. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE) // se leen pixeles de verdad
class RueditaDelBotonSeVeTest {

    @get:Rule val rule = createComposeRule()

    @Test
    fun `la ruedita se distingue del boton apagado en claro y en oscuro`() {
        lateinit var vista: View
        rule.setContent {
            vista = LocalView.current
            Column {
                listOf(false, true).forEach { oscuro ->
                    AvoqadoTheme(darkTheme = oscuro) {
                        Column(Modifier.background(MaterialTheme.colorScheme.surface)) {
                            AuthButton("Entrar", {}, Modifier.testTag("auth oscuro=$oscuro"), isLoading = true)
                            PrimaryButton("Cobrar", {}, Modifier.testTag("primario oscuro=$oscuro"), isLoading = true, fullWidth = true)
                            ComoAntes(Modifier.testTag("como antes oscuro=$oscuro"))
                        }
                    }
                }
            }
        }

        val cajas = listOf("auth", "primario", "como antes").flatMap { boton -> listOf(false, true).map { "$boton oscuro=$it" } }
            .associateWith { rule.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot }
        val foto = rule.runOnIdle {
            Bitmap.createBitmap(vista.width, vista.height, Bitmap.Config.ARGB_8888).also { vista.draw(Canvas(it)) }
        }

        cajas.forEach { (nombre, caja) ->
            val x = caja.center.x.toInt()
            // A xxhdpi: ±90 px (30 dp) cubre la ruedita entera; a 180 px del centro ya sólo hay fondo del botón.
            val fondo = Color(foto.getPixel(x - 180, caja.center.y.toInt()))
            val mejor = (x - 90..x + 90).maxOf { px ->
                (caja.top.toInt() until caja.bottom.toInt()).maxOf { py -> contraste(Color(foto.getPixel(px, py)), fondo) }
            }
            // Con el color del botón prendido da 1.1–1.4; con el del apagado, 2 o más. «Como antes» comprueba que esta medida sí ve el defecto.
            if (nombre.startsWith("como antes")) assertTrue("$nombre: se esperaba que no se viera, contraste $mejor", mejor < 1.8f)
            else assertTrue("$nombre: la ruedita no se ve, contraste $mejor", mejor >= 1.8f)
        }
    }

    /** El botón de entrar tal como estaba: apagado en gris y la ruedita del color del botón prendido. */
    @Composable
    private fun ComoAntes(modifier: Modifier) = Button(
        onClick = {},
        enabled = false,
        modifier = modifier.fillMaxWidth().height(52.dp),
        colors = ButtonDefaults.buttonColors(disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) { CircularProgressIndicator(color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 2.dp) }

    private fun contraste(a: Color, b: Color): Float {
        val claro = maxOf(a.luminance(), b.luminance())
        val oscuro = minOf(a.luminance(), b.luminance())
        return (claro + 0.05f) / (oscuro + 0.05f)
    }
}
