package com.avoqado.pos.tables.presentation

import android.view.MotionEvent
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** hz:fa553db3:D1: lo que ve la cajera al tocar «Pagar» con un tiempo sin liberar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AvisoSinLiberarPantallaTest {
    @get:Rule val compose = createComposeRule()

    private val toques = mutableListOf<String>()
    private val aviso = AvisoSinLiberar(listOf(PreparationLine(id = "k1", productName = "Flan", quantity = 2,
        serviceCourse = ServiceCourseSnapshot("desserts", "Postres", "STANDARD", 1), preparation = PreparationCounts(HELD = 2))),
        puedeLiberar = true, paraDividir = false)

    private fun pintar(aviso: AvisoSinLiberar) = compose.setContent { AvoqadoTheme {
        AvisoSinLiberarDialog(aviso, { toques += "cerrar" }, { toques += "liberar" }, { toques += "cobrar" })
    } }

    @Test fun `nombra el producto y ofrece las dos salidas y cerrar`() {
        pintar(aviso)
        compose.onNodeWithText("En espera de liberar").assertExists()
        compose.onNodeWithText("2× Flan · Postres").assertExists()
        compose.onNodeWithText("Liberar y cobrar").performClick()
        compose.onNodeWithText("Cobrar sin liberar").performClick()
        compose.onNodeWithContentDescription("Cerrar").performClick()
        assertEquals(listOf("liberar", "cobrar", "cerrar"), toques)
    }

    @Test fun `sin permiso solo ofrece cobrar sin liberar y dice a quien avisar`() {
        pintar(aviso.copy(puedeLiberar = false))
        compose.onNodeWithText("Liberar y cobrar").assertDoesNotExist()
        compose.onNodeWithText("Desde aquí no lo puedes liberar. Avisa al mesero de la mesa.").assertExists()
        compose.onNodeWithText("Cobrar sin liberar").performClick()
        assertEquals(listOf("cobrar"), toques)
    }

    @Test fun `mientras libera no se puede tocar nada`() {
        pintar(aviso.copy(liberando = true))
        compose.onNodeWithText("Cobrar sin liberar").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Cerrar").performClick()
        assertEquals(emptyList<String>(), toques)
    }

    /** Fuera de verdad: en (1, 1) caía dentro o fuera según si la ventana ya se había medido. */
    private fun tocarAfuera() = compose.runOnIdle {
        for (accion in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP))
            ShadowDialog.getLatestDialog().onTouchEvent(MotionEvent.obtain(0, 0, accion, -200f, -200f, 0))
    }

    @Test fun `el segundo toque de Pagar cae afuera y no la cierra`() {
        pintar(aviso)
        tocarAfuera()
        compose.onNodeWithText("Liberar y cobrar").assertExists()
        assertEquals(emptyList<String>(), toques)
    }

    @Test fun `control - ese mismo toque si cierra una ventana comun`() {
        compose.setContent { AvoqadoTheme { AvoqadoDialog(title = "Otra", onDismiss = { toques += "cerrar" }) {} } }
        tocarAfuera()
        assertEquals(listOf("cerrar"), toques)
    }

    @Test fun `con un motivo pasajero lo dice y Liberar y cobrar espera en gris en su lugar`() {
        pintar(aviso.copy(puedeLiberar = false, error = "La ronda se está confirmando. Espera un momento."))
        compose.onNodeWithText("La ronda se está confirmando. Espera un momento.").assertExists()
        compose.onNodeWithText("Liberar y cobrar").assertIsNotEnabled()
        compose.onNodeWithText("Cobrar sin liberar").performClick()
        assertEquals(listOf("cobrar"), toques)
    }
}
