package com.avoqado.pos.pos.presentation.checkout

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** hz:0e9fdf20:D1: el aviso del anticipo en el carrito, montado en el del teléfono, que es el que ya olvidó pasar parámetros. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h1600dp")
class AnticipoDelClientePantallaTest {
    @get:Rule val rule = createComposeRule()

    private val abiertas = mutableListOf<String>()
    private var venta by mutableStateOf(ventaCon("corte"))
    private val respuesta = MutableStateFlow(AnticiposDeHoy())

    private fun ventaCon(vararg productos: String) = CartState(
        items = productos.map { CartItem(type = CartItemType.ProductItem(it), name = "Producto $it", unitPrice = 50000) },
    )
    private fun sinUsar(cita: String) = AnticipoSinUsar(cita, startsAt = "2026-12-28T22:00:00.000Z", amount = "300")
    private fun cuenta(cita: String, faltan: String) = CuentaConAnticipo(
        cita, "orden-$cita", "RES-10000077", guestName = "Ana", startsAt = "2026-12-28T16:00:00.000Z", productIds = listOf("corte"), remaining = faltan,
    )
    private val CUENTA_ABIERTA = "La cuenta de la cita de Ana de hoy a las 10:00 a. m. ya está abierta"
    private val YA_SE_COBRO = "La cita de Ana de hoy a las 10:00 a. m. ya se cobró"

    private fun montar(
        deHoy: AnticiposDeHoy = AnticiposDeHoy(listOf(sinUsar("cita-1"), sinUsar("cita-2"))),
        puede: Boolean = true,
        ordenes: Set<String> = emptySet(),
        textoDe: (AnticipoSinUsar) -> String = { "aviso de ${it.reservationId}" },
    ) {
        respuesta.value = deHoy
        val vm = mockk<AnticipoDelClienteViewModel> {
            every { this@mockk.deHoy } returns respuesta
            every { puedeAbrir } returns puede
            every { texto(any<AnticipoSinUsar>()) } answers { textoDe(firstArg()) }
            every { texto(any<CuentaConAnticipo>()) } answers { textoDeLaCuenta(firstArg(), "10:00 a. m.") }
        }
        rule.setContent {
            AvoqadoTheme {
                IPhoneCartSheet(
                    cartState = venta,
                    buscandoCliente = false,
                    saldoSinConfirmar = null,
                    onItemTap = {},
                    onCharge = {},
                    onClearCart = {},
                    onSaveCart = {},
                    onAddCustomAmount = {},
                    onTarjetaDeRegalo = null,
                    onUsarPuntos = null,
                    onRemoveItem = {},
                    deshacerVales = null,
                    onDeshacerVales = {},
                    onDiscountTap = {},
                    staffName = "Caja",
                    onStaffTap = {},
                    sucursal = null,
                    onSplitPayment = {},
                    onRemoveStampReward = {},
                    premioEditable = true,
                    avisoDescuentoDelCliente = null,
                    onQuitarDescuentoDelCliente = {},
                    onAccionDescuentoDelCliente = {},
                    anticiposDelCliente = { AnticiposDelClienteRows(vm, venta, ordenes) { abiertas += it } },
                    onCustomerRemove = {},
                    clienteQuitable = true,
                    premioPorVer = null,
                    onDismiss = {},
                )
            }
        }
    }

    @Test fun `un renglon por anticipo y cada boton abre su propia cita`() {
        montar()
        rule.onNodeWithText("aviso de cita-1").assertExists()
        rule.onNodeWithText("aviso de cita-2").assertExists()
        rule.onAllNodesWithText("Abrir su cita").assertCountEquals(2)
        rule.onAllNodesWithText("Abrir su cita")[1].performScrollTo().performClick()
        assertEquals(listOf("cita-2"), abiertas)
    }

    @Test fun `sin permiso para ver reservaciones no hay boton`() {
        montar(puede = false)
        rule.onNodeWithText("aviso de cita-1").assertExists()
        rule.onNodeWithText("Abrir su cita").assertDoesNotExist()
    }

    @Test fun `P1 dos citas - la que no se ha usado y la de la cuenta abierta salen juntas, y la cuenta va sin boton`() {
        montar(AnticiposDeHoy(listOf(sinUsar("cita-1")), listOf(cuenta("cita-2", "500"))))
        rule.onNodeWithText("aviso de cita-1").assertExists()
        rule.onNodeWithText(CUENTA_ABIERTA, substring = true).assertExists()
        rule.onAllNodesWithText("Abrir su cita").assertCountEquals(1)
    }

    @Test fun `P1 la ya cobrada sale con su producto en la venta y se va al quitarlo`() {
        venta = ventaCon("corte", "shampoo")
        montar(AnticiposDeHoy(cuentas = listOf(cuenta("cita-1", "0"))))
        rule.onNodeWithText(YA_SE_COBRO, substring = true).assertExists()
        venta = ventaCon("shampoo")
        rule.onNodeWithText(YA_SE_COBRO, substring = true).assertDoesNotExist()
        venta = ventaCon("shampoo", "corte")
        rule.onNodeWithText(YA_SE_COBRO, substring = true).assertExists()
    }

