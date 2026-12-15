package com.avoqado.pos.transactions.presentation.exchange

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Product
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:f28a005c:D8 (Sunmi D3, 15-dic): en «Cobrar» la pistola agrega sin abrir nada; en «Cambio» el disparo se perdía sin aviso si el
 * recuadro del escáner estaba cerrado, y el recuadro se cierra tras cada lectura.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class PistolaEnCambioTest {
    @get:Rule val rule = createComposeRule()

    private val catalogo = MutableStateFlow(listOf(
        Product("agua", "Agua Mineral 1L", priceValue = 20.0, sku = "BEBIDAS-002"),
        Product("coca", "Coca-Cola 600ml", priceValue = 25.0, sku = "BEBIDAS-001"),
    ))
    private val productos = mockk<ProductsRepository> {
        every { products } returns catalogo
        every { isLoading } returns MutableStateFlow(false)
        every { error } returns MutableStateFlow(null)
        coEvery { fetchProducts(any(), any()) } returns Unit
        every { searchProducts(any()) } answers {
            val q = firstArg<String>()
            catalogo.value.filter { q.isBlank() || it.name.contains(q, true) || it.sku.orEmpty().contains(q, true) }
        }
    }
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
        every { isOnline() } returns true
    }
    private val bus = LectorHidBus()
    private val vm = ExchangeViewModel(productos, red, bus)

    private fun abrir() {
        rule.setContent { AvoqadoTheme { val s by vm.state.collectAsState(); ExchangeTakenPicker(s, vm) } }
        rule.waitForIdle()
    }

    private fun disparar(codigo: String) {
        rule.runOnIdle { bus.recibirDelLectorIntegrado(codigo) }
        rule.waitForIdle()
    }

    @Test fun `con el recuadro cerrado la pistola busca el producto, una y otra vez`() {
        abrir()
        disparar("BEBIDAS-002")
        rule.onNodeWithText("Agua Mineral 1L").assertIsDisplayed()
        rule.onNodeWithText("Coca-Cola 600ml").assertDoesNotExist()
        disparar("BEBIDAS-001")
        rule.onNodeWithText("Coca-Cola 600ml").assertIsDisplayed()
        rule.onNodeWithText("Agua Mineral 1L").assertDoesNotExist()
    }

    @Test fun `con el recuadro abierto sigue igual y lo cierra`() {
        abrir()
        rule.onNodeWithContentDescription(TextosCambio.ESCANEAR).performClick()
        rule.onNodeWithText("Escanea con pistola o escribe el código").assertIsDisplayed()
        disparar("BEBIDAS-002")
        rule.onNodeWithText("Escanea con pistola o escribe el código").assertDoesNotExist()
        rule.onNodeWithText("Agua Mineral 1L").assertIsDisplayed()
    }

    @Test fun `mientras se confirma el cambio la lectura no mueve la busqueda`() {
        abrir()
        disparar("BEBIDAS-002")
        vm.lockSubmission(true)
        disparar("BEBIDAS-001")
        rule.onNodeWithText("Agua Mineral 1L").assertIsDisplayed()
        rule.onNodeWithText("Coca-Cola 600ml").assertDoesNotExist()
    }
}
