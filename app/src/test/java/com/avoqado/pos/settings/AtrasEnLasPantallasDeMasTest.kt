package com.avoqado.pos.settings

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.navigation.AtrasCierraLoDeEncima
import com.avoqado.pos.payment.domain.PaymentOverlayState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:94a235df:D12: en las pantallas de «Más», «Atrás» brincaba a la pestaña de inicio en vez de hacer lo de la flecha. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class AtrasEnLasPantallasDeMasTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var cerradas = 0
    private var deAdentro = 0

    @After fun soltar() {
        PantallaDelPos.guardandoAlta.value = false
        PaymentOverlayState.setPaying(false)
    }

    private fun atras() {
        rule.activity.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    @Test fun `atras cierra lo que hay encima, salvo a media cobranza o a medio guardar`() {
        rule.setContent { AtrasCierraLoDeEncima(hayAlgo = true) { cerradas++ } }
        atras()
        assertEquals(1, cerradas)
        PaymentOverlayState.setPaying(true)
        atras()
        PaymentOverlayState.setPaying(false)
        PantallaDelPos.guardandoAlta.value = true
        atras()
        assertEquals(1, cerradas)
    }

    @Test fun `lo de adentro se atiende antes que cerrar la pantalla`() {
        rule.setContent {
            AtrasCierraLoDeEncima(hayAlgo = true) { cerradas++ }
            BackHandler { deAdentro++ }
        }
        atras()
        assertEquals(1, deAdentro)
        assertEquals(0, cerradas)
    }

    private fun fuente(ruta: String) = File("src/main/java/com/avoqado/pos/$ruta").readText()

    @Test fun `Mas cubre cada pantalla que pone encima`() {
        val s = fuente("settings/MoreMenuScreen.kt")
        val bloque = s.substringAfter("    AtrasCierraLoDeEncima(").substringBefore("    Box(modifier = Modifier.fillMaxSize()) {")
        val encima = listOf(
            "showArticles", "showCustomers", "showReports", "showOrders", "showOnlineOrders", "showCashDrawer", "showEndOfDay",
            "showEstimates", "showSupport", "showPreparationService", "showKDS", "showAreaTicketDelivery",
        )
        for (bandera in encima) {
            assertTrue("$bandera no está en hayAlgo", Regex("$bandera(?! = false)\\b").containsMatchIn(bloque.substringBefore(") {")))
            assertTrue("$bandera no se cierra", bloque.contains("$bandera = false"))
        }
    }

    @Test fun `los niveles de adentro regresan como su flecha`() {
        assertTrue(fuente("articles/presentation/ArticlesScreen.kt").contains("BackHandler(enabled = showingSection != null) { showingSection = null }"))
        val caja = fuente("cashdrawer/presentation/CashDrawerScreen.kt")
        assertTrue(caja.contains("BackHandler(enabled = showingSection != null) { showingSection = null }"))
        assertTrue(caja.substringAfter("private fun CorteDeCajaEnPantalla(").substringBefore("    DailyReportView(").contains("BackHandler(onBack = onDismiss)"))
        // A media cobranza no: desmontaría el cobro.
        assertTrue(fuente("orders/presentation/OrdersScreen.kt").contains("BackHandler(enabled = selectedOrderId != null && !cobrando)"))
    }
}
