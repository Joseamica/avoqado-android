package com.avoqado.pos.articles.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.data.model.ArticleCategory
import com.avoqado.pos.articles.data.model.ArticleModifier
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.model.CreditPackItem
import com.avoqado.pos.articles.data.model.CreditPackItemProduct
import com.avoqado.pos.articles.data.model.ModifierGroup
import com.avoqado.pos.articles.data.model.RawMaterial
import com.avoqado.pos.articles.presentation.categories.CategoryFormSheet
import com.avoqado.pos.articles.presentation.creditpacks.CreditPackFormSheet
import com.avoqado.pos.articles.presentation.discounts.DiscountFormSheet
import com.avoqado.pos.articles.presentation.modifiers.ModifierDetailSheet
import com.avoqado.pos.articles.presentation.modifiers.ModifierGroupFormSheet
import com.avoqado.pos.articles.presentation.products.ProductDetailView
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:00e03653:D1: con «12,50» el extra se guardaba gratis y el descuento en 0, y la app decía que se guardó. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class ImporteIlegibleTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val vm = mockk<ArticlesViewModel>(relaxed = true) {
        every { products } returns MutableStateFlow(emptyList())
        every { categories } returns MutableStateFlow(emptyList())
        every { rawMaterialResults } returns MutableStateFlow(listOf(RawMaterial(id = "rm1", name = "Queso rallado", unit = "GRAM")))
        every { isLoading } returns MutableStateFlow(false)
        every { isSaving } returns MutableStateFlow(false)
        every { listasNegadas } returns MutableStateFlow(emptySet())
        every { errorMessage } returns MutableStateFlow(null)
        every { puedeLeerElMenu } returns true
        every { puede(any()) } returns true
    }

    private val queso = ArticleModifier(id = "m1", name = "Queso", price = 10.0)
    private val tocino = ArticleModifier(id = "m2", name = "Tocino", price = 5.0)
    private val grupo = ModifierGroup(id = "g1", name = "Extras", modifiers = listOf(queso, tocino))

    private fun abrir(hoja: @Composable () -> Unit) = rule.setContent { AvoqadoTheme { hoja() } }
    private fun campo(etiqueta: String) = rule.onNode(hasSetTextAction() and hasText(etiqueta))
    private fun toca(texto: String) = rule.onNodeWithText(texto).performClick()

    /** El aviso sale, se cierra y [tecleado] sigue en su campo. */
    private fun avisaYConserva(aviso: String, tecleado: String) {
        rule.onNodeWithText(aviso).assertIsDisplayed()
        toca("Entendido")
        campo(tecleado).assertIsDisplayed()
    }

    // MARK: - Extra

    private fun extraGuardado(veces: Int, precio: Double? = null, cantidad: Double? = null) = verify(exactly = veces) {
        vm.updateModifier(
            any(), any(), any(), if (precio == null) any() else precio, any(), any(), any(),
            if (cantidad == null) any() else cantidad, any(), any(),
        )
    }

    @Test fun `extra con coma no se manda, y corregido si`() {
        abrir { ModifierDetailSheet(groupId = "g1", modifier = queso, viewModel = vm, onDismiss = {}) }
        campo("Precio").performTextReplacement("12,50")
        toca("Guardar")
        avisaYConserva("El precio no es válido: escríbelo sin comas, por ejemplo 1250.50", "12,50")
        extraGuardado(0)

        campo("Precio").performTextReplacement("-5")
        toca("Guardar")
        avisaYConserva("El precio no puede ser negativo.", "-5")
        extraGuardado(0)

        campo("Precio").performTextReplacement("12.50")
        toca("Guardar")
        extraGuardado(1, precio = 12.5)
    }

    @Test fun `extra sin precio sigue siendo gratis`() {
        abrir { ModifierDetailSheet(groupId = "g1", modifier = queso, viewModel = vm, onDismiss = {}) }
        campo("Precio").performTextClearance()
        toca("Guardar")
        extraGuardado(1, precio = 0.0)
    }

    @Test fun `cantidad por uso con coma no se manda, y corregida si`() {
        val conInsumo = queso.copy(rawMaterialId = "rm0", quantityPerUnit = 30.0, unit = "GRAM")
        abrir { ModifierDetailSheet(groupId = "g1", modifier = conInsumo, viewModel = vm, onDismiss = {}) }
        toca("Queso rallado")
        campo("Cantidad por uso").performTextReplacement("1,5")
        toca("Guardar")
        avisaYConserva("El valor de «Cantidad por uso» no es válido: escríbelo sin comas, por ejemplo 1.5", "1,5")
        extraGuardado(0)

        campo("Cantidad por uso").performTextReplacement("1.5")
        toca("Guardar")
        extraGuardado(1, cantidad = 1.5)
    }

    @Test fun `cantidad por uso que ya no se ve no estorba`() {
        val conInsumo = queso.copy(rawMaterialId = "rm0", quantityPerUnit = 30.0, unit = "GRAM")
        abrir { ModifierDetailSheet(groupId = "g1", modifier = conInsumo, viewModel = vm, onDismiss = {}) }
        toca("Queso rallado")
        campo("Cantidad por uso").performTextReplacement("1,5")
        rule.onAllNodesWithContentDescription("Quitar insumo")[0].performClick()
        toca("Guardar")
        extraGuardado(1)
    }

    // MARK: - Grupo de extras

    private fun grupoGuardado(veces: Int, vararg precios: Double) = verify(exactly = veces) {
        vm.updateModifierGroup(
            any(), any(), any(), any(), any(), any(), any(),
            match { filas -> precios.isEmpty() || filas.filterNot { it.isDeleted }.map { it.price } == precios.toList() },
            any(), any(), any(), any(),
        )
    }

    private fun grupoCreado(veces: Int, vararg precios: Double) = verify(exactly = veces) {
        vm.createModifierGroup(
            any(), any(), any(), any(), any(),
            match { filas -> precios.isEmpty() || filas.map { it.price } == precios.toList() },
            any(),
        )
    }

    @Test fun `grupo editado con un extra con coma dice cual, y corregido se manda`() {
        abrir { ModifierGroupFormSheet(group = grupo, viewModel = vm, onDismiss = {}) }
        campo("5.0").performTextReplacement("12,50")
        toca("Guardar")
        avisaYConserva("El precio de «Tocino» no es válido: escríbelo sin comas, por ejemplo 1250.50", "12,50")
        grupoGuardado(0)

        campo("12,50").performTextReplacement("12.50")
        campo("10.0").performTextClearance() // vacío = gratis
        toca("Guardar")
        grupoGuardado(1, 0.0, 12.5)
    }

    @Test fun `un extra con coma que se elimina del grupo no estorba`() {
        abrir { ModifierGroupFormSheet(group = grupo, viewModel = vm, onDismiss = {}) }
        campo("10.0").performTextReplacement("12,50")
        rule.onAllNodesWithContentDescription("Eliminar modificador")[0].performClick()
        toca("Eliminar")
        toca("Guardar")
        grupoGuardado(1, 5.0)
    }

    @Test fun `grupo nuevo con un extra con coma no se crea, y corregido si`() {
        abrir { ModifierGroupFormSheet(group = null, viewModel = vm, onDismiss = {}) }
        campo("Nombre del grupo (ej: Tamaño)").performTextInput("Extras")
        toca("Agregar")
        campo("Nombre").performTextInput("Queso")
        campo("$").performTextReplacement("12,50")
        toca("Crear")
        avisaYConserva("El precio de «Queso» no es válido: escríbelo sin comas, por ejemplo 1250.50", "12,50")
        grupoCreado(0)

        campo("$").performTextReplacement("12.50")
        toca("Crear")
        grupoCreado(1, 12.5)
    }

    // MARK: - Descuento

    private fun descuentoGuardado(veces: Int, valor: Double? = null) = verify(exactly = veces) {
        vm.updateDiscount(any(), any(), any(), if (valor == null) any() else valor, any(), any(), any(), any(), any(), any(), any())
    }

    private fun descuentoCreado(veces: Int, valor: Double? = null) = verify(exactly = veces) {
        vm.createDiscount(any(), any(), if (valor == null) any() else valor, any(), any(), any(), any(), any(), any())
    }

    @Test fun `porcentaje con coma no se manda, y corregido si`() {
        val promo = AdminDiscount(id = "d1", name = "Promo", type = "PERCENTAGE", value = 10.0)
        abrir { DiscountFormSheet(discount = promo, viewModel = vm, onDismiss = {}) }
        campo("Porcentaje").performTextReplacement("12,5")
        toca("Guardar")
        avisaYConserva("El porcentaje no es válido: escríbelo sin comas, por ejemplo 12.5", "12,5")
        descuentoGuardado(0)

        campo("Porcentaje").performTextReplacement("12.5")
        toca("Guardar")
        descuentoGuardado(1, 12.5)
    }

    @Test fun `monto con coma no se crea, y corregido si`() {
        abrir { DiscountFormSheet(discount = null, viewModel = vm, onDismiss = {}) }
        campo("Nombre del descuento").performTextInput("Promo")
        toca("Monto fijo")
        campo("Monto").performTextInput("1,250")
        toca("Crear")
        avisaYConserva("El monto no es válido: escríbelo sin comas, por ejemplo 1250.50", "1,250")
        descuentoCreado(0)

        campo("Monto").performTextReplacement("1250")
        toca("Crear")
        descuentoCreado(1, 1250.0)
    }

    @Test fun `descuento con el valor borrado avisa y no lo deja en cero`() {
        val promo = AdminDiscount(id = "d1", name = "Promo", type = "PERCENTAGE", value = 10.0)
        abrir { DiscountFormSheet(discount = promo, viewModel = vm, onDismiss = {}) }
        campo("Porcentaje").performTextClearance()
        toca("Guardar")
        rule.onNodeWithText("Escribe el porcentaje del descuento.").assertIsDisplayed()
        descuentoGuardado(0)

        toca("Entendido")
        toca("Monto fijo")
        toca("Guardar")
        rule.onNodeWithText("Escribe el monto del descuento.").assertIsDisplayed()
        descuentoGuardado(0)
    }

    @Test fun `una cortesia no pide valor`() {
        abrir { DiscountFormSheet(discount = null, viewModel = vm, onDismiss = {}) }
        campo("Nombre del descuento").performTextInput("Invita la casa")
        toca("Cortesía")
        toca("Crear")
        descuentoCreado(1, 100.0)
    }

    // MARK: - Paquete

    @Test fun `paquete con coma dice la causa real, y corregido se manda`() {
        val pack = CreditPack(id = "c1", name = "Paquete", price = 900.0)
        fun guardado(veces: Int, precio: Double? = null) = verify(exactly = veces) {
            vm.updateCreditPack(any(), any(), any(), if (precio == null) any() else precio, any(), any(), any(), any(), any(), any())
        }
        abrir { CreditPackFormSheet(pack = pack, viewModel = vm, onDismiss = {}) }
        campo("Precio").performTextReplacement("1,250")
        toca("Guardar")
        avisaYConserva("El precio no es válido: escríbelo sin comas, por ejemplo 1250.50", "1,250")
        guardado(0)

        campo("Precio").performTextReplacement("1250")
        toca("Guardar")
        guardado(1, 1250.0)
    }

    @Test fun `la cantidad del paquete no se vuelve 1 sin avisar`() {
        val pack = CreditPack(id = "c1", name = "Paquete", price = 900.0, items = listOf(
            CreditPackItem(id = "i1", productId = "p1", quantity = 8, product = CreditPackItemProduct(id = "p1", name = "Clase")),
        ))
        val renglones = mutableListOf<List<ArticlesViewModel.CreditPackItemInput>?>()
        every { vm.updateCreditPack(any(), any(), any(), any(), any(), any(), any(), captureNullable(renglones), any(), any()) } returns Unit
        abrir { CreditPackFormSheet(pack = pack, viewModel = vm, onDismiss = {}) }

        // Como «Máx» y los límites del cupón: con algo que no es dígito, el campo se queda como estaba.
        campo("8").performTextReplacement("10,")
        campo("8").performTextReplacement("0")
        toca("Guardar")
        avisaYConserva("Escribe la cantidad de «Clase».", "0")
        assertEquals(0, renglones.size)

        campo("0").performTextReplacement("10")
        toca("Guardar")
        assertEquals(10, renglones.single()!!.single().quantity)

        campo("10").performTextClearance()
        toca("Guardar")
        rule.onNodeWithText("Escribe la cantidad de «Clase».").assertIsDisplayed()
        assertEquals(1, renglones.size)
    }

    /** hz:00e03653:D13: el renglón agregado sin producto se tiraba y el paquete se guardaba sin él. */
    @Test fun `un renglon del paquete sin producto avisa, y al quitarlo se guarda`() {
        val pack = CreditPack(id = "c1", name = "Paquete", price = 900.0)
        fun guardado(veces: Int) = verify(exactly = veces) { vm.updateCreditPack(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        abrir { CreditPackFormSheet(pack = pack, viewModel = vm, onDismiss = {}) }
        toca("Agregar")
        toca("Guardar")
        rule.onNodeWithText("Elige el producto de cada renglón o quítalo.").assertIsDisplayed()
        guardado(0)

        toca("Entendido")
        rule.onAllNodesWithContentDescription("Eliminar")[0].performClick()
        toca("Guardar")
        guardado(1)
    }

    // MARK: - hz:00e03653:D13: la hoja dice con qué se abrió, para que vaciar un dato lo borre

    @Test fun `las tres hojas mandan con que se abrieron`() {
        val bebidas = ArticleCategory(id = "k1", name = "Bebidas", description = "Frías", color = "#EF4444")
        val pack = CreditPack(id = "c1", name = "Paquete", description = "Sólo mañanas", price = 900.0)
        var hoja by mutableStateOf(0)
        abrir {
            when (hoja) {
                0 -> CategoryFormSheet(category = bebidas, viewModel = vm, onDismiss = {})
                1 -> CreditPackFormSheet(pack = pack, viewModel = vm, onDismiss = {})
                else -> ModifierGroupFormSheet(group = grupo, viewModel = vm, onDismiss = {})
            }
        }
        campo("Descripción (opcional)").performTextClearance()
        rule.onNodeWithContentDescription("Seleccionado").performClick() // el color puesto se quita al tocarlo
        toca("Guardar")
        verify(exactly = 1) { vm.updateCategory("k1", "Bebidas", null, null, bebidas, any()) }

        hoja = 1
        campo("Descripción (opcional)").performTextClearance()
        toca("Guardar")
        verify(exactly = 1) { vm.updateCreditPack("c1", any(), null, any(), any(), any(), any(), any(), pack, any()) }

        hoja = 2
        toca("Guardar")
        verify(exactly = 1) { vm.updateModifierGroup("g1", any(), any(), any(), any(), any(), any(), any(), any(), any(), grupo, any()) }
    }

    // MARK: - Producto con el precio vacío

    private val silla = ArticleProduct(id = "p1", name = "Silla", price = 900.0)

    private fun productoGuardado(veces: Int) = verify(exactly = veces) {
        vm.updateProduct(
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
        )
    }

    @Test fun `producto editado sin precio avisa y no se manda`() {
        abrir { ProductDetailView(product = silla, viewModel = vm, onDismiss = {}) }
        campo("Precio").performTextClearance()
        toca("Guardar")
        rule.onNodeWithText("Escribe el precio del producto.").assertIsDisplayed()
        productoGuardado(0)
    }

    @Test fun `producto editado sin precio pero con precio variable se manda`() {
        abrir { ProductDetailView(product = silla.copy(priceType = "VARIABLE", price = null), viewModel = vm, onDismiss = {}) }
        toca("Guardar")
        productoGuardado(1)
    }

    @Test fun `producto nuevo sin precio se crea como hoy`() {
        abrir { ProductDetailView(product = null, viewModel = vm, onDismiss = {}) }
        campo("Nombre").performTextInput("Silla")
        toca("Crear")
        verify(exactly = 1) {
            vm.createProduct(
                any(), any(), any(), any(), any(), any(), any(), null, any(), any(), any(), any(), any(), any(), any(),
            )
        }
    }
}
