package com.avoqado.pos.reservations.presentation.waitlist

import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentDialog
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
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.presentation.CustomersViewModel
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
    /** Las bajas que salieron, por id; igual, la prueba las contesta cuando quiere. */
    private val bajas = mutableListOf<Pair<String, CompletableDeferred<Result<Unit>>>>()
    private val vm by lazy {
        WaitlistViewModel(
            repository = mockk(relaxed = true) {
                every { changes } returns MutableSharedFlow()
                coEvery { fetchEntries(any()) } coAnswers { lista }
                coEvery { addEntry(any()) } coAnswers { CompletableDeferred<Result<WaitlistEntry>>().also { altas += it }.await() }
                coEvery { removeEntry(any()) } coAnswers {
                    CompletableDeferred<Result<Unit>>().also { bajas += firstArg<String>() to it }.await()
                }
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

    private val buscador = CustomersViewModel(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

    private fun abrirLaPantalla() = rule.setContent {
        key(vuelta) { WaitlistScreen(onClose = {}, onPromote = {}, viewModel = vm, buscador = buscador) }
    }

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
        rule.mainClock.advanceTimeBy(600) // el primer medio segundo no elige a nadie (hz:99e19f75:D12)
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

    // hz:446f6f48:D9 · «Quitar» pregunta antes: un toque sin querer sacaba a la persona y perdía su lugar.

    private val beto = ana.copy(id = "w10", guestName = "Beto", position = 2)

    private fun abrirConAnaYBeto() {
        lista = Result.success(listOf(ana, beto))
        abrirLaPantalla()
    }

    private fun preguntaPor(nombre: String) = rule.onNodeWithText("¿Quitar a $nombre de la lista de espera?")
    private fun confirmar() = rule.onNode(hasTextExactly("Quitar") and hasClickAction() and hasAnyAncestor(isDialog()))
    private fun quienesSalieron() = bajas.map { it.first }

    /** Una persona tarda más que el segundo toque de un doble toque en leer la pregunta. */
    private fun leerla() {
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(600)
    }

    /** Los renglones con botones, de arriba abajo. */
    private fun quitarDelRenglon(cual: Int) = rule.onAllNodesWithText("Quitar")[cual].performClick()

    private fun contestarLaBaja(cual: Int, respuesta: Result<Unit>) {
        bajas[cual].second.complete(respuesta)
        rule.waitForIdle()
    }

    @Test
    fun `D9 (hz446f6f48) - Quitar pregunta por la persona que se toco, y confirmar manda una sola baja, la suya`() {
        abrirConAnaYBeto()

        quitarDelRenglon(1)
        rule.waitForIdle()
        assertEquals(emptyList<String>(), quienesSalieron())
        preguntaPor("Beto").assertExists()
        rule.onNodeWithText("Perderá su lugar en la lista.").assertExists()

        leerla()
        confirmar().performClick()
        rule.waitForIdle()
        assertEquals(listOf("w10"), quienesSalieron())
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun `D9 (hz446f6f48) - cerrar la pregunta con la X o con Atras no quita a nadie`() {
        abrirConAnaYBeto()
        val salidas = listOf<() -> Unit>(
            { cerrarLaHoja() },
            { rule.runOnIdle { (ShadowDialog.getShownDialogs().last { it.isShowing } as ComponentDialog).onBackPressedDispatcher.onBackPressed() } },
        )
        for (salir in salidas) {
            quitarDelRenglon(0)
            preguntaPor("Ana").assertExists()
            leerla()
            salir()
            rule.onNode(isDialog()).assertDoesNotExist()
        }
        assertEquals(emptyList<String>(), quienesSalieron())
        rule.onAllNodesWithText("Quitar").assertCountEquals(2)
    }

    @Test
    fun `D9 (hz446f6f48) - mientras contesta su renglon dice Quitando, los demas siguen vivos, y al quedar sale sin esperar la lista`() {
        abrirConAnaYBeto()
        quitarDelRenglon(0); leerla(); confirmar().performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Ana").assertExists()
        rule.onAllNodesWithText("Quitando…").assertCountEquals(1)
        rule.onAllNodesWithText("Promover").assertCountEquals(1)
        rule.onAllNodesWithText("Quitar").assertCountEquals(1)

        // El botón que queda es el de Beto, y sirve.
        quitarDelRenglon(0)
        preguntaPor("Beto").assertExists()
        leerla(); confirmar().performClick()
        rule.waitForIdle()
        assertEquals(listOf("w9", "w10"), quienesSalieron())
        rule.onAllNodesWithText("Quitando…").assertCountEquals(2)

        // `changes` aquí nunca avisa: el renglón no sale por una recarga.
        contestarLaBaja(0, Result.success(Unit))
        rule.onNodeWithText("Ana").assertDoesNotExist()
        rule.onNodeWithText("Beto").assertExists()
        rule.onAllNodesWithText("Quitando…").assertCountEquals(1)
    }

    @Test
    fun `D9 (hz446f6f48) - si falla lo dice, el renglon recupera sus botones y se puede volver a intentar`() {
        abrirConAnaYBeto()
        quitarDelRenglon(0); leerla(); confirmar().performClick()
        rule.waitForIdle()

        contestarLaBaja(0, Result.failure(IllegalStateException("No tienes permiso para cancelar reservaciones")))
        rule.onNodeWithText("No se pudo quitar").assertExists()
        rule.onNodeWithText("No tienes permiso para cancelar reservaciones").assertExists()
        leerla()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("Quitando…").assertDoesNotExist()
        rule.onAllNodesWithText("Promover").assertCountEquals(2)
        rule.onAllNodesWithText("Quitar").assertCountEquals(2)

        quitarDelRenglon(0); leerla(); confirmar().performClick()
        rule.waitForIdle()
        assertEquals(listOf("w9", "w9"), quienesSalieron())
    }

    /** En un teléfono, un renglón queda debajo de ese botón y otro debajo de la X: el segundo toque de un doble toque la contestaba sin leer. */
    @Test
    fun `D9 (hz446f6f48) - el segundo toque de un doble toque ni confirma ni la cierra, y pasado el medio segundo confirma`() {
        abrirConAnaYBeto()
        rule.mainClock.autoAdvance = false
        quitarDelRenglon(0)
        rule.mainClock.advanceTimeBy(440)
        preguntaPor("Ana").assertExists()
        confirmar().performClick()
        cerrarLaHoja()
        assertEquals(emptyList<String>(), quienesSalieron())

        rule.mainClock.autoAdvance = true
        leerla()
        preguntaPor("Ana").assertExists()
        confirmar().performClick()
        rule.waitForIdle()
        assertEquals(listOf("w9"), quienesSalieron())
    }

    /** Sin internet falla al instante y «Entendido» sale donde estaba «Quitar»: tocar de prisa se llevaba el aviso (visto en una tableta). */
    @Test
    fun `D9 (hz446f6f48) - el segundo toque de un doble toque no se lleva el aviso de que fallo`() {
        abrirConAnaYBeto()
        quitarDelRenglon(0); leerla()
        rule.mainClock.autoAdvance = false
        confirmar().performClick()
        rule.waitForIdle()
        bajas[0].second.complete(Result.failure(UnknownHostException()))
        rule.mainClock.advanceTimeBy(440)
        rule.onNodeWithText("Entendido").performClick()
        cerrarLaHoja()

        rule.mainClock.autoAdvance = true
        leerla()
        rule.onNodeWithText("No se pudo quitar").assertExists()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun `D9 (hz446f6f48) - un toque fuera no cierra ni la pregunta ni el aviso de que fallo`() {
        abrirConAnaYBeto()
        quitarDelRenglon(0); leerla()
        tocarFuera()
        preguntaPor("Ana").assertExists()

        confirmar().performClick()
        rule.waitForIdle()
        contestarLaBaja(0, Result.failure(UnknownHostException()))
        leerla()
        tocarFuera()
        rule.onNodeWithText("No se pudo quitar").assertExists()
        rule.onNodeWithText("Entendido").performClick()

        // El mismo toque sí cierra la hoja de «Agregar»: cae fuera de verdad.
        rule.onNode(hasContentDescription("Acción")).performClick()
        rule.onNode(isDialog()).assertExists()
        tocarFuera()
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    /** La baja de Ana falla con la pregunta de Beto ya abierta: su aviso sale encima y, al cerrarlo, el segundo toque caía en el «Quitar» de Beto. */
    @Test
    fun `D9 (hz446f6f48) - el segundo toque en Entendido no contesta la pregunta de otra persona`() {
        abrirConAnaYBeto()
        quitarDelRenglon(0); leerla(); confirmar().performClick()
        rule.waitForIdle()
        quitarDelRenglon(0) // el de Beto: el de Ana dice «Quitando…»
        preguntaPor("Beto").assertExists()
        leerla()
        contestarLaBaja(0, Result.failure(UnknownHostException()))
        leerla()

        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Entendido").performClick()
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithText("No se pudo quitar").assertDoesNotExist()
        confirmar().performClick()
        assertEquals(listOf("w9"), quienesSalieron())

        rule.mainClock.autoAdvance = true
        leerla()
        confirmar().performClick()
        rule.waitForIdle()
        assertEquals(listOf("w9", "w10"), quienesSalieron())
    }
}
