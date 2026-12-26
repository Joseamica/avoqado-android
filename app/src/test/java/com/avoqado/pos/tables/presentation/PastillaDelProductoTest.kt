package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.checkout.CartItemDetailPanel
import com.avoqado.pos.pos.presentation.product.NoteSubView
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:0dc01bdd:D3: «Para llevar» en un solo producto, a un toque, en la mesa y en Cobrar. En un teléfono de 360 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class PastillaDelProductoTest {
    @get:Rule val compose = createComposeRule()

    private val flan = CartItem(id = "flan", type = CartItemType.ProductItem("p-flan"), name = "Flan", unitPrice = 7000)
    private var item by mutableStateOf(flan)
    private var tipo by mutableStateOf<String?>("DINE_IN")
    private var enviando by mutableStateOf(false)
    private fun noSeLee(texto: String) = compose.onAllNodesWithText(texto).assertCountEquals(0)

    // MARK: - En la mesa

    private fun mesa() = compose.setContent {
        AvoqadoTheme {
            TableCheckPanel(
                check = null, isLoadingCheck = false, pendingLines = listOf(PendingLine(item, null)), selectedCourse = null, availableCourses = emptyList(),
                hideSent = false, isSending = enviando, onToggleHideSent = {}, onSelectCourse = {}, onAddCourse = {}, onRemovePending = {}, onSentItemTap = {},
                tipo = tipo, onNota = { id, nota -> assertEquals("flan", id); item = item.copy(itemNote = nota) },
                pendingCount = 1, pendingTotalCents = 7000, saldo = TableOrderViewModel.SaldoDeMesa.soloSaldo(0), saldoDeMesaConocido = true,
                cuentaCompletaAqui = true, cargandoCuenta = false, onEnviar = {}, onPagar = {}, onGuardar = {},
            )
        }
    }

    @Test fun `en la mesa un toque la pone y otro la quita`() {
        mesa()
        compose.onNodeWithText("+ Para llevar").assertIsNotSelected().performClick() // con «+»: sin él se leía como si ya lo fuera
        assertEquals("Para llevar", item.itemNote)
        compose.onNodeWithText("Nota: Para llevar").assertExists()
        compose.onNodeWithText("Para llevar").assertIsSelected().performClick()
        assertEquals(null, item.itemNote)
    }

    /** En la tablet, «En el local» en cada renglón de una cuenta «Recoger» se leía como que la contradecía. */
    @Test fun `en una cuenta para recoger o sin saber el tipo no se ofrece nada, pero lo que ya trae se puede quitar`() {
        tipo = "PICKUP"
        mesa()
        noSeLee("+ En el local"); noSeLee("En el local"); noSeLee("+ Para llevar")
        tipo = null
        noSeLee("+ Para llevar")
        tipo = "TAKEOUT"
        item = flan.copy(itemNote = "En el local")
        compose.onNodeWithText("En el local").assertIsSelected().performClick()
        assertEquals(null, item.itemNote)
    }

    @Test fun `una parte de un combo no la lleva, ni nada mientras la ronda se envia`() {
        mesa()
        compose.onNodeWithText("+ Para llevar").assertExists()
        enviando = true
        noSeLee("+ Para llevar")
        enviando = false
        item = flan.copy(promotionInstanceId = "combo-1")
        noSeLee("+ Para llevar")
    }

    @Test fun `con un nombre largo el precio, el asiento y la equis siguen a la vista`() {
        item = flan.copy(name = "Enchiladas suizas de pollo con crema, queso gratinado y arroz rojo")
        mesa()
        compose.onNodeWithText("+ Para llevar").assertIsDisplayed()
        // Sin juntar el renglón, que es un solo botón: se mide cada pieza. El primer «$70.00» es el suyo; el otro es el total.
        listOf(compose.onAllNodesWithText("$70.00", useUnmergedTree = true)[0], compose.onNodeWithText("A—", useUnmergedTree = true),
            compose.onNodeWithContentDescription("Quitar")).forEach {
            it.assertIsDisplayed()
            assertTrue(it.getBoundsInRoot().run { right <= 360.dp && right - left > 10.dp })
        }
    }

    @Test fun `si la nota ya no cabe la pastilla sale apagada`() {
        item = flan.copy(itemNote = "x".repeat(195))
        mesa()
        compose.onNodeWithText("+ Para llevar").assertIsNotEnabled()
    }

    // MARK: - En Cobrar, dentro del producto

    private fun detalle() = compose.setContent {
        AvoqadoTheme {
            CartItemDetailPanel(item = item, isTablet = false, tipoDeLaVenta = tipo, onUpdateQuantity = {}, onUpdateNote = { item = item.copy(itemNote = it) },
                onToggleCortesia = { _, _ -> }, onUpdatePriceAdjustment = {}, onDelete = {}, onDismiss = {})
        }
    }

    @Test fun `en Cobrar sale en una cafeteria y no en una estetica`() {
        tipo = "DINE_IN".takeUnless { giroSinComida("CAFE") }
        detalle()
        compose.onNodeWithText("+ Para llevar").performClick()
        assertEquals("Para llevar", item.itemNote)
        compose.onAllNodesWithText("Para llevar")[1].performClick() // la primera es la nota, que ya se lee arriba
        assertEquals(null, item.itemNote)
        tipo = "DINE_IN".takeUnless { giroSinComida("SALON") }
        noSeLee("+ Para llevar")
    }

    /** Codex r1 #8: cambiarle la nota a lo que ya fue a cocina lo mandaba otra vez. Lo de un vale tampoco se cambia, y una membresía no se empaca. */
    @Test fun `en Cobrar no sale en lo que ya fue a cocina, en un combo, en un vale ni en una membresia`() {
        detalle()
        compose.onNodeWithText("+ Para llevar").assertExists()
        listOf(flan.copy(piezasEnCocina = 1), flan.copy(promotionInstanceId = "combo-1"), flan.copy(locked = true),
            flan.copy(type = CartItemType.CreditPack("paquete"))).forEach { item = it; noSeLee("+ Para llevar") }
    }

    // MARK: - «Nota del producto»: el camino de siempre no puede dejar las dos ni la mitad de una

    private fun nota(actual: String): MutableList<String> = mutableListOf<String>().also { guardadas ->
        compose.setContent { AvoqadoTheme { NoteSubView(currentNote = actual, onSave = { guardadas += it }, onClear = {}, onBack = {}) } }
    }

    @Test fun `con En el local puesto, la nota rapida Para llevar la cambia`() {
        val guardadas = nota("1,5 kg, En el local")
        compose.onNodeWithText("Para llevar").performClick()
        compose.onNodeWithText("Guardar nota").performClick()
        assertEquals(listOf("1,5 kg, Para llevar"), guardadas)
    }

    @Test fun `la nota rapida Para llevar tampoco se pone a medias`() {
        val guardadas = nota("x".repeat(195))
        compose.onNodeWithText("Para llevar").assertIsNotEnabled()
        compose.onNodeWithText("Guardar nota").performClick()
        assertEquals(listOf("x".repeat(195)), guardadas)
    }
}
