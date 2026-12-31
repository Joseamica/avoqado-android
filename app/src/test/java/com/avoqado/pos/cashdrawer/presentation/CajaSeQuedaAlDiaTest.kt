package com.avoqado.pos.cashdrawer.presentation

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.eventoLocal
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:fb02e3e1:D1: la CAJERA deja abierta Más › Caja y otro aparato cobra en efectivo: la cifra no se movía hasta salir y entrar.
 * Y al girar la tableta se perdía lo tecleado.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h900dp")
class CajaSeQuedaAlDiaTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val preguntas = AtomicInteger()
    private val hayRed = MutableStateFlow(true)
    private val contestaElServidor = MutableStateFlow(true)

    /** hz:054be7fb:D1: con esto prendido el SERVIDOR contesta (sin cajas) y aquí queda de a cuántas se pidió el historial. */
    @Volatile private var contestaBien = false
    private val historiales = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** Cuenta los `/current`; todo contesta «sin red» (aquí sólo importa si se vuelve a preguntar). */
    private fun cliente(): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val peticion = firstArg<okhttp3.Request>()
            val ruta = peticion.url.encodedPath
            llamadaFalsa().also { call ->
                every { call.execute() } answers {
                    if (ruta.endsWith("/cash-drawer/current")) preguntas.incrementAndGet()
                    if (!contestaBien) throw IOException("sin red")
                    if (ruta.endsWith("/history")) historiales += peticion.url.queryParameter("pageSize") ?: "20"
                    val cuerpo = if (ruta.endsWith("/history")) """{"success":true,"sessions":[],"pagination":{"total":0}}""" else """{"success":true,"data":null}"""
                    okhttp3.Response.Builder().request(peticion).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                        .body(cuerpo.toResponseBody("application/json".toMediaType())).build()
                }
            }
        }
    }

    private fun pantalla(dao: FakeCashDrawerDao = FakeCashDrawerDao()): CashDrawerViewModel {
        val almacen = cashDrawerSecureStorageConCola()
        return CashDrawerViewModel(
            repository = cashDrawerRepo(dao = dao, client = cliente(), secureStorage = almacen),
            printerService = mockk(relaxed = true),
            roleManager = mockk(relaxed = true) { every { puedeOperarCajon } returns true },
            tpvSettingsRepository = mockk(relaxed = true),
            conectividad = mockk<ConnectivityMonitor>(relaxed = true).also {
                every { it.isConnected } returns hayRed
                every { it.isServerReachable } returns contestaElServidor
            },
            permissionOverrideRepository = mockk(relaxed = true),
            comprobantes = mockk(relaxed = true),
            secureStorage = almacen,
        )
    }

    private fun entrar(): CashDrawerViewModel {
        val vm = pantalla()
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        rule.waitUntil(5_000) { preguntas.get() >= 1 }
        rule.waitForIdle()
        return vm
    }

    private fun hasta(listo: () -> Boolean) = try {
        rule.waitUntil(10_000, listo)
    } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
        throw AssertionError("se pidió $historiales con ${preguntas.get()} preguntas por la caja abierta", e)
    }

    private fun pasan(ms: Long) {
        rule.mainClock.advanceTimeBy(ms)
        rule.waitForIdle()
    }

    @Test
    fun `con la pantalla a la vista vuelve a preguntar cada 30 segundos`() {
        entrar()
        val alEntrar = preguntas.get()
        pasan(31_000)
        rule.waitUntil(5_000) { preguntas.get() == alEntrar + 1 }
        // La siguiente espera empieza cuando termina la lectura anterior (otro hilo): el reloj avanza hasta que vuelva a preguntar.
        rule.waitUntil(5_000) {
            pasan(31_000)
            preguntas.get() >= alEntrar + 2
        }
    }

    @Test
    fun `cada 30 segundos pide una caja cerrada, y las 20 al entrar y al volver la red`() {
        contestaBien = true
        entrar()
        hasta { historiales.isNotEmpty() }
        assertEquals("al entrar", "20", historiales.first())
        hasta { pasan(31_000); "1" in historiales }
        val desdeLaCorta = historiales.indexOf("1")
        pasan(31_000)
        assertEquals("de ahí en adelante, sólo la última", setOf("1"), historiales.drop(desdeLaCorta).toSet())
        hayRed.value = false
        rule.waitForIdle()
        val antes = historiales.size
        hayRed.value = true
        // Una vuelta corta que ya iba en camino puede terminar antes; las 20 llegan de todas formas.
        hasta { pasan(31_000); "20" in historiales.drop(antes) }
    }

    /** hz:054be7fb:D1 (auditoría r1 #2): mientras no se veía, la red pudo irse y volver sin que nadie lo notara. */
    @Test
    fun `al volver a la pantalla la primera vuelta pide las 20 y luego sólo la última`() {
        contestaBien = true
        entrar()
        hasta { pasan(31_000); "1" in historiales }
        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        rule.waitForIdle()
        val antes = historiales.size
        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        rule.waitForIdle()
        hasta { pasan(31_000); historiales.size >= antes + 2 }
        assertEquals(listOf("20", "1"), historiales.drop(antes).take(2))
    }

    @Test
    fun `sin red no pregunta y al volver pregunta sin esperar los 30 segundos`() {
        entrar()
        hayRed.value = false
        rule.waitForIdle()
        val alEntrar = preguntas.get()
        pasan(90_000)
        assertEquals(alEntrar, preguntas.get())
        hayRed.value = true
        rule.waitForIdle()
        rule.waitUntil(5_000) { preguntas.get() == alEntrar + 1 }
    }

    @Test
    fun `con una hoja abierta no pregunta y al cerrarla sigue`() {
        val vm = entrar()
        vm.pausarAlDia()
        val alEntrar = preguntas.get()
        pasan(90_000)
        assertEquals(alEntrar, preguntas.get())
        vm.seguirDespuesDeLaPausa()
        pasan(31_000)
        rule.waitUntil(5_000) { preguntas.get() == alEntrar + 1 }
    }

    /** El WiFi vuelve antes de que se confirme el servidor: se pregunta cuando contesta, sin esperar otra vuelta. */
    @Test
    fun `pregunta en cuanto el servidor vuelve a contestar`() {
        entrar()
        contestaElServidor.value = false
        rule.waitForIdle()
        val antes = preguntas.get()
        pasan(90_000)
        assertEquals(antes, preguntas.get())
        contestaElServidor.value = true
        rule.waitForIdle()
        rule.waitUntil(5_000) { preguntas.get() == antes + 1 }
    }

    /** La hoja de cierre abierta sobrevive al giro y la caja no cambia debajo. */
    @Test
    fun `girar con la hoja de cierre abierta no la borra ni vuelve a preguntar`() {
        val dao = FakeCashDrawerDao()
        kotlinx.coroutines.runBlocking { dao.insertSession(sesionLocal("srv-1", System.currentTimeMillis())) }
        val vm = pantalla(dao)
        rule.caja(vm)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Cerrar caja") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        rule.waitUntil(5_000) { preguntas.get() >= 1 }
        rule.onAllNodes(hasText("Cerrar caja") and hasClickAction()).onLast().performClick()
        rule.onNodeWithText("Nota (opcional)").performTextInput("faltan monedas")
        rule.waitForIdle()
        Thread.sleep(1_000) // las lecturas corren en otro hilo: se dejan terminar antes de contar
        val antes = preguntas.get()
        rule.girar(vm)
        rule.onNodeWithText("faltan monedas").assertExists()
        Thread.sleep(1_000)
        // Una sola: la hoja de cierre vuelve a leer la actividad de las otras cajas (sólo lectura). La sincronización, no.
        assertEquals(antes + 1, preguntas.get())
    }

    /** Tras morir el proceso hay otro ViewModel: la «Entrada» restaurada no sabe de qué caja era y no vuelve. */
    @Test
    fun `una entrada capturada no revive con otro ViewModel`() {
        var vm = pantalla()
        val tablet = StateRestorationTester(rule)
        tablet.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        val dao = FakeCashDrawerDao()
        kotlinx.coroutines.runBlocking { dao.insertSession(sesionLocal("srv-1", System.currentTimeMillis())) }
        vm = pantalla(dao)
        tablet.emulateSavedInstanceStateRestore()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Entrada") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodes(hasText("Entrada") and hasClickAction()).onLast().performClick()
        rule.onNodeWithText("Nota (opcional)").performTextInput("cambio")
        vm = pantalla(dao)
        tablet.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("cambio").assertDoesNotExist()
        // Y al abrirla otra vez sale en blanco.
        rule.onAllNodes(hasText("Entrada") and hasClickAction()).onLast().performClick()
        rule.onNodeWithText("cambio").assertDoesNotExist()
    }

    @Test
    fun `girar con el servidor callado no pregunta`() {
        val vm = pantalla()
        val tablet = StateRestorationTester(rule)
        tablet.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        rule.waitUntil(5_000) { preguntas.get() >= 1 }
        contestaElServidor.value = false
        Thread.sleep(1_000)
        rule.waitForIdle()
        val antes = preguntas.get()
        tablet.emulateSavedInstanceStateRestore()
        Thread.sleep(1_000)
        assertEquals(antes, preguntas.get())
    }

    @Test
    fun `al volver sin red se ve lo que este aparato ya cobro`() {
        val dao = FakeCashDrawerDao()
        kotlinx.coroutines.runBlocking { dao.insertSession(sesionLocal("srv-1", System.currentTimeMillis())) }
        val vm = pantalla(dao)
        val tablet = StateRestorationTester(rule)
        tablet.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        rule.waitUntil(5_000) { preguntas.get() >= 1 }
        hayRed.value = false
        rule.waitForIdle()
        kotlinx.coroutines.runBlocking { dao.insertEvent(eventoLocal("e1", "srv-1", "CASH_SALE", 20_000)) }
        tablet.emulateSavedInstanceStateRestore()
        rule.waitUntil(5_000) { vm.events.value.isNotEmpty() }
    }

    /** Girar la tableta recrea la pantalla: es lo que hace [StateRestorationTester]. */
    private fun sobreviveAlGiro(campo: String, tecleado: String, contenido: @androidx.compose.runtime.Composable () -> Unit) {
        val tablet = StateRestorationTester(rule)
        tablet.setContent { AvoqadoTheme { contenido() } }
        rule.onNodeWithText(campo).performTextInput(tecleado)
        tablet.emulateSavedInstanceStateRestore()
        rule.onNodeWithText(tecleado).assertExists()
    }

    @Test
    fun `girar no borra lo tecleado en Entrada`() = sobreviveAlGiro("Monto ($)", "375") {
        PayInOutSheet(isPayIn = true, onConfirm = { _, _ -> }, onDismiss = {})
    }

    @Test
    fun `girar no borra lo tecleado al cerrar caja`() = sobreviveAlGiro("Nota (opcional)", "faltan monedas") {
        CloseDrawerSheet(expectedAmountCents = 100_000, onConfirm = { _, _, _ -> }, onDismiss = {})
    }

    @Test
    fun `girar deja abierta la hoja de Abrir caja con su importe`() {
        val vm = pantalla()
        val tablet = StateRestorationTester(rule)
        tablet.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = vm) } }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Abrir caja") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodes(hasText("Abrir caja") and hasClickAction()).onLast().performClick()
        rule.onNodeWithText("Monto inicial ($)").performTextInput("1461")
        tablet.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("1461").assertExists()
    }
}
