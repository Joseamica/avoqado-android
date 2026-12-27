package com.avoqado.pos.cashdrawer.presentation

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.rules.ActivityScenarioRule
import com.avoqado.pos.cashdrawer.AlmacenDelCierre
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.PreferenciasDelCierre
import com.avoqado.pos.cashdrawer.haceMinutos
import com.avoqado.pos.cashdrawer.isoDe
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowSystemClock

internal typealias AparatoDeCaja = AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>

/** «Caja» en la Activity. La misma para antes y después de [girar]: con otro envoltorio, lo guardado no se reconoce. */
internal fun AparatoDeCaja.caja(vm: CashDrawerViewModel, isTablet: Boolean = true) {
    activityRule.scenario.onActivity { it.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = isTablet, onDismiss = {}, viewModel = vm) } } }
    waitForIdle()
}

/** Gira de verdad: la Activity se destruye y nace otra con lo guardado; el ViewModel es el mismo, como en la app. */
internal fun AparatoDeCaja.girar(vm: CashDrawerViewModel, isTablet: Boolean = true) {
    activityRule.scenario.recreate()
    caja(vm, isTablet)
}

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

    /** Lo que contesta `/close` al soltarlo; null = se corta la conexión. */
    private var respuestaDelCierre: Pair<Int, String>? = null
    private val llavesDeCierre = ConcurrentHashMap.newKeySet<String>()
    private val dao = FakeCashDrawerDao().also { runBlocking { it.insertSession(sesionLocal("srv-1", System.currentTimeMillis())) } }

    private lateinit var repo: com.avoqado.pos.cashdrawer.data.CashDrawerRepository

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
                        respuestaDelCierre?.let { (codigo, cuerpoDeLaRespuesta) ->
                            return@answers okhttp3.Response.Builder().request(peticion).protocol(okhttp3.Protocol.HTTP_1_1).code(codigo).message("x")
                                .body(cuerpoDeLaRespuesta.toResponseBody("application/json".toMediaType())).build()
                        }
                    }
                    throw IOException("sin red")
                }
                // Las ventas por categoría del corte se piden así (`respuestaCancelable`).
                every { call.enqueue(any()) } answers { firstArg<okhttp3.Callback>().onFailure(call, IOException("sin red")) }
                every { call.cancel() } returns Unit
            }
        }
    }

    /** [tope]: aquí el SERVIDOR colgado se suelta a mano; sólo las pruebas del tope lo acortan. */
    private fun pantalla(almacen: SecureStorage = cashDrawerSecureStorageConCola(), tope: Long = 60_000) = CashDrawerViewModel(
        repository = cashDrawerRepo(dao = dao, client = cliente(), secureStorage = almacen).apply { topeDelCierreMs = tope }.also { repo = it },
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
        rule.caja(vm, isTablet)
        if (!isTablet) {
            esperar(CashDrawerSection.CURRENT.label)
            rule.onNodeWithText(CashDrawerSection.CURRENT.label).performClick()
        }
        contarYCerrar()
        hasta("mande el cierre") { llavesDeCierre.isNotEmpty() }

        rule.girar(vm, isTablet)
        rule.onNodeWithText(GUARDANDO_EL_CIERRE).assertExists()
        rule.onNodeWithText("123").assertExists()

        contesta.countDown()
        esperar("Operador: ") // el corte
        assertNull("no dice que falló un cierre que quedó guardado", vm.errorMessage.value)
        assertEquals("un solo cierre", 1, llavesDeCierre.size)
        assertEquals("CLOSED" to 12_300, runBlocking { dao.getSession("srv-1")!!.let { it.status to it.actualAmountCents } })
        rule.onNodeWithText(GUARDANDO_EL_CIERRE).assertDoesNotExist()
    }

    @Test fun `girar la tableta mientras guarda no corta el cierre y al terminar sale el corte`() = giraMientrasGuarda(isTablet = true)
    @Test fun `girar el telefono mientras guarda no corta el cierre y al terminar sale el corte`() = giraMientrasGuarda(isTablet = false)

    /** hz:1d0a1223:D1, Codex r1 #3: tocar fuera de «Cerrar caja» después de contar obligaba a contar todo otra vez. */
    @Test fun `lo contado pieza por pieza sigue ahi si la hoja se cierra sin querer y se olvida al salir de Caja`() {
        fun tocar(texto: String) = rule.onNode(hasText(texto) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        fun abrirCierre() {
            hasta("salga el botón") { rule.onAllNodes(hasText("Cerrar caja") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            botonCerrar().performSemanticsAction(SemanticsActions.OnClick)
            esperar("Conteo real")
        }
        val vm = pantalla()
        rule.caja(vm)
        abrirCierre()
        tocar(CONTAR_BILLETES)
        rule.onNodeWithContentDescription("Agregar uno: Billetes de $500").performSemanticsAction(SemanticsActions.OnClick)
        tocar(USAR_ESTE_TOTAL)
        rule.runOnIdle { vm.quitarHojaDeCierre() } // lo que llama tocar fuera, arrastrar o «atrás»
        rule.waitForIdle()

        abrirCierre()
        rule.onNodeWithText("500.00").assertDoesNotExist() // el campo no se llena solo
        tocar("Seguir contando · $500.00")
        tocar(USAR_ESTE_TOTAL)
        rule.onNodeWithText("500.00").assertExists()

        rule.runOnIdle { vm.cajaSeVa(gira = true); assertEquals(50_000, vm.cuenta.value.totalCents) }
        rule.runOnIdle { vm.cajaSeVa(gira = false); assertEquals("otra persona no hereda la cuenta", 0, vm.cuenta.value.totalCents) }
    }

    @Test fun `al cerrar la caja lo contado se olvida`() {
        val vm = pantalla()
        rule.caja(vm)
        contar()
        rule.runOnIdle { vm.cuenta.value = com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo(otro = "123") }
        botonCerrar().performSemanticsAction(SemanticsActions.OnClick)
        contesta.countDown()
        hasta("se cierre la caja") { vm.currentSession.value == null }
        hasta("se olvide lo contado") { vm.cuenta.value.vacio }
    }

    /**
     * hz:ae1ef5f1:D3: CAJERA cuenta $123, deja $23 de fondo y confirma con el SERVIDOR mudo → la hoja se va en el tope con el corte de
     * siempre sin WiFi → lo que el SERVIDOR conteste después cambia ESE corte, sin tocar nada.
     */
    private fun laRespuestaTardia(respuesta: Pair<Int, String>): CashDrawerViewModel {
        respuestaDelCierre = respuesta
        val vm = pantalla(AlmacenDelCierre().st, tope = 300)
        rule.caja(vm)
        contar()
        rule.runOnIdle { vm.cerrarCaja(12_300, null, 2_300) }
        esperar("Entrega $100.00 al gerente")
        esperar("Diferencia por confirmar")
        rule.onNodeWithText(GUARDANDO_EL_CIERRE).assertDoesNotExist()
        assertEquals("el SERVIDOR sigue mudo", 1L, contesta.count)
        contesta.countDown()
        return vm
    }

    private fun yaNoDiceQueRetire() = rule.onNodeWithText("Entrega $100.00", substring = true).assertDoesNotExist()

    @Test
    fun `con el SERVIDOR colgado sale el corte en el tope y el 200 tardio lo confirma`() {
        val vm = laRespuestaTardia(
            200 to """{"success":true,"data":{"id":"srv-1","venueId":"venue-1","deviceName":"Caja","status":"CLOSED","openedByStaffId":"staff-1",
                "openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(60))}","startingAmount":5000.00,"closedByStaffId":"staff-1",
                "closedByName":"Ana Ruiz","closedAt":"${isoDe(haceMinutos(0))}","actualAmount":123.00,"overShort":-4877.00,"closingNote":null,"events":[]}}""",
        )
        hasta("se confirme la diferencia") { rule.onAllNodes(hasText("Diferencia por confirmar", substring = true)).fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithText("Entrega $100.00 al gerente", substring = true).assertExists()
        assertNull(vm.errorMessage.value)
        assertEquals("un solo cierre", 1, llavesDeCierre.size)
    }

    @Test
    fun `el 409 tardio quita la orden de retirar y avisa que su conteo no se guardo`() {
        val vm = laRespuestaTardia(
            409 to """{"success":false,"code":"CAJA_YA_CERRADA","message":"x","corte":{"sessionId":"srv-1","closedAt":"${isoDe(haceMinutos(3))}","cierreAutomatico":false}}""",
        )
        esperar(CierreConFondo.NO_RETIRES_LA_CERRO_OTRO)
        yaNoDiceQueRetire()
        hasta("salga el aviso") { vm.errorMessage.value == MENSAJE_CAJA_YA_CERRADA }
    }

    @Test
    fun `el rechazo tardio quita la orden de retirar`() {
        val vm = laRespuestaTardia(403 to """{"success":false,"message":"no"}""")
        esperar(CierreConFondo.NO_RETIRES_RECHAZADO)
        yaNoDiceQueRetire()
        // hz:ae1ef5f1:D6: con el corte ya en pantalla, el aviso de abajo deja de decir «Sin conexión».
        esperar("El servidor no aceptó este cierre: la caja sigue abierta.")
        rule.onNodeWithText("Sin conexión: este corte", substring = true).assertDoesNotExist()
        hasta("quede en los rechazados de Caja") { vm.rechazadas.value.map { it.kind } == listOf("CLOSE") }
        // Y si con el corte a la vista la cierra otro aparato, la fila ya es la del SERVIDOR: la orden de retirar no regresa.
        runBlocking {
            dao.updateSession(dao.getSession("srv-1")!!.let { it.copy(closedAt = it.closedAt!! + 60_000) })
            repo.guardarAliasDeCaja("otra", "srv-otra") // aquí no hay base que avise: cualquier cambio del cajón relee el corte
        }
        hasta("se vaya el aviso") { rule.onAllNodes(hasText("El servidor no aceptó este cierre: la caja", substring = true)).fetchSemanticsNodes().isEmpty() }
        yaNoDiceQueRetire()
        rule.onNodeWithText(CierreConFondo.NO_RETIRES_RECHAZADO, substring = true).assertExists()
    }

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
        while (vm.corteALaVista.value == null && System.currentTimeMillis() < limite) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals("srv-1", vm.corteALaVista.value?.sessionId)
        rule.runOnUiThread { hoja.onBackPressedDispatcher.onBackPressed() }
        rule.mainClock.autoAdvance = true
        esperar("Operador: ")
    }

    /** Girar justo al terminar (o con el corte ya a la vista) no lo quita: dice cuánto sacar del cajón (Codex r2 #4). */
    @Test
    fun `girar con el corte recien cerrado lo conserva con su orden de retiro`() {
        contesta.countDown()
        val vm = pantalla()
        rule.caja(vm)
        contar()
        rule.runOnIdle { vm.cerrarCaja(12_300, null, 2_300) }
        esperar("Entrega $100.00 al gerente")
        rule.girar(vm)
        esperar("Entrega $100.00 al gerente")
    }

    /** Irse a «Cobrar» y volver a «Más» no revive «Entrega $…»: haría sacar el dinero dos veces (Codex r3 #1). */
    @Test
    fun `cambiar de pestana olvida el corte y su orden de retiro`() {
        contesta.countDown()
        val vm = pantalla()
        var enMas by mutableStateOf(true)
        rule.setContent {
            val pestanas = rememberSaveableStateHolder() // como la barra de la app: la pestaña que se deja guarda lo suyo
            AvoqadoTheme { if (enMas) pestanas.SaveableStateProvider("mas") { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        }
        contar()
        rule.runOnIdle { vm.cerrarCaja(12_300, null, 2_300) }
        esperar("Entrega $100.00 al gerente")
        rule.runOnIdle { enMas = false }
        rule.runOnIdle { enMas = true }
        esperar("No hay caja abierta")
        rule.onNodeWithText("Entrega $100.00", substring = true).assertDoesNotExist()
    }

    /** Un teléfono acostado no enseña «Caja»; al enderezarlo más tarde vuelve sola, y sin «Entrega $…» (Opus r4 #1). */
    @Test
    fun `girar a una pantalla sin Caja y regresar despues no revive el corte`() {
        contesta.countDown()
        val vm = pantalla()
        rule.caja(vm)
        contar()
        rule.runOnIdle { vm.cerrarCaja(12_300, null, 2_300) }
        esperar("Entrega $100.00 al gerente")
        rule.activityRule.scenario.recreate()
        rule.activityRule.scenario.onActivity { it.setContent {} }
        rule.waitForIdle()
        // Lo justo para pasar de `LO_QUE_TARDA_UN_GIRO_MS` (10 s): lo adelantado se lo quedan las pantallas de las pruebas siguientes del mismo proceso.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
        rule.girar(vm)
        esperar("No hay caja abierta")
        rule.onNodeWithText("Entrega $100.00", substring = true).assertDoesNotExist()
    }

    /** La respuesta llega entre la pantalla que se va y la que nace: lo contado no se queda esperando a la caja siguiente (Opus r4 #2). */
    @Test
    fun `si el cierre termina a medio giro la siguiente cuenta sale en blanco`() {
        val vm = pantalla()
        rule.caja(vm)
        contarYCerrar()
        hasta("mande el cierre") { llavesDeCierre.isNotEmpty() }
        rule.activityRule.scenario.recreate()
        contesta.countDown()
        hasta("llegue el corte") { vm.corteALaVista.value != null }
        rule.caja(vm)
        esperar("Operador: ")
        rule.runOnIdle { vm.verCorte(null); vm.abrirHojaDeCierre() }
        rule.onNodeWithText("Conteo real ($)").assertExists()
        rule.onNodeWithText("123").assertDoesNotExist()
    }

    /** Un cierre que terminó sin nadie en «Caja» (girar un teléfono la quita) tampoco le sale a quien entra después. */
    @Test
    fun `entrar de nuevo a Caja no ensena el corte de antes`() {
        contesta.countDown()
        val vm = pantalla()
        hasta("cargue la caja") { vm.currentSession.value != null }
        rule.runOnIdle { vm.abrirHojaDeCierre(); vm.cerrarCaja(12_300, null, 2_300) }
        hasta("llegue el corte") { vm.corteALaVista.value != null }
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        esperar("No hay caja abierta")
        assertNull(vm.corteALaVista.value)
    }

    /** Atrás y, antes de que la ventana desaparezca, el toque a «Cerrar caja» que ya venía: quien la quitó no confirmó (Codex r3 #3). */
    @Test
    fun `atras justo antes de confirmar no cierra la caja`() {
        contesta.countDown()
        val vm = pantalla()
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        contar()
        rule.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
            vm.cerrarCaja(12_300, null, null)
        }
        rule.onNodeWithText("Conteo real ($)").assertDoesNotExist()
        assertTrue("no mandó el cierre", llavesDeCierre.isEmpty())
        assertEquals("OPEN", runBlocking { dao.getSession("srv-1")!!.status })
    }

    /** Girar con el aviso del fallo sin leer: el aviso queda encima de la hoja, no debajo (Codex r2 #5). */
    @Test
    fun `girar con el aviso de que no se guardo lo deja encima de la hoja`() {
        val almacen = cashDrawerSecureStorageConCola()
        every { almacen.setPendingDrawerOpsJson(any(), any()) } throws SecureStorage.NoSeGuardoEnDisco("la cola del cajón")
        val vm = pantalla(almacen)
        rule.caja(vm)
        contarYCerrar()
        esperar("No se pudo guardar el cierre")
        rule.girar(vm)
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
        hasta("llegue el corte") { vm.corteALaVista.value?.sessionId == "srv-1" }
        rule.runOnIdle { vm.abrirHojaDeCierre() }
        assertNull(vm.corteALaVista.value)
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
