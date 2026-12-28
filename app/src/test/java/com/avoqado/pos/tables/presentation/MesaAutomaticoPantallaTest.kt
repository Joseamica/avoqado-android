package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:3d4be3d8:D3 · El descuento automático en la cuenta de la mesa: se lee bajo el producto y se quita con un toque. En un teléfono de 360 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class MesaAutomaticoPantallaTest {
    @get:Rule val compose = createComposeRule()

    private val limonada = CartItem(id = "limonada", type = CartItemType.ProductItem("p-limonada"), name = "Limonada", unitPrice = 10000,
        automatico = AutomaticoDelRenglon("regla-1", "Hora feliz", 20.0, "firma-hora", "2026-12-29T00:30:00Z"))
    private var pendientes by mutableStateOf(listOf(PendingLine(limonada, null)))
    private var enCola by mutableStateOf(emptyList<PendingLine>())

    private fun mesa() = compose.setContent {
        AvoqadoTheme {
            TableCheckPanel(
                check = null, isLoadingCheck = false, pendingLines = pendientes, queuedLines = enCola, selectedCourse = null, availableCourses = emptyList(),
                hideSent = false, isSending = false, onToggleHideSent = {}, onSelectCourse = {}, onAddCourse = {}, onRemovePending = {}, onSentItemTap = {},
                onCambiarAutomatico = { id, quitar -> pendientes = pendientes.map { if (it.item.id == id) it.copy(item = it.item.copy(automaticoQuitado = quitar)) else it } },
                pendingCount = 1, pendingTotalCents = 8000, saldo = TableOrderViewModel.SaldoDeMesa.soloSaldo(0), saldoDeMesaConocido = true,
                cuentaCompletaAqui = true, cargandoCuenta = false, onEnviar = {}, onPagar = {}, onGuardar = {},
            )
        }
    }

    @Test fun `sin enviar se lee, se quita y se vuelve a poner con un toque`() {
        mesa()
        compose.onNodeWithText("Hora feliz (20 %)", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("−$20.00", useUnmergedTree = true).assertIsDisplayed()
        val quitar = compose.onNodeWithContentDescription("Quitar Hora feliz", useUnmergedTree = true)
        assertTrue("cabe en 360 dp", quitar.assertIsDisplayed().getBoundsInRoot().right <= 360.dp)
        quitar.performClick()
        compose.onNodeWithText("−$20.00", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Volver a poner Hora feliz", useUnmergedTree = true).performClick()
        compose.onNodeWithText("−$20.00", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Quitar").assertExists() // la ✕ del renglón sigue siendo otra cosa
    }

    @Test fun `por sincronizar se lee, pero ya no se quita`() {
        pendientes = emptyList()
        enCola = listOf(PendingLine(limonada, null, externalId = "sync:ronda:0"))
        mesa()
        compose.onNodeWithText("Hora feliz (20 %)", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Quitar Hora feliz", useUnmergedTree = true).assertDoesNotExist()
    }
}
