package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.presentation.RatingScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:e37ffebf:D2 · En una pantalla de 360 dp la quinta estrella quedaba en un puntito y el cliente creía que el máximo eran 4. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class EstrellasDeCalificacionTest {

    @get:Rule val rule = createComposeRule()

    private fun estrellas(): List<DpRect> =
        (1..5).map { rule.onNodeWithContentDescription("$it estrellas").getUnclippedBoundsInRoot() }

    /** Las 5 cuadradas, del mismo tamaño (1 dp de tolerancia por el redondeo a píxeles) y dentro de [izquierda]..[derecha]. */
    private fun completas(izquierda: Dp, derecha: Dp, minimo: Dp): List<DpRect> = estrellas().onEach {
        assertEquals("todas iguales", estrellas().first().width.value, it.width.value, 1f)
        assertEquals("cuadrada", it.width.value, it.height.value, 1f)
        assertTrue("${it.width} es menos de $minimo", it.width >= minimo)
        assertTrue("$it se sale de $izquierda..$derecha", it.left >= izquierda - 1.dp && it.right <= derecha + 1.dp)
    }

    @Composable
    private fun Calificacion() = AvoqadoTheme { RatingScreen(onRatingSubmitted = {}, onSkip = {}, onCancel = {}) }

    @Test
    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun `en 360 dp caben las cinco y la quinta se puede tocar`() {
        rule.setContent { Calificacion() }

        completas(izquierda = 32.dp, derecha = 328.dp, minimo = 48.dp)

        rule.onNodeWithContentDescription("5 estrellas").performClick()
        rule.onNodeWithText("¡Excelente!").assertExists()
        rule.onNodeWithText("Continuar").assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun `en una tableta siguen de 60 dp con 12 de separacion`() {
        rule.setContent { Calificacion() }
        identicas(tamano = 60f, separacion = 12f)
        assertEquals("centradas", 640f, (estrellas().first().left.value + estrellas().last().right.value) / 2, 0.5f)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun `en la pantalla del cliente siguen de 104 dp`() {
        rule.setContent { Fila(ancho = 1232.dp, alto = 300.dp) }
        identicas(tamano = 104f, separacion = 16f)
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    fun `la pantalla del cliente angosta tampoco pierde la quinta`() {
        rule.setContent { Fila(ancho = 312.dp, alto = 300.dp) }
        val marco = rule.onNodeWithTag("marco").getUnclippedBoundsInRoot()
        completas(izquierda = marco.left, derecha = marco.right, minimo = 48.dp)
    }

    private fun identicas(tamano: Float, separacion: Float) {
        val e = estrellas()
        e.forEach { assertEquals(tamano, it.width.value, 0.01f); assertEquals(tamano, it.height.value, 0.01f) }
        e.zipWithNext { a, b -> assertEquals(separacion, (b.left - a.right).value, 0.01f) }
    }

    @Composable
    private fun Fila(ancho: Dp, alto: Dp) = Box(Modifier.requiredSize(ancho, alto).testTag("marco")) {
        EstrellasDeCalificacion(
            seleccion = 0, onToque = {}, tamano = 104.dp, separacion = 16.dp, colorLleno = Color.Yellow, colorVacio = Color.Gray,
        )
    }
}