    @Test fun `la venta que ya es de una cita no avisa de ninguna, y la de una mesa no avisa de su cuenta`() {
        venta = ventaCon("corte").copy(reservationId = "cita-9")
        montar(AnticiposDeHoy(listOf(sinUsar("cita-1")), listOf(cuenta("cita-2", "500"))), ordenes = setOf("orden-cita-2"))
        rule.onNodeWithText("aviso de cita-1").assertDoesNotExist()
        rule.onNodeWithText(CUENTA_ABIERTA, substring = true).assertDoesNotExist()
        venta = ventaCon("corte")
        rule.onNodeWithText("aviso de cita-1").assertExists()
        rule.onNodeWithText(CUENTA_ABIERTA, substring = true).assertDoesNotExist()
    }

    /** Antes de marcar nada ya se sabe que su cuenta está en otro lado. */
    @Test fun `P1 con el carrito vacio tambien se ve la cuenta abierta`() {
        venta = CartState()
        montar(AnticiposDeHoy(cuentas = listOf(cuenta("cita-1", "500"), cuenta("cita-2", "0"))))
        rule.onNodeWithText(CUENTA_ABIERTA, substring = true, useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText(YA_SE_COBRO, substring = true).assertDoesNotExist()
    }

    // MARK: - Siempre a la vista (hallazgo 3)

    @Config(qualifiers = "w360dp-h640dp")
    @Test fun `P1 con muchos productos el aviso se ve sin deslizar, en un telefono`() = seVeSinDeslizar(lista = 150)

    /** El carrito de una ventana de 1366×768. */
    @Config(qualifiers = "w480dp-h690dp")
    @Test fun `P1 con muchos productos el aviso se ve sin deslizar, en una ventana de WINDOWS`() = seVeSinDeslizar(lista = 200)

    /** Con ocho avisos, que no caben: se leen los primeros, los demás se deslizan en lo suyo, y la lista y los botones siguen ahí. */
    private fun seVeSinDeslizar(lista: Int) {
        venta = ventaCon(*(1..30).map { "$it" }.toTypedArray())
        montar(AnticiposDeHoy((1..8).map { sinUsar("cita-$it") }))
        aLaVista("aviso de cita-1").assertIsDisplayed()
        aLaVista("aviso de cita-8").assertIsNotDisplayed()
        aLaVista("Producto 1").assertIsDisplayed()
        aLaVista("Guardar carrito").assertIsDisplayed()

        val laLista = hasScrollAction() and hasAnyDescendant(hasText("Producto 30"))
        rule.onNode(laLista, useUnmergedTree = true).assertHeightIsAtLeast(lista.dp)
        rule.onNode(laLista and hasAnyDescendant(hasText("aviso de cita-1")), useUnmergedTree = true).assertDoesNotExist()

        aLaVista("aviso de cita-8").performScrollTo().assertIsDisplayed()
        aLaVista("Producto 1").assertIsDisplayed()
    }

    @Config(qualifiers = "w360dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // medidas de letra reales: con el modo viejo nada se parte
    @Test fun `P1 lo que hay que quitar se lee sin deslizar, en un telefono`() = seLeeQueQuitar()

    @Config(qualifiers = "w480dp-h690dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun `P1 lo que hay que quitar se lee sin deslizar, en una ventana de WINDOWS`() = seLeeQueQuitar()

    /** Los textos más largos de cada aviso. Si «quítalo» queda bajo el borde de la franja, se cobra dos veces. */
    private fun seLeeQueQuitar() {
        val anticipo = sinUsar("cita-1").copy(guestName = "Ana López Hernández", amount = "1250")
        val cuenta = cuenta("cita-2", "1250").copy(guestName = "Ana López Hernández")
        val sinReservaciones = { a: AnticipoSinUsar -> textoDelAnticipo(a, "10:00 a. m.", puedeAbrir = false) }
        venta = ventaCon(*(1..30).map { "$it" }.toTypedArray())
        montar(AnticiposDeHoy(listOf(anticipo)), puede = false, textoDe = sinReservaciones)
        seLee(sinReservaciones(anticipo), "quítalo de esta venta")
        respuesta.value = AnticiposDeHoy(cuentas = listOf(cuenta))
        rule.waitForIdle()
        seLee(textoDeLaCuenta(cuenta, "10:00 a. m."), "Si su servicio está en esta venta, quítalo.")
    }

    private fun seLee(texto: String, orden: String) {
        val medidas = mutableListOf<TextLayoutResult>()
        val nodo = aLaVista(texto).fetchSemanticsNode()
        nodo.config[SemanticsActions.GetTextLayoutResult].action!!(medidas)
        val termina = medidas.single().getBoundingBox(texto.indexOf(orden) + orden.length - 1).bottom
        assertTrue("«$orden» termina en $termina y se ven ${nodo.boundsInRoot.height} de ${nodo.size.height} px", termina <= nodo.boundsInRoot.height)
    }

    /** Sin mezclar: la hoja del teléfono entera es un nodo que se toca, y se quedaría con el texto de los avisos. */
    private fun aLaVista(texto: String) = rule.onNodeWithText(texto, useUnmergedTree = true)
}
