package com.avoqado.pos.auth.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.pos.presentation.cart.CartPanelView
import com.avoqado.pos.pos.presentation.cart.CartState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:23ae0a89:D3 · «¿A qué sucursal vas a entrar?», con dos y con sesenta sucursales. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ElegirSucursalPantallaTest {

    @get:Rule val rule = createComposeRule()

    private fun sucursal(id: String, nombre: String) = VenueData(id = id, name = nombre, role = "OWNER")

    @Test
    fun `con dos se ven las dos sin buscador, y mientras entra a una la otra no responde`() {
        val tocadas = mutableListOf<String>()
        var entrandoA by mutableStateOf<String?>(null)
        rule.setContent {
            ElegirSucursal(listOf(sucursal("n", "Norte"), sucursal("c", "Centro")), entrandoA, null) { tocadas += it; entrandoA = it }
        }
        rule.onNodeWithText("¿A qué sucursal vas a entrar?").assertIsDisplayed()
        rule.onNodeWithText("Buscar sucursal").assertDoesNotExist()

        rule.onNodeWithText("Norte").performClick()
        rule.onNodeWithText("Entrando…").assertIsDisplayed()
        rule.onNodeWithText("Centro").performClick()
        rule.onNodeWithText("Norte").performClick()
        assertEquals(listOf("n"), tocadas)
    }

    /** El aviso pide volver a tocar: si la lista se moviera al salir, el mismo punto caería en la sucursal de al lado. */
    @Test
    fun `al salir el aviso ningun renglon se mueve, con dos o con sesenta`() {
        var sucursales by mutableStateOf(listOf(sucursal("n", "Norte"), sucursal("c", "Centro")))
        var aviso by mutableStateOf<String?>(null)
        rule.setContent { ElegirSucursal(sucursales, null, aviso) {} }
        val dosAntes = rule.onNodeWithText("Centro").fetchSemanticsNode().boundsInRoot
        aviso = AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL
        assertEquals(dosAntes, rule.onNodeWithText("Centro").fetchSemanticsNode().boundsInRoot)
        rule.onNodeWithText(AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL).assertIsDisplayed()

        aviso = null
        sucursales = (1..60).map { sucursal("v$it", "Sucursal %02d".format(it)) }
        rule.onNodeWithTag("elegir-sucursal").performScrollToNode(hasText("Sucursal 30"))
        val sesentaAntes = rule.onNodeWithText("Sucursal 30").fetchSemanticsNode().positionInRoot
        aviso = AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL
        assertEquals(sesentaAntes, rule.onNodeWithText("Sucursal 30").fetchSemanticsNode().positionInRoot)
    }

    @Test
    fun `con sesenta llega a la ultima, busca sin acentos y el aviso se ve aunque la lista este abajo`() {
        val sesenta = listOf(sucursal("s", "Zócalo")) + (1..59).map { sucursal("v$it", "Sucursal %02d".format(it)) }
        var aviso by mutableStateOf<String?>(null)
        rule.setContent { ElegirSucursal(sesenta, null, aviso) {} }

        rule.onNodeWithTag("elegir-sucursal").performScrollToNode(hasText("Sucursal 59"))
        rule.onNodeWithText("Sucursal 59").assertIsDisplayed()
        aviso = AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL
        rule.onNodeWithText(AuthRepository.SIN_CONEXION_PARA_LA_SUCURSAL).assertIsDisplayed()

        rule.onNodeWithTag("elegir-sucursal").performScrollToNode(hasSetTextAction())
        rule.onNode(hasSetTextAction()).performTextInput("zocalo")
        rule.onNodeWithText("Zócalo").assertIsDisplayed()
        rule.onNodeWithText("Sucursal 01").assertDoesNotExist()
        rule.onNode(hasSetTextAction()).performTextInput("xx")
        rule.onNodeWithText("Ninguna sucursal tiene ese nombre.").assertIsDisplayed()
    }

    @Test
    fun `el carrito vacio dice la sucursal a quien tiene varias, y nada a quien tiene una`() {
        var sucursal by mutableStateOf<String?>("Norte")
        rule.setContent {
            CartPanelView(
                cartState = CartState(selectedStaffName = "Ana"),
                onCharge = {},
                onClearCart = {},
                onDiscountTap = {},
                onCustomerRemove = {},
                sucursal = sucursal,
                onSplitPayment = {},
                onRemoveStampReward = {},
                avisoDescuentoDelCliente = null,
                onQuitarDescuentoDelCliente = {},
                onAccionDescuentoDelCliente = {},
                premioPorVer = null,
            )
        }
        rule.onNodeWithText("Vendiendo: Ana").assertIsDisplayed()
        rule.onNodeWithText("Sucursal: Norte").assertIsDisplayed()
        sucursal = null
        rule.onNodeWithText("Sucursal:", substring = true).assertDoesNotExist()
    }
}
