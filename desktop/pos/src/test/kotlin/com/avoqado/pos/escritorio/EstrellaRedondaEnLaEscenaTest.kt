package com.avoqado.pos.escritorio

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import com.avoqado.pos.designsystem.components.EstrellaRedonda
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:e37ffebf:D5: en WINDOWS las estrellas salían en pico (el motor del escritorio no respeta la esquina redonda del trazo). La punta
 * redonda termina a 10.9 del centro (en 24) y la de pico llega a ~12.5: a 11.7 no debe haber nada pintado, y a 10.4 sí.
 */
@OptIn(ExperimentalTestApi::class)
class EstrellaRedondaEnLaEscenaTest {
    @Test fun `las cinco puntas de la estrella son redondas en el escritorio`() = runComposeUiTest {
        setContent {
            Icon(EstrellaRedonda, null, tint = Color.Black,
                modifier = Modifier.size(with(LocalDensity.current) { LADO.toDp() }).testTag("estrella"))
        }
        val pixeles = onNodeWithTag("estrella").captureToImage().toPixelMap()
        val fondo = pixeles[2, 2]
        fun pintado(punta: Int, radio: Double): Boolean {
            val angulo = Math.toRadians(-90.0 + punta * 72.0)
            val x = (12 + radio * cos(angulo)) * LADO / 24
            val y = (12.6 + radio * sin(angulo)) * LADO / 24
            return pixeles[x.toInt(), y.toInt()] != fondo
        }
        assertEquals(List(5) { true }, List(5) { pintado(it, 10.4) }, "cada punta llega a su lugar")
        assertEquals(List(5) { false }, List(5) { pintado(it, 11.7) }, "ninguna punta termina en pico")
    }

    private companion object { const val LADO = 480 }
}
