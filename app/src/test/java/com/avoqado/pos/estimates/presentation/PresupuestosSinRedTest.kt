package com.avoqado.pos.estimates.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.estimates.data.EstimatesRepository
import io.mockk.every
import io.mockk.mockk
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** hz:00e03653:D16: sin internet, Presupuestos invitaba a «Crea tu primer presupuesto» y al crear sólo decía «Intenta de nuevo». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w1280dp-h800dp-land")
class PresupuestosSinRedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val unPresupuesto = """{"success":true,"data":[{"id":"e1","number":"EST-1","customerName":"Lupita","status":"DRAFT"}]}"""

    @Volatile private var alLeer: () -> Pair<Int, String> = { throw UnknownHostException("api.avoqado.io") }
    @Volatile private var alCrear: () -> Pair<Int, String> = { throw UnknownHostException("api.avoqado.io") }

    private val cliente = OkHttpClient.Builder().addInterceptor { chain ->
        val (code, body) = if (chain.request().method == "POST") alCrear() else alLeer()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("-")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private val storage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }

    private fun hay(texto: String) = rule.onAllNodesWithText(texto, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun espera(texto: String) = rule.waitUntil(5_000) { hay(texto) }

    private fun abrir(tableta: Boolean) {
        val vm = EstimatesViewModel(EstimatesRepository(storage, cliente), storage)
        rule.setContent { AvoqadoTheme { EstimatesScreen(isTablet = tableta, onDismiss = {}, viewModel = vm) } }
    }

    private fun sinRedNoDiceQueNoHay(tableta: Boolean) {
        abrir(tableta)
        espera("Sin conexión")
        assertFalse(hay("No hay presupuestos") || hay("Sin presupuestos") || hay("Crea tu primer presupuesto"))
        alLeer = { 200 to unPresupuesto }
        rule.onNodeWithText("Reintentar").performClick()
        espera("Lupita")
        assertFalse(hay("Sin conexión"))
    }

    @Test fun `tableta sin red`() = sinRedNoDiceQueNoHay(tableta = true)
    @Test fun `telefono sin red`() = sinRedNoDiceQueNoHay(tableta = false)

    @Test fun `sin ninguno de verdad sigue invitando a crear el primero`() {
        alLeer = { 200 to """{"success":true,"data":[]}""" }
        abrir(tableta = true)
        espera("Crea tu primer presupuesto")
        assertFalse(hay("Reintentar"))
    }

    private fun crear() {
        alLeer = { 200 to """{"success":true,"data":[]}""" }
        abrir(tableta = true)
        espera("Nuevo presupuesto")
        rule.onNodeWithText("Nuevo presupuesto").performClick()
        rule.onNode(hasSetTextAction() and hasText("Producto")).performTextInput("Silla")
        rule.onNode(hasSetTextAction() and hasText("Precio")).performTextInput("900")
        rule.onNodeWithText("Crear").performClick()
        espera("No se pudo crear")
    }

    @Test fun `crear sin red dice que es la conexion y conserva lo escrito`() {
        crear()
        rule.onNodeWithText("Sin conexión. Revisa la red e inténtalo de nuevo.").assertIsDisplayed()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNode(hasSetTextAction() and hasText("Silla")).assertIsDisplayed()
    }

    @Test fun `si se mando y no se supo no dice que lo repita a ciegas`() {
        alCrear = { throw SocketTimeoutException("timeout") }
        crear()
        assertTrue(hay("Búscalo en la lista antes de crearlo otra vez"))
        assertFalse(hay("inténtalo de nuevo"))
    }

    @Test fun `un 504 tampoco dice que lo repita a ciegas`() {
        alCrear = { 504 to "<html>Gateway Timeout</html>" }
        crear()
        assertTrue(hay("Búscalo en la lista antes de crearlo otra vez"))
    }

    @Test fun `el motivo del servidor se dice`() {
        alCrear = { 400 to """{"message":"Agrega al menos un producto."}""" }
        crear()
        assertTrue(hay("Agrega al menos un producto."))
    }
}
