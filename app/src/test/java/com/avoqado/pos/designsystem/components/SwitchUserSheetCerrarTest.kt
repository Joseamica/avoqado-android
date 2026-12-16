package com.avoqado.pos.designsystem.components

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.auth.data.SwitchUserResult
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:83064746:D3: cerrar «Cambiar usuario» con el PIN ya en camino cortaba el cambio a la mitad: entraba la otra persona, pero la pantalla y
 * la venta abierta seguían siendo las de la anterior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SwitchUserSheetCerrarTest {

    @get:Rule val rule = createComposeRule()

    private val respuesta = CompletableDeferred<SwitchUserResult>()
    private var cerrada = 0
    private var entro = 0

    private fun pintar() = rule.setContent {
        SwitchUserSheet(venueId = null, onSubmit = { _, _ -> respuesta.await() }, onSuccess = { entro++ }, onDismiss = { cerrada++ })
    }

    @Test
    fun `P1 con el PIN en camino la X no la cierra, y al contestar entra`() {
        pintar()
        listOf("1", "2", "3", "4").forEach { rule.onNodeWithText(it).performClick() }
        rule.onNodeWithText("Cambiar").performClick()

        rule.onNodeWithContentDescription("Cerrar").performClick()
        assertEquals(0, cerrada)

        respuesta.complete(mockk<SwitchUserResult.Success>(relaxed = true))
        rule.waitForIdle()
        assertEquals(1, entro)
    }

    @Test
    fun `sin PIN en camino, y tras un error, la X cierra como siempre`() {
        pintar()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        assertEquals(1, cerrada)

        listOf("1", "2", "3", "4").forEach { rule.onNodeWithText(it).performClick() }
        rule.onNodeWithText("Cambiar").performClick()
        respuesta.complete(SwitchUserResult.Error("PIN incorrecto"))
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        assertEquals(2, cerrada)
    }
}
