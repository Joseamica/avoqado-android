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
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.estimates.data.EstimatesRepository
import com.avoqado.pos.estimates.data.PresupuestoSinConfirmar
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** hz:00e03653:D16: sin internet, Presupuestos invitaba a «Crea tu primer presupuesto» y al crear sólo decía «Intenta de nuevo». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w1280dp-h800dp-land")
class PresupuestosSinRedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val unPresupuesto = """{"success":true,"data":[{"id":"e1","number":"EST-1","customerName":"Lupita","status":"DRAFT"}]}"""

    private val creado = """{"success":true,"data":{"id":"e1"}}"""

    @Volatile private var alLeer: () -> Pair<Int, String> = { throw UnknownHostException("api.avoqado.io") }
    @Volatile private var alCrear: () -> Pair<Int, String> = { throw UnknownHostException("api.avoqado.io") }

    /** La llave de cada envío de «Crear», en orden. */
    private val llaves = CopyOnWriteArrayList<String?>()
    private val sesion = MutableStateFlow(0L)

    private val cliente = OkHttpClient.Builder().addInterceptor { chain ->
        val (code, body) = if (chain.request().method == "POST") {
            llaves += chain.request().header("Idempotency-Key")
            alCrear()
        } else alLeer()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("-")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "venue-1"
        every { generacion } answers { sesion.value }
        every { generacionDeSesion } returns sesion
    }
    private val repo = EstimatesRepository(storage, cliente)

    private fun hay(texto: String) = rule.onAllNodesWithText(texto, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun espera(texto: String) = hasta { hay(texto) }

    /** Adelanta el reloj de Android en cada vuelta: la repetición sola espera un segundo, y Robolectric no lo mueve. */
    private fun hasta(condicion: () -> Boolean) = rule.waitUntil(5_000) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        condicion()
    }

    private var abierta by mutableStateOf(true)

    private fun abrir(tableta: Boolean) {
        val vm = EstimatesViewModel(repo, storage)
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
        alCrear = { contesta.await(10, TimeUnit.SECONDS); 201 to creado }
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

    // hz:40b5938b:D2: el repositorio vive lo que vive la app; la lista de quien salió seguía ahí para quien entraba.

    @Test fun `quien entra sin red no ve los presupuestos de quien salio`() {
        alLeer = { 200 to unPresupuesto }
        runBlocking { repo.fetchEstimates() }
        alLeer = { throw UnknownHostException("api.avoqado.io") }
        sesion.value++
        abrir(tableta = true)
        espera("Sin conexión")
        assertFalse(hay("Lupita"))
    }

    @Test fun `al abrir no se alcanza a ver la lista de quien salio mientras carga la suya`() {
        alLeer = { 200 to unPresupuesto }
        runBlocking { repo.fetchEstimates() }
        sesion.value++
        EstimatesViewModel(repo, storage)
        assertTrue(repo.lista.value.estimates.isEmpty() && repo.isLoading.value)
    }

    @Test fun `una respuesta de la sesion anterior que llega tarde no se publica`() {
        alLeer = { sesion.value++; 200 to unPresupuesto }
        runBlocking { repo.fetchEstimates() }
        assertTrue(repo.lista.value.estimates.isEmpty())
        alLeer = { sesion.value++; throw SocketTimeoutException("timeout") }
        runBlocking { repo.fetchEstimates() }
        assertEquals(null, repo.falloDeCarga.value)
    }

    @Test fun `con la pantalla abierta un cambio de sesion la vuelve a pedir`() {
        alLeer = { 200 to unPresupuesto }
        abrir(tableta = true)
        espera("Lupita")
        alLeer = { 200 to unPresupuesto.replace("Lupita", "Chema") }
        sesion.value++
        espera("Chema")
        assertFalse(hay("Lupita"))
    }

    // hz:40b5938b:D4: con un solo toque quedaban dos iguales.

    @Test fun `si se pierde la respuesta se repite sola con la misma llave`() {
        vacio()
        alCrear = { if (llaves.size == 1) throw SocketException("Connection reset") else 201 to creado }
        crear(titulo = null)
        hasta { !hay("Creando...") && llaves.size == 2 } // `hay` primero: es lo que deja correr la pantalla
        assertNotNull(llaves[0])
        assertEquals("el SERVIDOR reconoce el mismo envío", llaves[0], llaves[1])
        assertFalse(hay("No se pudo confirmar"))
    }

    @Test fun `tocar Crear otra vez tras la duda manda la misma llave`() {
        vacio()
        alCrear = { throw SocketTimeoutException("timeout") }
        crear(titulo = "No se pudo confirmar")
        alCrear = { 201 to creado }
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("Crear").performClick()
        hasta { hay("CLIENTE"); llaves.size == 2 }
        assertNotNull(llaves[0])
        assertEquals(llaves[0], llaves[1])
    }

    @Test fun `si el servidor tropieza al renovar la sesion no culpa a la conexion`() {
        alCrear = { throw SesionSinRenovar("servidor:503") }
        val motivo = runBlocking { repo.createEstimate("{}") }.exceptionOrNull()?.message
        assertEquals("No se pudo crear el presupuesto. Inténtalo de nuevo.", motivo)
        alCrear = { throw SesionSinRenovar("red:UnknownHost") }
        assertTrue(runBlocking { repo.createEstimate("{}") }.exceptionOrNull()?.message.orEmpty().startsWith("Sin conexión"))
    }

    @Test fun `si cambio la sesion a medio envio no afirma que no se creo`() {
        alCrear = { throw SesionCambiada() }
        assertEquals(PresupuestoSinConfirmar, runBlocking { repo.createEstimate("{}") }.exceptionOrNull())
    }
}
