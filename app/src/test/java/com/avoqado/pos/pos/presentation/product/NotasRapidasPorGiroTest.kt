package com.avoqado.pos.pos.presentation.product

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import com.avoqado.pos.pos.presentation.checkout.CartItemDetailPanel
import com.avoqado.pos.tables.presentation.NotaDeLineaPendiente
import com.avoqado.pos.tables.presentation.giroSinComida
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:0dc01bdd:D5: «Sin cebolla» en una estética no quiere decir nada. El campo para escribir la nota queda igual en todos los giros. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w900dp-h1600dp-port")
class NotasRapidasPorGiroTest {
    @get:Rule val compose = createComposeRule()

    private var giro by mutableStateOf<String?>(null)
    private val vendeComida get() = !giroSinComida(giro)
    private fun toca(texto: String) { compose.onNodeWithText(texto).performSemanticsAction(SemanticsActions.OnClick); compose.waitForIdle() }

    /** Las dos y la cocina, o ninguna, y siempre el campo. */
    private fun rapidas(cuantas: Int) {
        compose.onAllNodesWithText("cocina", substring = true).assertCountEquals(cuantas) // una estética no tiene
        listOf("Notas rápidas", "Sin cebolla").forEach { compose.onAllNodesWithText(it).assertCountEquals(cuantas) }
        compose.onNode(hasSetTextAction()).assertExists()
    }

    @Test fun `un giro sin comida no las ensena, y un restaurante y un giro desconocido si`() {
        val guardadas = mutableListOf<String>()
        compose.setContent { AvoqadoTheme { NoteSubView(currentNote = "", onSave = { guardadas += it }, onClear = {}, onBack = {}, conNotasRapidas = vendeComida) } }
        listOf("RESTAURANT", "CAFE", "OTHER", "GIRO_QUE_AUN_NO_EXISTE", null).forEach { giro = it; rapidas(1) }
        listOf("SALON", "VETERINARY", "HARDWARE").forEach { giro = it; rapidas(0) }
        compose.onNode(hasSetTextAction()).performTextInput("Corte a los hombros")
        toca("Guardar nota")
        assertEquals(listOf("Corte a los hombros"), guardadas)
    }

    @Test fun `en Cobrar, dentro del producto que ya esta en el carrito`() {
        giro = "SALON"
        val corte = CartItem(type = CartItemType.ProductItem("p"), name = "Corte", unitPrice = 25000)
        compose.setContent {
            AvoqadoTheme {
                CartItemDetailPanel(item = corte, isTablet = true,
                    tipoDeLaVenta = "DINE_IN".takeIf { vendeComida }, onUpdateQuantity = {}, onUpdateNote = {}, onToggleCortesia = { _, _ -> },
                    onUpdatePriceAdjustment = {}, onDelete = {}, onDismiss = {})
            }
        }
        toca("Nota del producto")
        rapidas(0)
        giro = "CAFE"
        rapidas(1)
    }

    private fun ficha() {
        giro = "SALON"
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1)) // el primer toque no cuenta como doble
        val largo = ModifierGroupData(id = "g1", name = "Largo", modifiers = listOf(Modifier(id = "m1", name = "A los hombros")))
        compose.setContent {
            AvoqadoTheme {
                ProductDetailPanel(product = Product(id = "p", name = "Corte", priceValue = 250.0,
                    modifierGroups = listOf(ProductModifierGroupEntry(id = "e1", groupId = "g1", group = largo))),
                    onAddToCart = { _, _, _, _, _, _, _, _ -> }, onDismiss = {}, conNotasRapidas = vendeComida)
            }
        }
    }

    @Test fun `en la nota del producto que se va a agregar`() {
        ficha()
        toca("Nota del producto")
        rapidas(0)
        giro = "CAFE"
        rapidas(1)
    }

    @Test fun `en la nota de una parte`() {
        ficha()
        toca("A los hombros")
        toca("+ Nota")
        compose.onNodeWithText("Nota de A los hombros").assertExists()
        rapidas(0)
        giro = "CAFE"
        rapidas(1)
    }

    @Test fun `en la cuenta de una mesa y en lo que se agrega a una cita`() {
        giro = "SALON"
        compose.setContent { AvoqadoTheme { NotaDeLineaPendiente(isTablet = true, nota = "", onGuardar = {}, onCerrar = {}, conNotasRapidas = vendeComida) } }
        rapidas(0)
        giro = "CAFE"
        rapidas(1)
    }

    /** Esas pantallas completas no se pueden montar aquí: se vigila que cada una pase el giro, porque sin él las notas salen. */
    @Test fun `las tres pantallas que abren una nota pasan el giro`() {
        val base = "src/main/java/com/avoqado/pos/"
        listOf("pos/presentation/checkout/CheckoutScreen.kt", "tables/presentation/TableOrderScreen.kt", "payment/presentation/AgregarProductosPantalla.kt").forEach { ruta ->
            val pantalla = File(base + ruta).readText()
            val abren = Regex("""\n +(ProductDetailPanel|NotaDeLineaPendiente|NoteSubView)\(""").findAll(pantalla).count()
            assertEquals(ruta, abren, Regex("conNotasRapidas = ").findAll(pantalla).count())
        }
    }
}
