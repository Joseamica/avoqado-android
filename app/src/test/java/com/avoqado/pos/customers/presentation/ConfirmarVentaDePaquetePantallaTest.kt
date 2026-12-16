package com.avoqado.pos.customers.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.avoqado.pos.articles.data.model.CreditPack
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:e681e423:D2, Codex r6: la CAJERA abrió la confirmación de un paquete mientras el saldo cargaba; luego llegó «Ya compró el máximo»
 * (o «No se pudo revisar»). La confirmación ya abierta apaga «Ya cobré» y dice por qué, antes de que cobre.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ConfirmarVentaDePaquetePantallaTest {

    @get:Rule val rule = createComposeRule()

    private val pack = CreditPack(id = "bienvenida", name = "Bienvenida", maxPerCustomer = null, active = true)

    @Test
    fun `el motivo que llega con la confirmacion abierta apaga Ya cobre`() {
        var motivo by mutableStateOf<String?>(null)
        rule.setContent {
            ConfirmarVentaDePaqueteDialog(pack = pack, customerName = "Ana Ruiz", motivo = motivo, onDismiss = {}, onConfirm = {})
        }
        val boton = "Ya cobré ${pack.displayPrice}: vender"
        rule.onNodeWithText(boton).assertIsEnabled()

        motivo = "Ya compró el máximo"
        rule.waitForIdle()

        rule.onNodeWithText(boton).assertIsNotEnabled()
        rule.onNodeWithText("Ya compró el máximo: no lo cobres.", substring = true).assertExists()
    }
}
