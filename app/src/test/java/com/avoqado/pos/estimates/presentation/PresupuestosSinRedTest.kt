package com.avoqado.pos.estimates.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    private var abierta by mutableStateOf(true)

    private fun abrir(tableta: Boolean) {
        val vm = EstimatesViewModel(EstimatesRepository(storage, cliente), storage)
        rule.setContent { AvoqadoTheme { if (abierta) EstimatesScreen(isTablet = tableta, onDismiss = {}, viewModel = vm) } }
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

    private fun vacio() { alLeer = { 200 to """{"success":true,"data":[]}""" } }

    private fun crear(titulo: String? = "No se pudo crear") {
        abrir(tableta = true)
        espera("Nuevo presupuesto")
        rule.onNodeWithText("Nuevo presupuesto").performClick()
        rule.onNode(hasSetTextAction() and hasText("Producto")).performTextInput("Silla")
        rule.onNode(hasSetTextAction() and hasText("Precio")).performTextInput("900")
        rule.onNodeWithText("Crear").performClick()
        titulo?.let(::espera)
    }

    @Test fun `crear sin red dice que es la conexion y conserva lo escrito`() {
        vacio()
        crear()
        rule.onNodeWithText("Sin conexión. Revisa la red e inténtalo de nuevo.").assertIsDisplayed()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNode(hasSetTextAction() and hasText("Silla")).assertIsDisplayed()
    }

    @Test fun `si se mando y no se supo no dice que lo repita a ciegas`() {
        alCrear = { throw SocketTimeoutException("timeout") }
        vacio()
        crear(titulo = "No se pudo confirmar")
        assertFalse("no afirma que no se creó", hay("No se pudo crear"))
        assertTrue(hay("Búscalo en la lista antes de crearlo otra vez"))
        assertFalse(hay("inténtalo de nuevo"))
    }

    @Test fun `un 504 tampoco dice que lo repita a ciegas`() {
        alCrear = { 504 to "<html>Gateway Timeout</html>" }
        vacio()
        crear(titulo = "No se pudo confirmar")
        assertFalse("no afirma que no se creó", hay("No se pudo crear"))
        assertTrue(hay("Búscalo en la lista antes de crearlo otra vez"))
    }

    @Test fun `el motivo del servidor se dice`() {
        alCrear = { 400 to """{"message":"Agrega al menos un producto."}""" }
        vacio()
        crear()
        assertTrue(hay("Agrega al menos un producto."))
    }

    // Codex r1

    @Test fun `si cierran la hoja mientras dice Creando el motivo igual sale`() {
        val contesta = CountDownLatch(1)
        alCrear = { contesta.await(10, TimeUnit.SECONDS); throw SocketTimeoutException("timeout") }
        vacio()
        crear(titulo = null)
        espera("Creando...")
        rule.onNodeWithContentDescription("Cerrar").performClick()
        rule.waitUntil(5_000) { !hay("Creando...") }
        contesta.countDown()
        espera("No se pudo confirmar")
    }

    // Codex r2
    @Test fun `buscarlo en la lista no borra lo escrito`() {
        alCrear = { throw SocketTimeoutException("timeout") }
        vacio()
        crear(titulo = "No se pudo confirmar")
        rule.onNodeWithText("Entendido").performClick()
        cierraYReabre()
        assertTrue("sigue lo que escribió", hay("Silla") && hay("900"))
        cierraYReabre() // la segunda vez la cerró sin mandar nada: ya no lo quiere
        assertFalse(hay("Silla"))
    }

    @Test fun `el que se crea tarde no se lleva otro presupuesto`() {
        val contesta = CountDownLatch(1)
        alCrear = { contesta.await(10, TimeUnit.SECONDS); 201 to """{"success":true}""" }
        vacio()
        crear(titulo = null)
        espera("Creando...")
        cierraYReabre()
        assertTrue("reabre el mismo, todavía creándose", hay("Silla") && hay("Creando..."))
        contesta.countDown()
        rule.waitUntil(5_000) { !hay("Creando...") && !hay("Silla") }
        rule.onNodeWithText("Nuevo presupuesto").performClick()
        assertFalse("el siguiente empieza limpio", hay("Silla"))
    }

    private fun cierraYReabre() {
        rule.onNodeWithContentDescription("Cerrar").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithContentDescription("Cerrar").fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithText("Nuevo presupuesto").performClick()
        espera("CLIENTE")
    }

    @Test fun `una lista vieja lo dice y se puede volver a pedir`() {
        alLeer = { 200 to unPresupuesto }
        abrir(tableta = true)
        espera("Lupita")
        alLeer = { throw SocketTimeoutException("timeout") }
        rule.runOnIdle { abierta = false }
        rule.waitForIdle()
        rule.runOnIdle { abierta = true } // al volver a abrir se pide otra vez
        espera("No se pudo actualizar: puede faltar algún presupuesto.")
        assertTrue("lo que ya se tenía sigue a la vista", hay("Lupita"))
        alLeer = { 200 to unPresupuesto.replace("Lupita", "Chema") }
        rule.onNodeWithText("Reintentar").performClick()
        espera("Chema")
        assertFalse(hay("No se pudo actualizar"))
    }
}
