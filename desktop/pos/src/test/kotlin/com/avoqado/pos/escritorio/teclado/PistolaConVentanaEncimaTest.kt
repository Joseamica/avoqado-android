package com.avoqado.pos.escritorio.teclado

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoErrorToast
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.designsystem.components.ImmersiveWindow
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.giftcards.presentation.LectorHidDeLaVentana
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.checkout.CheckoutScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * hz:8ee25992:D1: en la PC, con una ventana con botones encima («Cobro con saldo recuperado»), lo que leía la pistola entraba a la venta de
 * atrás sin que la cajera lo viera. En ANDROID la ventana se queda con las teclas; en WINDOWS la pistola se capta antes que cualquier ventana.
 */
@OptIn(ExperimentalTestApi::class)
class PistolaConVentanaEncimaTest {
    private val banco = BancoDeEscritorio("Avoqado POS pistola con ventana encima")
    private lateinit var carrito: CartViewModel
    @AfterTest fun soltar() = banco.soltar()

    private val agua = Product(id = "agua", name = "Agua fresca", priceValue = 25.0, sku = "AGU-1")
    private val queso = Product(id = "queso", name = "Queso", priceValue = 200.0, sku = "QUE-1", soldByWeight = true, unit = "KILOGRAM")

    private fun ComposeUiTest.cobrar(encima: @Composable () -> Unit = {}) {
        banco.preparar()
        Escritorio.inyector.getInstance(SecureStorage::class.java)
            .saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "OWNER", "a", "r")
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio, LocalLifecycleOwner provides RaizDeEscritorio, LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) {
                    AvoqadoTheme(darkTheme = false) {
                        val vm: CartViewModel = hiltViewModel()
                        SideEffect { carrito = vm }
                        CheckoutScreen(isTablet = true, cartViewModel = vm)
                        encima()
                    }
                }
            }
        }
        runOnIdle {
            @Suppress("UNCHECKED_CAST")
            (ProductsRepository::class.java.getDeclaredField("_products").apply { isAccessible = true }
                .get(carrito.productsRepository) as MutableStateFlow<List<Product>>).value = listOf(agua, queso)
        }
        waitForIdle()
    }

    private fun ComposeUiTest.pistola(codigo: String) {
        runOnIdle { emisorDelBus(Escritorio.inyector.getInstance(LectorHidBus::class.java))(codigo) }
        waitForIdle()
    }
    private fun aguas() = carrito.cartState.value.items.filter { it.name == "Agua fresca" }.sumOf { it.quantity }
    private fun ComposeUiTest.hay(texto: String) = onAllNodes(hasText(texto, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun ComposeUiTest.tocar(texto: String) {
        onAllNodes(hasClickAction() and (hasText(texto) or hasContentDescription(texto))).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
    }

    /** Lee con [ventana] abierta y luego cerrada: dice si entró con ella encima, y exige que al cerrarla vuelva a servir. */
    private fun entraCon(ventana: @Composable () -> Unit): Boolean {
        var entro = false
        runDesktopComposeUiTest(1280, 800) {
            val abierta = mutableStateOf(false)
            cobrar { if (abierta.value) ventana() }
            mainClock.autoAdvance = false   // los avisos que se quitan solos se quedan puestos mientras se lee
            abierta.value = true
            repeat(5) { mainClock.advanceTimeByFrame() }
            val alAbrir = aguas()
            runOnIdle { emisorDelBus(Escritorio.inyector.getInstance(LectorHidBus::class.java))("AGU-1") }
            repeat(5) { mainClock.advanceTimeByFrame() }
            entro = aguas() > alAbrir
            abierta.value = false
            mainClock.autoAdvance = true
            waitForIdle()
            val antes = aguas()
            pistola("AGU-1")
            assertEquals(antes + 1, aguas(), "al cerrarla, la pistola vuelve a servir")
        }
        return entro
    }

    @Test fun `con Producto no encontrado encima no entra nada a la venta`() = runDesktopComposeUiTest(1280, 800) {
        cobrar()
        pistola("NO-EXISTE")
        assertEquals(true, hay("Producto no encontrado"))
        pistola("AGU-1")
        assertEquals(0, aguas(), "entró detrás de la ventana")
        tocar("Cerrar")
        pistola("AGU-1")
        assertEquals(1, aguas(), "al cerrarla, la pistola vuelve a servir")
    }

    /** founder, 18-nov (A′, precedentes.md): la ventana de pesar es un panel de la caja y sí deja entrar lo que se lee. */
    @Test fun `con la ventana de pesar si entra`() = runDesktopComposeUiTest(1280, 800) {
        cobrar()
        pistola("QUE-1")
        pistola("AGU-1")
        assertEquals(1, aguas())
    }

    @Test fun `un dialogo con botones la frena`() = assertEquals(false, entraCon { AvoqadoDialog(title = "¿Quitar?", onDismiss = {}) {} })

    @Test fun `un aviso con botones la frena`() =
        assertEquals(false, entraCon { AvoqadoWarningToast(message = "Cobro con saldo recuperado", onDismiss = {}, primaryLabel = "Continuar", onPrimary = {}) })

    /** Sin `ImmersiveWindow()` propia, como «Tarjeta de regalo» y «¿Qué hará este aparato?»: la marca la pone la hoja (auditoría r1 #1). */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun `una hoja la frena`() = assertEquals(false, entraCon { AvoqadoModalBottomSheet(onDismissRequest = {}) { Text("Vender") } })

    /** hz:bddf63f4:D1 (17-dic): un aviso rojo se lee antes de seguir, también el que se quita solo (auditoría r1 #2). */
    @Test fun `el aviso rojo la frena`() = assertEquals(false, entraCon { AvoqadoErrorToast(message = "No salió la comanda", onDismiss = {}) })

    /** Como se cobran los vales: uno tras otro, sin esperar a que se quite «¡Vale agregado!». */
    @Test fun `un aviso que se quita solo no la frena`() {
        assertEquals(true, entraCon { AvoqadoSuccessToast(message = "¡Vale agregado!", onDismiss = {}) }, "el verde")
        assertEquals(true, entraCon { AvoqadoWarningToast(message = "Descuento", onDismiss = {}) }, "el ámbar")
        assertEquals(true, entraCon { AvoqadoWarningToast(message = "Producto sin existencias", onDismiss = {}, pasajero = true) }, "el de la pistola")
    }

    @Composable private fun VentanaQueLee(adentro: @Composable () -> Unit = {}) = Dialog(onDismissRequest = {}) {
        ImmersiveWindow()
        LectorHidDeLaVentana { false }
        Text("Elige la talla")
        adentro()
    }

    @Test fun `la ventana que lee la pistola no la frena y un dialogo encima de ella si`() {
        assertEquals(true, entraCon { VentanaQueLee() }, "sola")
        assertEquals(false, entraCon { VentanaQueLee { AvoqadoDialog(title = "¿Salir?", onDismiss = {}) {} } }, "con un diálogo encima")
    }
}
