package com.avoqado.pos.escritorio

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.payment.presentation.PagosDelCobro
import com.avoqado.pos.payment.presentation.VistaDelPagoMixto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PagoMixtoDisposicionTest {
    @Composable
    private fun EnContenidoDePago(ancho: Dp) {
        MaterialTheme {
            Box(Modifier.width(ancho)) {
                VistaDelPagoMixto(
                    cabecera = { Text("Dividir cuenta") },
                    cuenta = { Text("Pagos", Modifier.fillMaxWidth()) },
                    cobro = { Text("Monto", Modifier.fillMaxWidth()) },
                )
            }
        }
    }

    @Test fun `la ventana ancha con un contenido de pago de 839 dp conserva una columna`() = runComposeUiTest {
        setContent { EnContenidoDePago(839.dp) }
        val resumen = onNodeWithTag("ResumenPagoMixto").getUnclippedBoundsInRoot()
        val monto = onNodeWithTag("EditorPagoMixto").getUnclippedBoundsInRoot()
        assertEquals(resumen.left, monto.left)
        assertTrue(resumen.top >= monto.bottom)
    }

    @Test fun `840 dp muestran total con propina una sola vez junto a cuenta pago y saldo`() = runComposeUiTest {
        val cuenta = EstadoDeLaCuenta(100_000, 40_000, 60_000, 0, false,
            listOf(PagoDeLaCuenta("pago-efectivo", "Efectivo", 40_000, 0)))
        setContent {
            MaterialTheme {
                Box(Modifier.width(840.dp)) {
                    VistaDelPagoMixto(
                        cabecera = { Text("Dividir cuenta") },
                        cuenta = { PagosDelCobro(cuenta, onPropina = {}, propinaPorCobrarCents = 10_000) },
                        cobro = { Text("Monto") },
                    )
                }
            }
        }
        onNodeWithText("$1,000.00").assertExists()
        onNodeWithText("$100.00").assertExists()
        onNodeWithText("$1,100.00").assertExists()
        onNodeWithText("$400.00").assertExists()
        onNodeWithText("$700.00").assertExists()
        onNodeWithText("Total").assertExists()
        onNodeWithText("✓ Efectivo").assertExists()
    }

    @Test fun `840 dp en el contenido de pago colocan la cuenta a la izquierda del monto`() = runComposeUiTest {
        setContent { EnContenidoDePago(840.dp) }
        val resumen = onNodeWithTag("ResumenPagoMixto").getUnclippedBoundsInRoot()
        val monto = onNodeWithTag("EditorPagoMixto").getUnclippedBoundsInRoot()
        assertTrue(resumen.right <= monto.left)
        assertEquals(resumen.top, monto.top)
    }
}
