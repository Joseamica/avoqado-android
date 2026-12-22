package com.avoqado.pos.cashdrawer.presentation

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.PreferenciasDelCierre
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * hz:d07a9dd4:D2: con «Guardando el cierre…» en pantalla, la CAJERA escondía la hoja o giraba la tableta. Girar cortaba la espera y
 * decía «No se pudo cerrar la caja» de un cierre que sí iba en camino; esconderla perdía lo contado si fallaba.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h900dp")
class CerrarCajaSinInterrupcionTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** El SERVIDOR colgado: `/close` no contesta hasta soltarlo, y entonces la conexión se corta (el cierre queda en la cola). */
    private val contesta = CountDownLatch(1)
    private val llavesDeCierre = ConcurrentHashMap.newKeySet<String>()
    private val dao = FakeCashDrawerDao().also { runBlocking { it.insertSession(sesionLocal("srv-1", System.currentTimeMillis())) } }

    @After fun soltar() = contesta.countDown()

    private fun cliente(): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val peticion = firstArg<okhttp3.Request>()
            llamadaFalsa().also { call ->
                every { call.execute() } answers {
                    if (peticion.url.encodedPath.endsWith("/close")) {
                        val cuerpo = okio.Buffer().also { peticion.body!!.writeTo(it) }.readUtf8()
                        llavesDeCierre += Regex("\"localId\":\"([^\"]+)\"").find(cuerpo)!!.groupValues[1]
                        contesta.await(20, TimeUnit.SECONDS)
                    }
                    throw IOException("sin red")
                }
            }
        }
    }

    private fun pantalla(almacen: SecureStorage = cashDrawerSecureStorageConCola()) = CashDrawerViewModel(
        repository = cashDrawerRepo(dao = dao, client = cliente(), secureStorage = almacen),
        printerService = mockk(relaxed = true),
        roleManager = mockk(relaxed = true) { every { puedeOperarCajon } returns true },
        tpvSettingsRepository = mockk(relaxed = true),
        conectividad = mockk<ConnectivityMonitor>(relaxed = true).also {
            every { it.isConnected } returns MutableStateFlow(true)
            every { it.isServerReachable } returns MutableStateFlow(true)
        },
        permissionOverrideRepository = mockk(relaxed = true),
        comprobantes = mockk(relaxed = true),
        secureStorage = almacen,
    )

    /** Cada vuelta deja correr lo pendiente de la pantalla y del ViewModel: la caja se lee y se cierra desde otro hilo. */
    private fun hasta(que: String, listo: () -> Boolean) = rule.waitUntil(que, 10_000) { rule.waitForIdle(); listo() }

    private fun esperar(texto: String) = hasta("salga «$texto»") { rule.onAllNodes(hasText(texto, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    private fun botonCerrar() = rule.onAllNodes(hasText("Cerrar caja") and hasClickAction()).onLast()

    /** CAJERA: «Cerrar caja» y cuenta $123. */
    private fun contar() {
        hasta("salga el botón") { rule.onAllNodes(hasText("Cerrar caja") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        botonCerrar().performClick()
        rule.onNodeWithText("Conteo real ($)").performScrollTo().performTextInput("123")
    }

    private fun contarYCerrar() {
        contar()
        // Por su acción y no con un toque: en estas pruebas el toque no siempre cae dentro de la ventana de la hoja.
        botonCerrar().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun giraMientrasGuarda(isTablet: Boolean) {
        val vm = pantalla()
        val aparato = StateRestorationTester(rule)
        aparato.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = isTablet, onDismiss = {}, viewModel = vm) } }
        if (!isTablet) {
            esperar(CashDrawerSection.CURRENT.label)
            rule.onNodeWithText(CashDrawerSection.CURRENT.label).performClick()
        }
        contarYCerrar()
        hasta("mande el cierre") { llavesDeCierre.isNotEmpty() }

        aparato.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(GUARDANDO_EL_CIERRE).assertExists()

        contesta.countDown()
        esperar("Operador: ") // el corte
        assertNull("no dice que falló un cierre que quedó guardado", vm.errorMessage.value)
        assertEquals("un solo cierre", 1, llavesDeCierre.size)
        assertEquals("CLOSED" to 12_300, runBlocking { dao.getSession("srv-1")!!.let { it.status to it.actualAmountCents } })
        rule.onNodeWithText(GUARDANDO_EL_CIERRE).assertDoesNotExist()
    }

    @Test fun `girar la tableta mientras guarda no corta el cierre y al terminar sale el corte`() = giraMientrasGuarda(isTablet = true)
    @Test fun `girar el telefono mientras guarda no corta el cierre y al terminar sale el corte`() = giraMientrasGuarda(isTablet = false)

    /** Atrás en el instante de confirmar, antes de que la pantalla se entere de que ya guarda (Codex r1 #2). */
    @Test
    fun `atras justo al confirmar no esconde la hoja ni pierde el corte`() {
        val vm = pantalla()
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        contar()
        rule.runOnIdle {
            vm.cerrarCaja(12_300, null, null)
            (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        rule.onNodeWithText(GUARDANDO_EL_CIERRE).assertExists()
        contesta.countDown()
        esperar("Operador: ")
    }

    /** Atrás cuando el cierre ya terminó y la pantalla todavía no lo pinta: el corte sale igual (Codex r2 #3). */
    @Test
    fun `atras justo al terminar no pierde el corte`() {
        contesta.countDown()
        val vm = pantalla()
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        contar()
        val hoja = ShadowDialog.getLatestDialog() as ComponentDialog
        rule.mainClock.autoAdvance = false // la pantalla no se vuelve a pintar hasta soltarla
        rule.runOnUiThread { vm.cerrarCaja(12_300, null, null) }
        val limite = System.currentTimeMillis() + 10_000
        while (vm.corteCerrado.value == null && System.currentTimeMillis() < limite) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals("srv-1", vm.corteCerrado.value?.sessionId)
        rule.runOnUiThread { hoja.onBackPressedDispatcher.onBackPressed() }
        rule.mainClock.autoAdvance = true
        esperar("Operador: ")
    }

    /** Girar justo al terminar (o con el corte ya a la vista) no lo quita: dice cuánto sacar del cajón (Codex r2 #4). */
    @Test
    fun `girar con el corte recien cerrado lo conserva con su orden de retiro`() {
        contesta.countDown()
        val vm = pantalla()
        val aparato = StateRestorationTester(rule)
        aparato.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        contar()
        rule.runOnIdle { vm.cerrarCaja(12_300, null, 2_300) }
        esperar("Entrega $100.00 al gerente")
        aparato.emulateSavedInstanceStateRestore()
        esperar("Entrega $100.00 al gerente")
    }

    /** Girar con el aviso del fallo sin leer: el aviso queda encima de la hoja, no debajo (Codex r2 #5). */
    @Test
    fun `girar con el aviso de que no se guardo lo deja encima de la hoja`() {
        val almacen = cashDrawerSecureStorageConCola()
        every { almacen.setPendingDrawerOpsJson(any(), any()) } throws SecureStorage.NoSeGuardoEnDisco("la cola del cajón")
        val vm = pantalla(almacen)
        val aparato = StateRestorationTester(rule)
        aparato.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        contarYCerrar()
        esperar("No se pudo guardar el cierre")
        aparato.emulateSavedInstanceStateRestore()
        atras() // le llega a la ventana de hasta arriba
        assertNull("era el aviso", vm.errorMessage.value)
        rule.onNodeWithText("123").assertExists()
    }

    /** Se manda lo que contó al confirmar: cambiarlo después enseñaba otro retiro que el del cierre (Codex r1 #6). */
    @Test
    fun `mientras guarda no se cambia lo contado`() {
        var cerrando by mutableStateOf(true)
        rule.setContent {
            AvoqadoTheme {
                CloseDrawerSheet(
                    expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = {}, cerrando = cerrando,
                    preferencias = PreferenciasDelCierre(prendido = true, fondoCents = 10_000),
                )
            }
        }
        val campos = listOf("Conteo real ($)", "Nota (opcional)", CierreConFondo.ETIQUETA_FONDO)
        campos.forEach { rule.onNodeWithText(it).assertIsNotEnabled() }
        rule.runOnIdle { cerrando = false }
        campos.forEach { rule.onNodeWithText(it).assertIsEnabled() }
    }

    @Test
    fun `si el cierre no se guarda la hoja sigue abierta con lo contado`() {
        val almacen = cashDrawerSecureStorageConCola()
        every { almacen.setPendingDrawerOpsJson(any(), any()) } throws SecureStorage.NoSeGuardoEnDisco("la cola del cajón")
        val vm = pantalla(almacen)
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        contarYCerrar()
        esperar("No se pudo guardar el cierre")
        rule.runOnIdle { vm.cerrarAviso() }
        rule.onNodeWithText("123").assertExists()
        assertEquals("OPEN", runBlocking { dao.getSession("srv-1")!!.status })
    }

    /** El corte de un cierre anterior no reaparece al abrir otra vez la hoja. */
    @Test
    fun `abrir la hoja otra vez olvida el corte anterior`() {
        contesta.countDown()
        val vm = pantalla()
        hasta("cargue la caja") { vm.currentSession.value != null }
        rule.runOnIdle { vm.abrirHojaDeCierre(); vm.cerrarCaja(12_300, null, null) }
        hasta("llegue el corte") { vm.corteCerrado.value?.sessionId == "srv-1" }
        rule.runOnIdle { vm.abrirHojaDeCierre() }
        assertNull(vm.corteCerrado.value)
    }

    @Test
    fun `atras no esconde la hoja mientras guarda y si fallo si la cierra`() {
        var cerrando by mutableStateOf(true)
        var salidas = 0
        rule.setContent {
            AvoqadoTheme { CloseDrawerSheet(expectedAmountCents = 0, onConfirm = { _, _, _ -> }, onDismiss = { salidas++ }, cerrando = cerrando) }
        }
        atras()
        rule.onNodeWithText("Conteo real ($)").assertIsDisplayed()
        assertEquals(0, salidas)

        rule.runOnIdle { cerrando = false }
        atras()
        assertEquals(1, salidas)
    }

    private fun atras() {
        rule.runOnIdle { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }
}
