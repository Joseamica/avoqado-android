package com.avoqado.pos.tables.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

/** hz:9a3fa1e1:D4: Mesas en un aparato de 360 dp de ancho (N86 o celular). «Mesas» salía una letra por renglón. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de texto reales: con el modo viejo nada se parte
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class MesasEnPantallaAngostaTest {

    @get:Rule
    val compose = createComposeRule()

    private fun renglonesDe(texto: String): Int {
        val medidas = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(texto, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(medidas) }
        return medidas.single().lineCount
    }

    private fun encabezado(seleccionando: Boolean) = compose.setContent {
        AvoqadoTheme {
            Box(Modifier.padding(horizontal = AvoqadoTheme.spacing.lg)) {
                TablesHeader(selectionMode = seleccionando, selectedCount = 0, occupiedCount = 102, totalCount = 130, isLoading = false,
                    onAcciones = {}, onListo = {}, onRefresh = {}, onAbrirCuenta = {})
            }
        }
    }

    @Test
    fun `el titulo, el conteo y los botones caben cada uno en un renglon`() {
        encabezado(seleccionando = false)
        listOf("Mesas", "102/130 ocupadas", TEXTO_ABRIR_CUENTA, "Acciones").forEach { assertEquals(it, 1, renglonesDe(it)) }
    }

    @Test
    fun `al seleccionar dice cuentas, no cheques, en un renglon`() {
        encabezado(seleccionando = true)
        listOf("Seleccionar cuentas", "Ninguna seleccionada", "Listo").forEach { assertEquals(it, 1, renglonesDe(it)) }
    }

    @Test
    fun `tres mesas por renglon y todas del mismo alto, sin partir el nombre ni el importe`() {
        val hace105min = Instant.ofEpochMilli(System.currentTimeMillis() - 105 * 60_000L).toString()
        fun ocupada(n: String, total: Double) = OpenCheckSummary("o$n", total = total, createdAt = hace105min)
            .let { DiningTable("t$n", n, status = "OCCUPIED", currentOrder = null, openOrders = listOf(it)) }
        compose.setContent {
            AvoqadoTheme {
                Box(Modifier.padding(horizontal = AvoqadoTheme.spacing.lg)) {
                    TableAreaList(listOf(DiningTable("tM6", "M6"), ocupada("M8", 265.0), ocupada("M10", 12540.0), DiningTable("tM12", "M12")),
                        onTap = {}, onLongPress = {}, selectedIds = emptySet())
                }
            }
        }
        val tarjetas = listOf("M6", "M8", "M10", "M12").map {
            compose.onNodeWithContentDescription("Mesa $it", substring = true).getUnclippedBoundsInRoot()
        }
        tarjetas.forEach { assertEquals(74.dp.value, (it.bottom - it.top).value, 1f) }
        assertEquals(tarjetas[0].top, tarjetas[2].top)
        assertTrue(tarjetas[3].top > tarjetas[2].bottom)
    }

    @Test
    fun `los tiempos estan abajo del menu y un toque cambia a cual entra lo que se agrega`() {
        var elegido by mutableStateOf<String?>(null)
        compose.setContent {
            AvoqadoTheme { TiemposDelMenuAngosto(ServiceCourseSnapshot.DEFAULTS, elegido, aviso = null, onElegir = { elegido = it }) }
        }
        compose.onNodeWithText("Inmediato").assertIsSelected()
        compose.onNodeWithText("Aperitivos").performClick()
        assertEquals("Aperitivos", elegido)
        compose.onNodeWithText("Aperitivos").assertIsSelected()
        compose.onNodeWithText("Inmediato").performClick()
        assertNull(elegido)
    }

    @Test
    fun `el negocio que no usa tiempos no ve esa fila`() {
        compose.setContent { AvoqadoTheme { TiemposDelMenuAngosto(ServiceCourseSnapshot.DEFAULTS.take(1), null, aviso = "Aviso", onElegir = {}) } }
        compose.onNodeWithText("Inmediato").assertDoesNotExist()
        compose.onNodeWithText("Aviso").assertDoesNotExist()
    }

    @Test
    fun `la lupa cabe junto a Productos y Combos, y no sale en Combos, donde no se busca`() {
        var combos by mutableStateOf(false)
        var buscar = 0
        compose.setContent { AvoqadoTheme { PestanasDelMenuAngosto(combos, onCombos = { combos = it }, onBuscar = { buscar++ }) } }
        listOf("Productos", "Combos y paquetes").forEach { assertEquals(it, 1, renglonesDe(it)) }
        compose.onNodeWithContentDescription("Buscar").performClick()
        assertEquals(1, buscar)
        compose.onNodeWithText("Combos y paquetes").performClick()
        compose.onNodeWithText("Combos y paquetes").assertIsSelected()
        compose.onNodeWithContentDescription("Buscar").assertDoesNotExist()
    }

    @Test
    fun `Pagar con su importe y Guardar caben en un renglon`() {
        compose.setContent {
            AvoqadoTheme {
                TableCheckPanel(
                    check = OrderDetail(id = "o1", items = listOf(OrderDetailItem(id = "i1", productId = "a", productName = "Arrachera", unitPrice = 12540.0, total = 12540.0))),
                    isLoadingCheck = false, pendingLines = emptyList(), selectedCourse = null, availableCourses = emptyList(), hideSent = false,
                    isSending = false, onToggleHideSent = {}, onSelectCourse = {}, onAddCourse = {}, onRemovePending = {}, onSentItemTap = {},
                    pendingCount = 0, pendingTotalCents = 0, saldo = TableOrderViewModel.SaldoDeMesa.soloSaldo(1254000),
                    saldoDeMesaConocido = true, cuentaCompletaAqui = true, cargandoCuenta = false, onEnviar = {}, onPagar = {}, onGuardar = {},
                )
            }
        }
        listOf("Pagar \$12540.00", "Guardar").forEach { assertEquals(it, 1, renglonesDe(it)) }
    }
}
