package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailModifier
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
    private var cuenta by mutableStateOf<OrderDetail?>(null)

    private fun mesa() = compose.setContent {
        AvoqadoTheme {
            TableCheckPanel(
                check = cuenta, isLoadingCheck = false, pendingLines = pendientes, queuedLines = enCola, selectedCourse = null, availableCourses = emptyList(),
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

    /** RT-1: decía «$80.00» con «−$20.00» abajo y, al enviarla, «$100.00» con lo mismo. Se lee igual en sus tres momentos, como en Cobrar. */
    @Test fun `el precio de lista y su rebaja se leen igual sin enviar, por sincronizar y enviado`() {
        mesa()
        fun seLee(momento: String) = listOf("$100.00", "−$20.00").forEach {
            compose.onNodeWithText(it, useUnmergedTree = true).assertExists("$momento: «$it»")
        }
        seLee("sin enviar")
        compose.runOnIdle { enCola = pendientes.map { it.copy(externalId = "sync:ronda:0") }; pendientes = emptyList() }
        seLee("por sincronizar")
        compose.runOnIdle {
            enCola = emptyList()
            cuenta = OrderDetail(id = "o1", total = 80.0, discountAmount = 20.0, items = listOf(OrderDetailItem("i1", "limonada", "Limonada", 1, 100.0, 100.0)),
                discounts = listOf(AppliedOrderDiscount("d1", "Hora feliz", 20.0, itemId = "i1")))
        }
        seLee("enviado")
    }

    /** hz:2eb4740a:D14 · «$10 menos» en 3 cafés de $50: los mismos centavos que en el carrito en los tres momentos. */
    @Test fun `P1 un monto en 3 piezas se lee igual sin enviar, por sincronizar y enviado`() {
        pendientes = listOf(PendingLine(tresConDiezMenos, null))
        mesa()
        fun seLee(momento: String, vararg textos: String) = textos.forEach {
            compose.onNodeWithText(it, useUnmergedTree = true).assertExists("$momento: «$it»")
        }
        seLee("sin enviar", "$150.00", "Promo de la tarde ($10 c/u)", "−$30.00")
        compose.runOnIdle { enCola = pendientes.map { it.copy(externalId = "sync:ronda:0") }; pendientes = emptyList() }
        seLee("por sincronizar", "$150.00", "Promo de la tarde ($10 c/u)", "−$30.00")
        compose.runOnIdle {
            enCola = emptyList()
            cuenta = OrderDetail(id = "o1", total = 120.0, discountAmount = 30.0, items = listOf(OrderDetailItem("i1", "cafe", "Café", 3, 50.0, 150.0)),
                discounts = listOf(AppliedOrderDiscount("d1", "Promo de la tarde", 30.0, itemId = "i1")))
        }
        seLee("enviado", "$150.00", "Promo de la tarde", "−$30.00")
    }

    /** hz:2eb4740a:D14 · 117.571 kg con «$10.50 menos por kilo»: ni el nombre se corta ni «Quitar» se sale. */
    @Test fun `con la letra al maximo un nombre largo con su monto por kilo se lee entero y Quitar sigue a la vista`() {
        RuntimeEnvironment.setFontScale(2f)
        pendientes = listOf(PendingLine(limonada.copy(name = "Crema a granel", unitPrice = 18_000, weightKg = 117.571,
            automatico = limonada.automatico!!.copy(nombre = "Descuento de temporada larguísimo", porcentaje = 0.0, montoCents = 1_050)), null))
        mesa()
        listOf("Descuento de temporada larguísimo ($10.50/kg)", "−$1,234.50", "Quitar").forEach(::entero)
    }

    /** Se lee completo en 360 dp: ni «…» ni una palabra partida. */
    private fun entero(texto: String) {
        val nodo = compose.onNodeWithText(texto, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        assertTrue("«$texto» se sale", nodo.getUnclippedBoundsInRoot().run { left >= 0.dp && right <= 360.dp })
        val medida = mutableListOf<TextLayoutResult>().also { nodo.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { f -> f(it) } }.single()
        assertTrue("«$texto» sale cortado: ${medida.lineCount} renglones en ${medida.size}", !medida.multiParagraph.didExceedMaxLines)
        assertTrue("«$texto» sale partido: ${medida.size}", medida.size.width >= medida.multiParagraph.minIntrinsicWidth.toInt())
    }

    // MARK: - Elegir un renglón de la cuenta (hz:2eb4740a:D14)

    /** Con «$10 menos» quedan con el mismo importe o la misma rebaja: sólo los distingue lo que llevan. */
    private val dulces = listOf(
        OrderDetailItem("i1", "dulce", "Dulce", 1, 8.0, 13.0, modifiers = listOf(OrderDetailModifier("m1", "Fresa con crema batida", 2.0),
            OrderDetailModifier("m2", "Chispas de chocolate amargo", 2.0), OrderDetailModifier("m3", "Coco rallado", 1.0, notes = "aparte"))),
        OrderDetailItem("i2", "dulce", "Dulce", 1, 8.0, 13.0, seat = 3, modifiers = listOf(OrderDetailModifier("m4", "Nuez", 15.0))),
        OrderDetailItem("i3", "queso", "Queso", 1, 420.0, 357.0, weightQuantity = 0.85),
    )
    private val loQueLlevan = listOf("Fresa con crema batida, Chispas de chocolate amargo, Coco rallado (Nota: aparte)", "Nuez", "Asiento 3", "0.850 kg × $420.00/kg")

    @Test fun `al quitar un descuento de la cuenta se lee de cual de los dos dulces es`() {
        var quitado: String? = null
        compose.setContent {
            AvoqadoTheme {
                OrderDiscountsDialog(
                    available = emptyList(), configurados = 0, fueraDeHora = { null },
                    applied = dulces.map { AppliedOrderDiscount("d-${it.id}", "Promo de la tarde", 10.0, itemId = it.id) }, renglones = dulces,
                    seVeQuitar = true, enCurso = null, enLaCola = emptySet(), quitados = emptySet(), onApply = {}, onRemove = { quitado = it }, onDismiss = {},
                )
            }
        }
        loQueLlevan.forEach(::entero)
        val nuez = compose.onNodeWithText("Nuez", useUnmergedTree = true).performScrollTo().getUnclippedBoundsInRoot()
        val quitar = compose.onAllNodesWithText("Quitar")[1]
        assertTrue("va en su fila", quitar.getUnclippedBoundsInRoot().run { top < nuez.bottom && bottom > nuez.top })
        quitar.performClick()
        assertEquals("d-i2", quitado)
    }

    @Test fun `al separar la cuenta se lee cual de los dos dulces de 13 es`() {
        var separados: List<String>? = null
        compose.setContent { AvoqadoTheme { SplitCheckDialog(dulces, onDismiss = {}, onConfirm = { separados = it }) } }
        assertEquals(2, compose.onAllNodesWithText("$13.00", useUnmergedTree = true).fetchSemanticsNodes().size)
        loQueLlevan.forEach(::entero)
        compose.onNodeWithText("Nuez").performClick()
        compose.onNodeWithText("Separar y cobrar").performClick()
        assertEquals(listOf("i2"), separados)
    }

    @Test fun `con la letra al maximo los extras se leen enteros al quitar y al separar`() {
        RuntimeEnvironment.setFontScale(2f)
        var separar by mutableStateOf(false)
        compose.setContent {
            AvoqadoTheme {
                if (separar) SplitCheckDialog(dulces, onDismiss = {}, onConfirm = {})
                else OrderDiscountsDialog(
                    available = emptyList(), configurados = 0, fueraDeHora = { null },
                    applied = listOf(AppliedOrderDiscount("d1", "Promo de la tarde", 10.0, itemId = "i1")), renglones = dulces,
                    seVeQuitar = true, enCurso = null, enLaCola = emptySet(), quitados = emptySet(), onApply = {}, onRemove = {}, onDismiss = {},
                )
            }
        }
        entero(loQueLlevan.first())
        separar = true
        compose.waitForIdle()
        entero(loQueLlevan.first())
    }

    /** Ya en cocina, la rebaja sigue dicha bajo su producto. El precio del renglón es el de lista, como antes. */
    @Test fun `enviado conserva el nombre de su descuento y su precio de siempre`() {
        pendientes = emptyList()
        cuenta = OrderDetail(id = "o1", total = 105.0, discountAmount = 25.0,
            items = listOf(OrderDetailItem("i1", "limonada", "Limonada", 1, 100.0, 100.0), OrderDetailItem("i2", "agua", "Agua", 1, 30.0, 30.0)),
            discounts = listOf(AppliedOrderDiscount("d1", "Hora feliz", 20.0, itemId = "i1"), AppliedOrderDiscount("d2", "Cliente frecuente", 5.0)))
        mesa()
        fun leer(texto: String) = compose.onNodeWithText(texto, useUnmergedTree = true).performScrollTo().assertIsDisplayed().getBoundsInRoot()
        val rebaja = leer("Hora feliz")
        assertTrue("bajo la Limonada y sobre el Agua", rebaja.top >= leer("Limonada").bottom && rebaja.bottom <= leer("Agua").top)
        assertTrue("cabe en 360 dp", leer("−$20.00").right <= 360.dp)
        leer("$100.00")
        compose.onNodeWithText("Cliente frecuente", useUnmergedTree = true).assertDoesNotExist() // el de toda la cuenta no es de un producto
    }
}
