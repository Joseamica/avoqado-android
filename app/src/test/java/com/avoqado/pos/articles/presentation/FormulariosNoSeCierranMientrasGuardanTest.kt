package com.avoqado.pos.articles.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.articles.data.model.ArticleModifier
import com.avoqado.pos.articles.data.model.ModifierGroup
import com.avoqado.pos.articles.presentation.categories.CategoryFormSheet
import com.avoqado.pos.articles.presentation.coupons.CouponFormSheet
import com.avoqado.pos.articles.presentation.creditpacks.CreditPackFormSheet
import com.avoqado.pos.articles.presentation.discounts.DiscountFormSheet
import com.avoqado.pos.articles.presentation.modifiers.ModifierDetailSheet
import com.avoqado.pos.articles.presentation.modifiers.ModifierGroupFormSheet
import com.avoqado.pos.articles.presentation.options.CreateOptionSheet
import com.avoqado.pos.articles.presentation.products.ProductDetailView
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * hz:94a235df:D20: los formularios de «Artículos» se cerraban con la ✕ o «Atrás» con el guardado en camino; si fallaba, lo capturado
 * se perdía.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class FormulariosNoSeCierranMientrasGuardanTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var abierta by mutableStateOf(true)
    private val guardando = MutableStateFlow(true)
    private val vm = mockk<ArticlesViewModel>(relaxed = true) {
        every { isSaving } returns guardando
        every { isLoading } returns MutableStateFlow(false)
        every { products } returns MutableStateFlow(emptyList())
        every { categories } returns MutableStateFlow(emptyList())
        every { discounts } returns MutableStateFlow(emptyList())
        every { lecturas } returns MutableStateFlow(emptyMap())
        every { listasNegadas } returns MutableStateFlow(emptySet())
        every { rawMaterialResults } returns MutableStateFlow(emptyList())
        every { avisoDeInsumos } returns MutableStateFlow(null)
        every { puedeLeerElMenu } returns true
        every { puedeLeerDescuentos } returns true
        every { puede(any()) } returns true
    }

    @After fun soltar() {
        PantallaDelPos.guardandoAlta.value = false
    }

    private fun atras() {
        rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun probar(titulo: String, formulario: @Composable (cerrar: () -> Unit) -> Unit) {
        rule.setContent { AvoqadoTheme { if (abierta) formulario { abierta = false } } }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Cerrar").assertIsNotEnabled()
        rule.onNodeWithText("Guardando…").assertIsDisplayed()
        atras()
        assertTrue("«Atrás» lo cerró a medio guardado", abierta)
        rule.onNodeWithText(titulo).assertIsDisplayed()
        assertTrue("las pestañas y el cambio de persona esperan", PantallaDelPos.guardandoAlta.value)

        rule.runOnIdle { guardando.value = false }
        rule.waitForIdle()
        assertFalse("sin guardado las pestañas quedan libres", PantallaDelPos.guardandoAlta.value)
        rule.onNodeWithText("Guardando…").assertDoesNotExist()
        rule.onNodeWithContentDescription("Cerrar").assertIsEnabled().performClick()
        rule.waitForIdle()
        assertFalse("sin guardado la ✕ cierra", abierta)
    }

    @Test fun categoria() = probar("Nueva categoría") { CategoryFormSheet(null, vm, it) }

    @Test fun cupon() = probar("Nuevo cupón") { CouponFormSheet(null, vm, it) }

    @Test fun paquete() = probar("Nuevo paquete") { CreditPackFormSheet(null, vm, it) }

    @Test fun descuento() = probar("Nuevo descuento") { DiscountFormSheet(null, vm, it) }

    @Test fun `grupo de modificadores`() = probar("Nuevo grupo") { ModifierGroupFormSheet(null, vm, it) }

    @Test fun modificador() = probar("Editar modificador") { ModifierDetailSheet("g-1", ArticleModifier("m-1", "Extra queso"), vm, it) }

    @Test fun opcion() = probar("Nueva opción") { CreateOptionSheet(vm, it) }

    @Test fun producto() = probar("Nuevo producto") { ProductDetailView(null, vm, it) }

    /** «Nueva opción» se quedaba abierta sin decir por qué: el motivo salía detrás, en la lista. */
    @Test fun `opcion que falla dice el motivo en la hoja`() {
        guardando.value = false
        every { vm.errorMessage } returns MutableStateFlow("Sin conexión. Revisa la red e inténtalo de nuevo.")
        every { vm.createProductOption(any(), any(), any()) } answers { thirdArg<(Boolean) -> Unit>().invoke(false) }
        rule.setContent { AvoqadoTheme { if (abierta) CreateOptionSheet(vm) { abierta = false } } }
        rule.onNodeWithText("Nombre de la opción").performTextInput("Talla")
        rule.onNodeWithText("Valor 1").performTextInput("Grande")
        rule.onNodeWithText("Crear").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Sin conexión. Revisa la red e inténtalo de nuevo.").assertIsDisplayed()
        assertTrue("con el fallo la hoja se queda con lo escrito", abierta)
    }

    /** hz:212e7ce1:D2 (Codex r2 #3): lo que se toca o se escribe con el guardado en camino no va en él, y al terminar bien la hoja se cierra. */
    @Test fun `mientras guarda la hoja no se puede tocar ni se sigue escribiendo`() {
        guardando.value = false
        val grupo = ModifierGroup("g-1", "Leches", allowMultiple = false, modifiers = listOf(ArticleModifier("m-1", "Avena")))
        rule.setContent { AvoqadoTheme { ModifierGroupFormSheet(grupo, vm) {} } }
        val nombre = rule.onNodeWithText("Nombre del grupo (ej: Tamaño)")
        nombre.performClick()
        nombre.assertIsFocused()

        rule.runOnIdle { guardando.value = true }
        rule.waitForIdle()
        nombre.assertIsNotFocused()
        rule.onAllNodes(isToggleable())[1].performClick()
        rule.onNodeWithContentDescription("Eliminar modificador").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Mín").assertDoesNotExist()
        rule.onNodeWithText("Eliminar").assertDoesNotExist()
        nombre.assertIsNotFocused()

        rule.runOnIdle { guardando.value = false }
        rule.waitForIdle()
        rule.onAllNodes(isToggleable())[1].performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Mín").assertIsDisplayed()
    }

    @Test fun `sin guardado atras cierra como siempre`() {
        guardando.value = false
        rule.setContent { AvoqadoTheme { if (abierta) CategoryFormSheet(null, vm) { abierta = false } } }
        rule.waitForIdle()
        atras()
        assertFalse(abierta)
    }
}
