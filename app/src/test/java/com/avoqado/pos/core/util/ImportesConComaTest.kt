package com.avoqado.pos.core.util

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.data.model.ArticleModifier
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.estimates.data.model.Estimate
import com.avoqado.pos.estimates.data.model.EstimateItem
import com.avoqado.pos.orders.data.model.RefundState
import com.avoqado.pos.orders.data.model.refundBadgeLabelFor
import com.avoqado.pos.payment.presentation.TipSelectionScreen
import com.avoqado.pos.payment.presentation.formatCompactAmount
import com.avoqado.pos.pos.data.model.resumenDelPeso
import com.avoqado.pos.pos.presentation.checkout.NumericKeypadView
import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.model.AreaTicketData
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.ServiceChargeOption
import com.avoqado.pos.tables.data.TableOrder
import com.avoqado.pos.tables.presentation.SaldoDeLaHoja
import com.avoqado.pos.tables.presentation.textoCobrarCuenta
import com.avoqado.pos.tables.presentation.textoCuentaEnPlano
import com.avoqado.pos.transactions.data.model.AmountOperator
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:2218efb2:D5: todo importe que el POS ENSEÑA (pantalla y papel) lleva coma de miles y dos decimales, también en una tablet
 * dejada en español de España (ahí `String.format` sin idioma daba «$20,00»).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ImportesConComaTest {

    @get:Rule val rule = createComposeRule()

    private lateinit var original: Locale

    @Before fun aparatoEnEspana() {
        original = Locale.getDefault()
        Locale.setDefault(Locale("es", "ES"))
    }

    @After fun restaurar() { Locale.setDefault(original) }

    private val casos = mapOf(1250.0 to "$1,250.00", 999.99 to "$999.99", 0.0 to "$0.00", -1250.0 to "-$1,250.00")

    @Test
    fun `cuenta de la mesa`() {
        casos.forEach { (importe, texto) ->
            val cuenta = OpenCheckSummary(id = "c", orderNumber = "1", total = importe)
            assertEquals(texto, cuenta.totalDisplay)
            assertEquals(texto, textoCuentaEnPlano(cuenta))
            assertEquals(texto, TableOrder(id = "o", orderNumber = "1", total = importe).totalDisplay)
        }
        val cuenta = OpenCheckSummary(id = "c", orderNumber = "1", total = 2500.0)
        assertEquals("Cobrar lo que falta • $1,250.00", textoCobrarCuenta(cuenta, SaldoDeLaHoja("c", 250_000, 125_000, 125_000)))
        assertEquals("$1,250.00", ServiceChargeOption(id = "s", value = 1250.0).valorExacto)
        assertEquals("> $1,250.00", AmountOperator.GREATER_THAN.summary(1250.0, null))
        assertEquals("$999.99 – $1,250.00", AmountOperator.BETWEEN.summary(999.99, 1250.0))
        assertEquals("Reembolso parcial: $1,250.00", refundBadgeLabelFor(RefundState.PARTIAL, 1250.0))
    }

    @Test
    fun articulos() {
        casos.forEach { (importe, texto) ->
            assertEquals(texto, ArticleProduct(id = "p", price = importe).displayPrice)
            assertEquals(texto, CreditPack(id = "k", price = importe).displayPrice)
            assertEquals(texto, AdminDiscount(id = "d", type = "FIXED_AMOUNT", value = importe).formattedValue)
        }
        assertEquals("+$1,250.00", ArticleModifier(id = "m", price = 1250.0).displayPrice)
    }

    @Test
    fun presupuestos() {
        casos.forEach { (importe, texto) ->
            assertEquals(texto, Estimate(id = "e", total = importe).displayTotal)
            val renglon = EstimateItem(id = "i", unitPrice = importe, total = importe)
            assertEquals(texto, renglon.displayUnitPrice)
            assertEquals(texto, renglon.displayTotal)
        }
    }

    @Test
    fun `papel - importes`() {
        casos.forEach { (importe, texto) ->
            val cents = (importe * 100).toInt()
            assertEquals(texto, ReceiptItem(name = "x", quantity = 1, unitPrice = cents, totalPrice = cents).formattedPrice)
            assertEquals(texto, AreaTicketData(areaTicketCode = "1", areaName = "A", items = emptyList(), totalCents = cents).formattedTotal)
            assertEquals(texto, ReceiptData("1", "", emptyList(), 0, 0, total = 0, paymentMethod = null, venueName = "v").formattedAmount(cents))
        }
        assertEquals("0.500 kg × $1,250.00/kg", resumenDelPeso(0.5, 1250.0))
    }

    @Test
    fun `papel - el vale cabe en 32 y 48 columnas con importes grandes`() {
        listOf(PaperWidth.MM58, PaperWidth.MM80).forEach { papel ->
            listOf(12_345_678 to "$123,456.78", -12_345_678 to "-$123,456.78").forEach { (cents, texto) ->
                val vale = AreaTicketData(
                    areaTicketCode = "9470000015",
                    areaName = "Area",
                    items = listOf(ReceiptItem(name = "UN PRODUCTO CON NOMBRE MUY LARGO DE VERDAD", quantity = 1, unitPrice = cents, totalPrice = cents)),
                    totalCents = cents,
                )
                val filas = String(ESCPOSPrinter(paperWidth = papel).generateAreaTicket(vale), Charsets.ISO_8859_1)
                    .split('\n')
                    .map { it.replace(Regex("\u001B[!Ea][\\s\\S]|\u001D![\\s\\S]"), "") }
                    .filter { texto in it }
                assertEquals("renglón y total en $papel", 2, filas.size)
                filas.forEach {
                    assertTrue("«$it» no cabe en ${papel.charsPerLine}", it.length <= papel.charsPerLine)
                    assertTrue("el importe no va pegado al nombre: «$it»", it.endsWith(" $texto"))
                }
            }
        }
    }

    @Test
    fun propina() {
        rule.setContent { TipSelectionScreen(amountCents = 125_000, tipSuggestions = listOf(10), onTipSelected = {}, onSkip = {}) }
        rule.onNodeWithText("Continuar ($1,250.00)").assertExists()
    }

    @Test
    fun `teclado de Cobrar y billetes`() {
        rule.setContent { NumericKeypadView(amountCents = 125_000, onAmountChange = {}, onAddToCart = {}) }
        rule.onNodeWithText("$1,250.00").assertExists()
        assertEquals("$1,000", formatCompactAmount(100_000))
        assertEquals("$500", formatCompactAmount(50_000))
        assertEquals("$1,250.50", formatCompactAmount(125_050))
    }
}
