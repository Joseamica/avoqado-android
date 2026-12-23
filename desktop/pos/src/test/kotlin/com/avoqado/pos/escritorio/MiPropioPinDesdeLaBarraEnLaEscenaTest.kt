package com.avoqado.pos.escritorio

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.checkout.CheckoutScreen
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Desde Más, «Cambiar usuario» con tu PROPIO PIN te sacaba de «Cobrar» y al volver «Vendiendo» eras tú (hz:83064746:D6). Desde las iniciales
 * de la barra no se sale de «Cobrar» ni la pantalla se rehace: seguía «Vendiendo: María» y la siguiente venta salía a nombre de ella.
 */
@OptIn(ExperimentalTestApi::class)
class MiPropioPinDesdeLaBarraEnLaEscenaTest {
    private val banco = BancoDeEscritorio("Avoqado POS mi propio pin")
    private lateinit var carrito: CartViewModel
    @AfterTest fun soltar() = banco.soltar()

    private val almacen: SecureStorage get() = Escritorio.inyector.getInstance(SecureStorage::class.java)

    /** Lo que deja `AuthRepository.switchUser` al entrar: suelta al vendedor elegido e instala la sesión. */
    private fun entraAna() {
        almacen.clearSelectedStaffForCurrentVenue()
        assertTrue(almacen.saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "CASHIER", "a", "r"))
    }

    private fun ComposeUiTest.cobrar() {
        banco.preparar()
        entraAna()
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio,
                LocalLifecycleOwner provides RaizDeEscritorio,
                LocalEsEscritorio provides true,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) {
                    AvoqadoTheme(darkTheme = false) {
                        val vm: CartViewModel = hiltViewModel()
                        SideEffect { carrito = vm }
                        CheckoutScreen(isTablet = true, cartViewModel = vm)
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Vendiendo: Ana", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `sin venta vuelves a vender tu, sin salir de Cobrar`() = runDesktopComposeUiTest(width = 1280, height = 800) {
        cobrar()
        runOnIdle { carrito.selectStaff("maria", "María") }
        onNodeWithText("Vendiendo: María").assertExists()

        runOnIdle { entraAna() }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Vendiendo: Ana", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `con una venta a medias la venta conserva a su vendedor`() = runDesktopComposeUiTest(width = 1280, height = 800) {
        cobrar()
        runOnIdle {
            carrito.selectStaff("maria", "María")
            carrito.addCustomAmount(name = "Agua", amountCents = 2500)
        }
        runOnIdle { entraAna() }
        waitForIdle()
        onNodeWithText("Vendiendo: María").assertExists()
    }
}
