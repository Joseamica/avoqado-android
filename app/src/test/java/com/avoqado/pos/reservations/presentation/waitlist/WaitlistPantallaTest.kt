package com.avoqado.pos.reservations.presentation.waitlist

import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.reservations.data.model.WaitlistEntry
import com.avoqado.pos.reservations.data.model.WaitlistStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.net.UnknownHostException

/** hz:446f6f48:D5 · RECEPCIÓN toca «Agregar» y el SERVIDOR tarda o dice que no: cuántas altas salen y qué queda en la hoja. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp-land-mdpi")
class WaitlistPantallaTest {

    @get:Rule val rule = createComposeRule()

    private val ana = WaitlistEntry(
        id = "w9", venueId = "v", guestName = "Ana", desiredStartAt = "2026-12-23T18:00:00Z",
        status = WaitlistStatus.WAITING, position = 1, createdAt = "...", updatedAt = "...",
    )

    /** Lo que contesta el SERVIDOR cada vez que se pide la lista. */
    private var lista: Result<List<WaitlistEntry>> = Result.success(emptyList())
    private var clientes = Result.success(listOf(Customer("c1", "Beto"), Customer("c2", "Caro")))
    /** Una por consulta de clientes: true si fue en segundo plano (un «no» del SERVIDOR no abre el PIN de gerente). */
    private val consultasDeClientes = mutableListOf<Boolean>()

    /** Una por cada alta que salió; la prueba la contesta cuando quiere. */
    private val altas = mutableListOf<CompletableDeferred<Result<WaitlistEntry>>>()
    private val vm by lazy {
        WaitlistViewModel(
            repository = mockk(relaxed = true) {
                every { changes } returns MutableSharedFlow()
                coEvery { fetchEntries(any()) } coAnswers { lista }
                coEvery { addEntry(any()) } coAnswers { CompletableDeferred<Result<WaitlistEntry>>().also { altas += it }.await() }
            },
            customersRepository = mockk(relaxed = true) {
                coEvery { fetchCustomers(any(), any()) } coAnswers { consultasDeClientes += secondArg<Boolean>(); clientes }
            },
            secureStorage = mockk(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" },
        )
    }

    /** El botón de la hoja: mientras manda, la ruedita ocupa el lugar de su texto. */
    private fun agregar() = rule.onNode(
        hasClickAction() and (hasTextExactly("Agregar") or hasAnyDescendant(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))),
    )

    /** La X de la hoja, no la de la pantalla. */
    private fun cerrarLaHoja() = rule.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).performClick()

    /** Fuera de la ventana de arriba. A menos de 16 dp, Android todavía lo cuenta como dentro. */
    private fun tocarFuera() = rule.runOnIdle {
        val t = SystemClock.uptimeMillis()
        val arriba = ShadowDialog.getShownDialogs().last { it.isShowing }
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEach { arriba.onTouchEvent(MotionEvent.obtain(t, t, it, -100f, -100f, 0)) }
    }

    /** Todo lo que la hoja deja tocar o escribir. */
    private fun vivos() = rule.onAllNodes(hasAnyAncestor(isDialog()) and isEnabled() and (hasClickAction() or hasSetTextAction()))

    /** Girar la tableta recrea la pantalla; el ViewModel sigue. */
    private var vuelta by mutableStateOf(0)

    private fun abrirLaPantalla() = rule.setContent { key(vuelta) { WaitlistScreen(onClose = {}, onPromote = {}, viewModel = vm) } }

    private fun abrirLaHojaYEscribir(nombre: String) {
        abrirLaPantalla()
        rule.onNode(hasText("Agregar a la lista de espera") and hasClickAction()).performClick()
        rule.onAllNodes(hasSetTextAction())[0].performTextInput(nombre)
    }

    private fun contestar(respuesta: Result<WaitlistEntry>) {
        altas.last().complete(respuesta)
        rule.waitForIdle()
    }

    @Test
    fun `D5 - mientras manda, tocar Agregar otra vez no manda otra alta, y al quedar la hoja se cierra`() {
        abrirLaHojaYEscribir("Ana")

        repeat(3) { agregar().performClick() }
        rule.waitForIdle()
        assertEquals(1, altas.size)
        agregar().assertIsNotEnabled()

        contestar(Result.success(ana))
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun `D5 - si falla lo dice, y la hoja sigue con el nombre escrito y el boton vivo`() {
        abrirLaHojaYEscribir("Ana")
        agregar().performClick()

        contestar(Result.failure(IllegalStateException("La lista de espera esta llena")))
        rule.onNodeWithText("No se pudo agregar").assertExists()
        rule.onNodeWithText("La lista de espera esta llena").assertExists()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("No se pudo agregar").assertDoesNotExist()

        rule.onNodeWithText("Ana").assertExists()
        agregar().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(2, altas.size)
    }

    /** Sin internet falla al instante, y el segundo toque de quien toca dos veces cae fuera del aviso. */
    @Test
    fun `D5 - un toque de mas fuera del aviso no lo cierra`() {
        abrirLaHojaYEscribir("Ana")
        agregar().performClick()
        contestar(Result.failure(UnknownHostException()))

        tocarFuera()
        rule.onNodeWithText("No se pudo agregar").assertExists()

        // El mismo toque sí cierra la hoja, que ya no manda nada: cae fuera de verdad.
        rule.onNodeWithText("Entendido").performClick()
        tocarFuera()
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun `D5 - mientras manda la hoja no se cierra, y si falla si se puede cerrar`() {
        abrirLaHojaYEscribir("Ana")
        agregar().performClick()

        // Cerrada a medio envío, la respuesta de Ana cerraba la hoja de la persona siguiente con lo escrito, y si fallaba no se sabía.
        cerrarLaHoja()
        rule.onNodeWithText("Ana").assertExists()

        contestar(Result.failure(IllegalStateException("La lista de espera esta llena")))
        rule.onNodeWithText("Entendido").performClick()
        cerrarLaHoja()
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun `D5 - si gira la tableta a medio envio, no deja salir hasta la respuesta, y si falla lo dice`() {
        abrirLaHojaYEscribir("Ana")
        agregar().performClick()

        vuelta++
        rule.waitForIdle()
        cerrarLaHoja()
        vivos().assertCountEquals(1) // la X

        contestar(Result.failure(IllegalStateException("La lista de espera esta llena")))
        rule.onNodeWithText("No se pudo agregar").assertExists()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    /** Escribir a la persona siguiente encima de la que va en camino la perdía sin aviso: el éxito de la primera cierra la hoja. */
    private fun mandarYVerElFormularioApagado() {
        val antes = vivos().fetchSemanticsNodes().size
        agregar().performClick()
        vivos().assertCountEquals(1) // la X

        contestar(Result.failure(IllegalStateException("La lista de espera esta llena")))
        rule.onNodeWithText("Entendido").performClick()
        vivos().assertCountEquals(antes)
    }

    @Test
    fun `D5 - mientras manda a un invitado, nada de lo escrito se puede cambiar`() {
        abrirLaHojaYEscribir("Ana")
        mandarYVerElFormularioApagado()
    }

    private fun buscarClienteGuardado() {
        rule.onNode(hasText("Agregar a la lista de espera") and hasClickAction()).performClick()
        rule.onNode(isToggleable()).performClick()
    }

    @Test
    fun `D5 - mientras manda a un cliente guardado, no se puede elegir a otro`() {
        abrirLaPantalla()
        buscarClienteGuardado()
        rule.onNodeWithText("Beto").performClick()
        mandarYVerElFormularioApagado()
    }

    @Test
    fun `D5 - abierta sin internet, al volver la red la hoja trae a los clientes guardados`() {
        lista = Result.failure(UnknownHostException()); clientes = Result.failure(UnknownHostException())
        abrirLaPantalla()
        lista = Result.success(emptyList()); clientes = Result.success(listOf(Customer("c1", "Beto")))
        rule.onNodeWithText("Reintentar").performClick()

        buscarClienteGuardado()
        rule.onNodeWithText("Beto").assertExists()
        assertEquals(listOf(false, true), consultasDeClientes)
    }

    @Test
    fun `D5 - si el SERVIDOR no deja ver clientes, abrir la hoja no los vuelve a pedir`() {
        clientes = Result.failure(IllegalStateException("No tienes permiso para ver los clientes"))
        abrirLaPantalla()
        buscarClienteGuardado()
        rule.waitForIdle()
        assertEquals(listOf(false), consultasDeClientes)
    }

    @Test
    fun `D5 - si la lista no se pudo cargar lo dice en vez de No hay solicitudes, y Reintentar la trae`() {
        lista = Result.failure(IllegalStateException("HTTP 502: <html>"))
        vm.load()
        abrirLaPantalla()
        rule.onNodeWithText("No se pudo cargar la lista de espera").assertExists()
        rule.onNodeWithText("No hay solicitudes de lista de espera").assertDoesNotExist()

        lista = Result.failure(UnknownHostException("Unable to resolve host"))
        rule.onNodeWithText("Reintentar").performClick()
        rule.onNodeWithText("Sin conexión").assertExists()

        lista = Result.success(listOf(ana))
        rule.onNodeWithText("Reintentar").performClick()
        rule.onNodeWithText("Ana").assertExists()

        // Con una lista ya en pantalla, una recarga que falla no la quita.
        lista = Result.failure(UnknownHostException("Unable to resolve host"))
        vm.load(); rule.waitForIdle()
        rule.onNodeWithText("Ana").assertExists()
    }
}
