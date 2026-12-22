package com.avoqado.pos.tables.presentation

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.NormalizedScaleReading
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.presentation.checkout.CapturaDePeso
import com.avoqado.pos.scale.ScaleConnectionState
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PiezaPorPesar
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:a9657299:D1: lo que ve el MESERO al vender por kilo en una mesa: los kilos y su importe, nunca «1×» a secas. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h1600dp")
class VenderPorKiloPantallaTest {

    @get:Rule
    val compose = createComposeRule()

    private fun pesada(id: String, kg: Double) =
        PendingLine(CartItem(id = id, type = CartItemType.ProductItem("a"), name = "Arrachera", unitPrice = 42000, weightKg = kg), null)
    private val enviada = OrderDetailItem(id = "i1", productId = "a", productName = "Arrachera", unitPrice = 420.0, total = 134.4, weightQuantity = 0.32)

    @Test
    fun `por enviar, por sincronizar y enviado dicen los kilos y su importe`() {
        compose.setContent {
            AvoqadoTheme {
                TableCheckPanel(
                    check = OrderDetail(id = "o1", items = listOf(enviada)), isLoadingCheck = false,
                    pendingLines = listOf(pesada("p", 0.85)), queuedLines = listOf(pesada("q", 0.5).copy(externalId = "sync:r:0")),
                    selectedCourse = null, availableCourses = emptyList(), hideSent = false, isSending = false,
                    onToggleHideSent = {}, onSelectCourse = {}, onAddCourse = {}, onRemovePending = {}, onSentItemTap = {},
                    pendingCount = 1, pendingTotalCents = 35700, saldo = TableOrderViewModel.SaldoDeMesa.soloSaldo(100),
                    saldoDeMesaConocido = true, cuentaCompletaAqui = true, cargandoCuenta = false, onEnviar = {}, onPagar = {}, onGuardar = {},
                )
            }
        }
        listOf("0.850 kg × $420.00/kg" to "$357.00", "0.500 kg × $420.00/kg" to "$210.00", "0.320 kg × $420.00/kg" to "$134.40").forEach { (kilos, importe) ->
            compose.onNodeWithText(kilos).assertExists()
            compose.onNodeWithText(importe).assertExists()
        }
    }

    @Test
    fun `separar dice los kilos, y lo que no es por kilo sigue igual`() {
        compose.setContent {
            AvoqadoTheme {
                SplitCheckDialog(listOf(enviada, OrderDetailItem(id = "i2", productId = "c", productName = "Café", quantity = 2, unitPrice = 45.0, total = 90.0)), {}, {})
            }
        }
        compose.onNodeWithText("1× Arrachera").assertExists()
        compose.onNodeWithText("0.320 kg × $420.00/kg").assertExists()
        compose.onNodeWithText("2× Café").assertExists()
        compose.onAllNodesWithText(" kg", substring = true).assertCountEquals(1)
    }

    /** «Repetir» con dos piezas del MISMO producto: la segunda ventana abre vacía y agrega la suya. */
    @Test
    fun `P1 dos capturas seguidas del mismo producto no comparten peso ni se cierran entre ellas`() {
        val arrachera = Product(id = "a", name = "Arrachera", priceValue = 420.0, soldByWeight = true)
        var cola by mutableStateOf(listOf(1, 2).map { PiezaPorPesar(CapturaDePeso(arrachera, it.toLong()), "o1", numero = it, de = 2) })
        val agregadas = mutableListOf<Pair<Long, Double>>()
        compose.setContent {
            AvoqadoTheme {
                Column {
                    cola.firstOrNull()?.let { pieza ->
                        VentanaDePeso(pieza, isTablet = true, scaleState = ScaleConnectionState.NotConfigured, onRetryScale = {},
                            onAdd = { apertura, kg -> agregadas += apertura to kg },
                            onDismiss = { apertura -> if (cola.firstOrNull()?.captura?.apertura == apertura) cola = cola.drop(1) })
                    }
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("0.85")
        compose.onNodeWithText("Agregar • $357.00").performClick()
        compose.waitForIdle()
        assertEquals("queda la segunda", listOf(2L), cola.map { it.captura.apertura })
        compose.onNodeWithText("Agregar").assertExists() // sin el peso de la anterior
        compose.mainClock.advanceTimeBy(600)
        compose.onNode(hasSetTextAction()).performTextInput("0.5")
        compose.onNodeWithText("Agregar • $210.00").performClick()
        compose.waitForIdle()
        assertEquals(listOf(1L to 0.85, 2L to 0.5), agregadas)
        compose.onAllNodesWithText("Peso").assertCountEquals(0)
    }

    /** Auditoría r1: la ventana siguiente se abre en el mismo lugar, con la pieza anterior todavía en el plato. */
    @Test
    fun `P1 un doble toque en Agregar no mete la segunda pieza con el peso de la primera`() {
        val arrachera = Product(id = "a", name = "Arrachera", priceValue = 420.0, soldByWeight = true)
        var cola by mutableStateOf(listOf(
            PiezaPorPesar(CapturaDePeso(arrachera, 1L), "o1", numero = 1, de = 2),
            PiezaPorPesar(CapturaDePeso(arrachera, 2L), "o1", numero = 2, de = 2, kgYaAgregados = 0.85),
        ))
        fun trama(kg: String) = ScaleConnectionState.Stable("Rhino", NormalizedScaleReading("rhino", netKg = kg, stable = true, observedAtEpochMillis = System.currentTimeMillis()))
        var bascula by mutableStateOf<ScaleConnectionState>(ScaleConnectionState.Ready("Rhino"))
        val agregadas = mutableListOf<Pair<Long, Double>>()
        compose.setContent {
            AvoqadoTheme {
                Column {
                    cola.firstOrNull()?.let { pieza ->
                        VentanaDePeso(pieza, isTablet = true, scaleState = bascula, onRetryScale = {},
                            onAdd = { apertura, kg -> agregadas += apertura to kg },
                            onDismiss = { apertura -> if (cola.firstOrNull()?.captura?.apertura == apertura) cola = cola.drop(1) })
                    }
                }
            }
        }
        compose.onNodeWithText("Pieza 1 de 2").assertExists()
        bascula = trama("0.850"); compose.waitForIdle()
        compose.onNodeWithText("Agregar • $357.00").performClick()
        compose.waitForIdle()

        Thread.sleep(5); bascula = trama("0.850"); compose.waitForIdle() // la primera sigue en el plato
        compose.onNodeWithText("Pieza 2 de 2: cambia la pieza de la báscula").assertExists()
        compose.onNodeWithText("Agregar").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Cerrar").performClick() // doble toque en la X: tampoco salta la segunda
        compose.waitForIdle()
        assertEquals(listOf(2L), cola.map { it.captura.apertura })

        compose.mainClock.advanceTimeBy(600)
        bascula = trama("0.500"); compose.waitForIdle()
        compose.onNodeWithText("Pieza 2 de 2").assertExists()
        compose.onNodeWithText("Agregar • $210.00").performClick()
        compose.waitForIdle()
        assertEquals(listOf(1L to 0.85, 2L to 0.5), agregadas)
    }
}
