package com.avoqado.pos.escritorio.teclado

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.designsystem.components.AtajosDeTeclado
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.Inyector
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartPanelView
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.DeshacerVales
import com.avoqado.pos.pos.presentation.cart.RenglonDeVale
import com.avoqado.pos.pos.presentation.cart.VentanaDelRenglonDeVale
import java.nio.file.Files
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** hz:310453f8:D2: la ventana de un producto de un vale en el POS de WINDOWS, con mouse, teclado y pistola. */
@OptIn(ExperimentalTestApi::class)
class RenglonDeValeEnLaEscenaTest {
    @BeforeTest fun contextoDeEscritorio() {
        if (runCatching { Escritorio.contexto }.isSuccess) return
        val carpeta = Files.createTempDirectory("Avoqado POS renglon de vale")
        Bitacora.iniciar(carpeta)
        val actividad = ActividadDeEscritorio(carpeta)
        Escritorio.instalar(actividad, Inyector.crear(actividad))
    }

    private class Salida {
        val dejar = mutableListOf<Int>()
        var vale = 0
        var cerrada = 0
        var atras = 0
    }

    private val bolillo = RenglonDeVale(
        itemId = "i", valeId = "v", renglonId = "r", codigo = "9470000015", producto = "Bolillo", productosDelVale = 3,
        importeCents = 7_000, piezas = 10, emitidas = 10, centavosPorPieza = 700, seQuitaSolo = true,
    )

    @Composable
    private fun EnWindows(salida: Salida, renglon: RenglonDeVale = bolillo, cambiando: Boolean = false) = CompositionLocalProvider(
        LocalEsEscritorio provides true,
        LocalConfiguration provides com.avoqado.escritorio.configuracionDeAndroid(1280.dp, 800.dp, 1f),
    ) {
        MaterialTheme {
            Column { repeat(3) { Button(onClick = { salida.atras++ }) { Text("Atrás $it") } } }
            VentanaDelRenglonDeVale(renglon, cambiando, onDejar = { salida.dejar += it }, onQuitarVale = { salida.vale++ }, onCerrar = { salida.cerrada++ })
        }
    }

    @Test fun `quitar solo este, dejar menos y quitar el vale - cada boton hace lo que dice`() = runComposeUiTest {
        val salida = Salida()
        setContent { EnWindows(salida) }
        onNodeWithText("Vale 9470000015 · 3 productos").assertExists()
        onNodeWithText("Quitar sólo éste").performClick()
        onNodeWithContentDescription("Menos").performClick()
        onNodeWithContentDescription("Menos").performClick()
        onNodeWithText("$56.00").assertExists()
        onNodeWithText("Dejar 8 piezas").performClick()
        onNodeWithText("Quitar el vale completo").performClick()
        runOnIdle { assertEquals(listOf(0, 8), salida.dejar); assertEquals(1, salida.vale) }
    }

    @Test fun `el mas solo regresa hasta lo que traia el vale, tambien tecleado`() = runComposeUiTest {
        val salida = Salida()
        setContent { EnWindows(salida, bolillo.copy(piezas = 8, importeCents = 5_600)) }
        onNodeWithContentDescription("Más").performClick()
        onNodeWithContentDescription("Más").performClick()
        onNodeWithContentDescription("Más").assertIsNotEnabled()
        onNode(hasSetTextAction()).performClick()
        onNode(hasSetTextAction()).performTextInput("40")
        onNodeWithText("Dejar 10 piezas").performClick()
        runOnIdle { assertEquals(listOf(10), salida.dejar) }
    }

    @Test fun `por peso no hay piezas, y con un servidor de antes solo se quita el vale completo`() = runComposeUiTest {
        var renglon by mutableStateOf(bolillo.copy(producto = "Jamón", piezas = 1, emitidas = 1, centavosPorPieza = null))
        val salida = Salida()
        setContent { EnWindows(salida, renglon) }
        onNodeWithContentDescription("Menos").assertDoesNotExist()
        onNodeWithText("Quitar sólo éste").assertExists()
        renglon = renglon.copy(seQuitaSolo = false)
        waitForIdle()
        onNodeWithText("Quitar sólo éste").assertDoesNotExist()
        onNodeWithText("Se quitarán los 3 productos del vale", substring = true).assertExists()
        onNodeWithText("Quitar el vale completo").performClick()
        runOnIdle { assertEquals(1, salida.vale) }
    }

    @Test fun `mientras contesta el servidor los botones no se tocan y dice Quitando`() = runComposeUiTest {
        val salida = Salida()
        setContent { EnWindows(salida, cambiando = true) }
        onNodeWithText("Quitando…").assertIsNotEnabled()
        onNodeWithText("Quitar el vale completo").assertIsNotEnabled()
        onNodeWithContentDescription("Menos").assertIsNotEnabled()
    }

