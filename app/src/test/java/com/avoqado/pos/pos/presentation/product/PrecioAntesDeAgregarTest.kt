package com.avoqado.pos.pos.presentation.product

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.Modifier
import com.avoqado.pos.pos.data.model.ModifierGroupData
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductModifierGroupEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:3d4be3d8:D3 (CA-1): el precio que se lee ANTES de agregar es con el que entra; antes la ficha decía $100 y el renglón salía a $80. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class PrecioAntesDeAgregarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val horaFeliz = AutomaticoDelRenglon("regla", "Hora feliz", 20.0, "firma", "2026-12-29T00:30:00Z")
    private val limonada = Product(id = "limonada", name = "Limonada", priceValue = 100.0,
        modifierGroups = listOf(ProductModifierGroupEntry(group = ModifierGroupData("g", "Tamaño", modifiers = listOf(Modifier("m", "Grande", 15.0))))))
    private val jamon = Product(id = "jamon", name = "Jamón", priceValue = 420.0, soldByWeight = true)

    private val empleado = Discount(id = "d1", name = "Empleado", value = 10.0, type = "PERCENTAGE", scope = "ITEM")

    private fun ficha(automatico: AutomaticoDelRenglon?, descuentos: List<Discount> = listOf(empleado)) = rule.setContent {
        AvoqadoTheme {
            ProductDetailPanel(
                product = limonada, automatico = automatico, onAddToCart = { _, _, _, _, _, _, _, _ -> }, onDismiss = {},
                discounts = descuentos,
            )
        }
    }

    private fun peso(automatico: AutomaticoDelRenglon?) {
        rule.setContent { AvoqadoTheme { WeightCapturePanel(product = jamon, isTablet = true, onAdd = {}, onDismiss = {}, automatico = automatico) } }
        rule.onNode(hasSetTextAction()).performTextInput("0.537")
    }

    private fun seLee(vararg textos: String) = textos.forEach { rule.onNodeWithText(it, useUnmergedTree = true).assertExists("«$it»") }
    private fun noSeLee(texto: String) = rule.onAllNodesWithText(texto, substring = true, useUnmergedTree = true).assertCountEquals(0)

    /** CA2-8: decía «$80.00 · Hora feliz −$20.00», como si faltara restarlos. Arriba el completo, y el botón dice con cuánto entra. */
    @Test fun `la ficha ensena el precio completo, su rebaja y en el boton el resultado, con extras y con la cantidad`() {
        ficha(horaFeliz)
        seLee("$100.00", "Hora feliz (20 %)", "−$20.00", "Agregar • $80.00")
        rule.onNodeWithText("Grande").performClick()
        seLee("$115.00", "−$23.00", "Agregar • $92.00")
        rule.onNodeWithContentDescription("Más").performClick()
        seLee("$230.00", "−$46.00", "Agregar • $184.00")
    }

    /** Como en el renglón: lo puesto a mano manda y el automático deja de nombrarse. */
    @Test fun `con una cortesia o un descuento elegido la ficha dice lo que de verdad entra`() {
        ficha(horaFeliz)
        rule.onNodeWithText("Descuentos").performScrollTo().performClick()
        rule.onNodeWithText("Empleado").performClick()
        rule.onNodeWithContentDescription("Regresar").performClick()
        seLee("$90.00", "Agregar al carrito")
        noSeLee("Hora feliz")
    }

    /** Arriba se leía «Hora feliz (20 %)» y la lista decía «Este producto no tiene descuentos propios». */
    @Test fun `la lista vacia no niega el descuento que ya trae el producto`() {
        ficha(horaFeliz, descuentos = emptyList())
        rule.onNodeWithText("Descuentos").performScrollTo().performClick()
        seLee("No hay otro descuento para este producto")
        noSeLee("no tiene descuentos propios")
    }

    @Test fun `sin automatico la ficha se lee como siempre`() {
        ficha(automatico = null)
        seLee("$100.00", "Agregar al carrito")
        noSeLee("−$")
    }

    /** Los centavos del carrito: 0.537 kg × $420 = $225.54, y 20 % son $45.11. */
    @Test fun `el peso ensena el importe completo, su rebaja y en el boton el resultado`() {
        peso(horaFeliz)
        seLee("0.537 kg × $420.00/kg", "$225.54", "Hora feliz (20 %)", "−$45.11", "Agregar • $180.43")
    }

    @Test fun `sin automatico el peso se lee como siempre`() {
        peso(automatico = null)
        seLee("Agregar • $225.54")
        noSeLee("−$")
    }

    /** `CheckoutScreen` y `TableOrderScreen` no se montan aquí: si enseñan uno y agregan con otro, ninguna otra prueba lo vería. */
    @Test fun `Cobrar y Mesas agregan con el mismo que ensenan`() {
        val app = "src/main/java/com/avoqado/pos"
        mapOf(
            "$app/pos/presentation/checkout/CheckoutScreen.kt" to listOf(
                "cartViewModel::automaticoDe, grupo, cartViewModel::ahoraDelNegocio)",
                "val automatico = remember(product.id, selectedCustomer?.grupoId) { cartViewModel.automaticoDe(product) }",
                "                    automatico = automatico,\n                )\n                selectedProduct = null",
                "cartViewModel.addProductByWeight(product, weightKg, automatico)",
                "cartViewModel.addProduct(product, automatico)",
            ),
            "$app/tables/presentation/TableOrderScreen.kt" to listOf(
                "val automatico = remember(product.id, viewModel.grupoDeLaCuenta) { viewModel.automaticoDe(product) }",
                "cortesiaReason = cortesiaReason, automatico = automatico,",
                "val automatico = remember(pieza.captura.apertura, viewModel.grupoDeLaCuenta) { viewModel.automaticoDe(pieza.captura.product) }",
                "viewModel.agregarPesada(apertura, kg, automatico)",
                "viewModel.addProduct(product, automatico)",
            ),
        ).forEach { (archivo, lineas) ->
            val texto = File(archivo).readText()
            lineas.forEach { assertTrue("$archivo: falta «$it»", it in texto) }
        }
        // hz:2eb4740a:D14: la cuadrícula y el buscador de Mesas (tablet y teléfono) traen el catálogo de Cobrar, que no sabe de quién es la mesa.
        val mesas = File("$app/tables/presentation/TableOrderScreen.kt").readText()
        fun cuantos(despues: String) = Regex("""(ProductGridView|SearchOverlayView)\($despues""").findAll(mesas).count()
        assertEquals("los llamados de Mesas", 4, cuantos(""))
        assertEquals("deciden con el cliente de la mesa", 4,
            cuantos("""\s+viewModel = catalogViewModel,\s+automaticoDe = viewModel::automaticoDe, grupoId = viewModel\.grupoDeLaCuenta,"""))
    }
}