    @Test fun `Esc cierra sin cambiar nada, y F3, F12 y Esc no llegan a la venta`() = runComposeUiTest {
        val salida = Salida()
        setContent { EnWindows(salida) }
        runOnIdle { for (t in listOf(Key.F3, Key.F12, Key.Escape)) assertFalse(AtajosDeTeclado.atender(t), "$t") }
        onNodeWithText("Quitar sólo éste").performSemanticsAction(SemanticsActions.RequestFocus)
        onNodeWithText("Quitar sólo éste").performKeyInput { pressKey(Key.Escape) }
        runOnIdle { assertEquals(1, salida.cerrada); assertTrue(salida.dejar.isEmpty()); assertEquals(0, salida.vale) }
    }

    @Test fun `el Enter de la pistola no quita nada con el foco en un boton`() = runComposeUiTest {
        val salida = Salida()
        setContent { EnWindows(salida) }
        for (boton in listOf("Quitar sólo éste", "Quitar el vale completo")) {
            onNodeWithText(boton).performSemanticsAction(SemanticsActions.RequestFocus)
            onNodeWithText(boton).performKeyInput { pressKey(Key.Enter); pressKey(Key.Spacebar) }
        }
        runOnIdle { assertTrue(salida.dejar.isEmpty()); assertEquals(0, salida.vale) }
    }

    // MARK: - el carrito

    @Composable
    private fun Carrito(cart: CartState, deshacer: DeshacerVales?, onTocar: (CartItem) -> Unit, onDeshacer: () -> Unit) {
        val context = Escritorio.contexto
        CompositionLocalProvider(
            LocalContext provides context, LocalConfiguration provides context.resources.configuration, LocalView provides View(context),
            LocalEsEscritorio provides true,
        ) {
            AvoqadoTheme {
                Box(Modifier.size(width = 480.dp, height = 700.dp)) {
                    CartPanelView(
                        deshacerVales = deshacer, onDeshacerVales = onDeshacer,
                        cartState = cart, onCharge = {}, onItemTap = onTocar, onClearCart = {}, onAddCustomAmount = {}, onTarjetaDeRegalo = {},
                        onUsarPuntos = null, onDiscountTap = {}, customerName = null, onCustomerRemove = {}, onSplitPayment = {},
                        onRemoveStampReward = {}, avisoDescuentoDelCliente = null, onQuitarDescuentoDelCliente = {},
                        onAccionDescuentoDelCliente = {}, anticiposDelCliente = {}, premioPorVer = null, sucursal = null, conTipoSinProductos = false,
                    )
                }
            }
        }
    }

    @Test fun `tocar un producto de un vale lo abre aunque tenga candado`() = runComposeUiTest {
        val tocados = mutableListOf<String>()
        val deVale = CartItem(
            id = "v", type = CartItemType.CustomAmount, name = "Jamón", unitPrice = 16_900, areaTicketId = "vale", areaTicketLineId = "r", locked = true,
        )
        setContent { Carrito(CartState(items = listOf(deVale)), null, onTocar = { tocados += it.id }, onDeshacer = {}) }
        onNodeWithText("Jamón").performClick()
        runOnIdle { assertEquals(listOf("v"), tocados) }
    }

    @Test fun `la franja de Deshacer sale con productos y tambien con el carrito vacio`() = runComposeUiTest {
        var cart by mutableStateOf(CartState())
        var deshechos = 0
        val franja = DeshacerVales("Quitaste Queso", emptyList(), "venta", emptyList())
        setContent { Carrito(cart, franja, onTocar = {}, onDeshacer = { deshechos++ }) }
        onNodeWithText("Quitaste Queso").assertExists()
        onNodeWithText("Deshacer").performClick()
        cart = CartState(items = listOf(CartItem(id = "agua", type = CartItemType.CustomAmount, name = "Agua", unitPrice = 2_500)))
        waitForIdle()
        onNodeWithText("Deshacer").performClick()
        runOnIdle { assertEquals(2, deshechos) }
    }

    @Test fun `Tab da la vuelta dentro de la ventana y nunca toca la pantalla de atras`() = runComposeUiTest {
        val salida = Salida()
        setContent { EnWindows(salida) }
        val visitados = mutableSetOf<Int>()
        repeat(20) {
            onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
            val conFoco = onAllNodes(isFocused()).fetchSemanticsNodes()
            assertTrue(conFoco.none { n -> n.config.any { (_, v) -> v.toString().contains("Atrás") } }, "el foco se salió en el Tab ${it + 1}")
            visitados += conFoco.map { n -> n.id }
        }
        assertTrue(visitados.size >= 4, "Tab sí recorre la ventana: ${visitados.size}")
        runOnIdle { assertEquals(0, salida.atras) }
    }
}
