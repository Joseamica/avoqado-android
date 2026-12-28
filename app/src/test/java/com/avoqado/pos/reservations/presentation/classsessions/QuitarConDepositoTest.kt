package com.avoqado.pos.reservations.presentation.classsessions

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClaseSinConfirmar
import com.avoqado.pos.reservations.data.ClassSessionApi
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionStatus
import com.avoqado.pos.reservations.data.model.DecisionDelDeposito
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.detail.seVeEntero
import com.avoqado.pos.reservations.presentation.detail.textoCompleto
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.SocketTimeoutException

/** hz:0e9fdf20:D4: quitar a alguien de su clase, o cancelarla entera, dice qué pasa con lo que ya pagaron en línea. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h1280dp")
class QuitarConDepositoTest {
    @get:Rule val rule = createComposeRule()

    private val LA_DE_HOY = "Se cancelará su reservación."
    private val CON_PREGUNTA = "Se cancela su reservación y no se puede deshacer."
    private val NO_PUDIMOS = "No pudimos revisar si pagó en línea."
    private val NO_SABEMOS = "Sin conexión: no sabemos si se guardó. Revisa la clase."
    private val INSCRITOS = "Se cancelarán las reservaciones de los asistentes inscritos."
    private val SIN_INTERNET = "Sin conexión: para quitar a alguien de la clase necesitas internet. Inténtalo cuando regrese."
    private val SIN_PRESENTARSE = "Incluye a quien no se presentó, si su pago sigue sin decidir."

    private val api = mockk<ClassSessionApi>()
    private val reservas = mockk<ReservationApi>()
    private val conectado = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns conectado
        every { isServerReachable } returns MutableStateFlow(true)
        every { isFullyConnected } returns true
        every { isOnline() } returns true
    }
    private lateinit var vm: ClassSessionDetailViewModel
    /** Lo que contesta el SERVIDOR al leer la clase, y cuántas veces se le pidió. */
    private lateinit var laClase: ClassSession
    private var lecturas = 0
    private var cerrada = false
    private val quitadas = mutableListOf<Pair<String, String?>>()

    private fun devoluciones(count: Int, total: String, noShowCount: Int = 0) =
        ""","cancelRefunds":{"count":$count,"total":"$total","noShowCount":$noShowCount}"""

    private fun clase(resto: String, vararg quienes: String = arrayOf("Ana López", "Eva Ruiz")) =
        Json { ignoreUnknownKeys = true; isLenient = true }.decodeFromString(
            ClassSession.serializer(),
            """{"id":"s1","venueId":"v1","productId":"p1","product":{"id":"p1","name":"Yoga"},"startsAt":"2026-10-28T14:51:00.000Z",
                "endsAt":"2026-10-28T15:51:00.000Z","duration":60,"capacity":40,"enrolled":${quienes.size},
                "reservations":[${quienes.joinToString { """{"id":"$it","guestName":"$it","guestPhone":"55","status":"CONFIRMED","partySize":1}""" }}]$resto}""",
        )

    private fun ficha(quien: String, decision: DecisionDelDeposito?) = Reservation(
        id = quien, venueId = "v1", confirmationCode = "RES-1", cancelSecret = "s",
        status = ReservationStatus.CONFIRMED, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-10-28T14:51:00.000Z", endsAt = "2026-10-28T15:51:00.000Z", duration = 60, guestName = quien,
        createdAt = "...", updatedAt = "2026-10-28T10:00:00.000Z",
        depositAmount = decision?.amount, depositStatus = decision?.let { DepositStatus.PAID }, depositDecision = decision,
    )
    private fun seDevuelve(cuanto: String = "300") = DecisionDelDeposito(cuanto, onCancel = "REFUND", cancelOptions = listOf("REFUND"))
    private fun pregunta(cuanto: String = "300") = DecisionDelDeposito(cuanto, onCancel = "ASK", cancelOptions = listOf("REFUND", "KEEP"))
    private fun lee(quien: String, decision: DecisionDelDeposito?) {
        coEvery { reservas.releer(quien) } returns Result.success(ficha(quien, decision))
    }

    private fun abrir(clase: ClassSession, alQuitar: suspend () -> Result<Unit> = { Result.success(Unit) }) {
        laClase = clase
        coEvery { api.get("s1", any()) } answers { lecturas++; Result.success(laClase) }
        coEvery { api.removeAttendee("s1", any(), any()) } coAnswers { quitadas += secondArg<String>() to thirdArg<String?>(); alQuitar() }
        vm = ClassSessionDetailViewModel(
            repository = ClassSessionRepository(api, red),
            customersRepository = mockk<CustomersRepository>().also { coEvery { it.fetchCustomers(any(), any()) } returns Result.success(emptyList()) },
            staffRepository = mockk<StaffRepository>().also { coEvery { it.getActiveStaff(any()) } returns Result.success(emptyList()) },
            secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueTimezone } returns "America/Mexico_City" },
            classCheckoutSeed = ClassCheckoutSeed(),
            savedStateHandle = SavedStateHandle(mapOf("sessionId" to "s1")),
            reservationRepository = ReservationRepository(reservas, mockk<PendingReservationActionDao> { every { pendingCount() } returns flowOf(0) }, red),
            capabilityProvider = { ReservationsCapability(true, true, true, true) },
            connectivity = red,
        )
        val buscador = CustomersViewModel(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        rule.setContent { AvoqadoTheme { ClassSessionDetailScreen({ cerrada = true }, {}, onChargeSeeded = null, viewModel = vm, buscador = buscador) } }
        rule.waitForIdle()
    }

    private fun sale(texto: String) = rule.onNodeWithText(texto).assertExists()
    private fun noSale(texto: String) = rule.onNodeWithText(texto).assertDoesNotExist()
    private fun enVentana(texto: String): SemanticsNodeInteraction =
        rule.onNode(hasText(texto) and hasClickAction() and hasAnyAncestor(isDialog()))
    private fun tocar(texto: String) {
        rule.waitForIdle() // adelantar el reloj no le avisa a la pantalla del último toque
        rule.mainClock.advanceTimeBy(1_100) // al salir, un segundo en gris
        rule.waitForIdle()
        enVentana(texto).performClick()
        rule.waitForIdle()
    }
    private fun sinVentana() = rule.onAllNodes(isDialog()).assertCountEquals(0)
    private fun nadaMarcado(cuantos: Int) {
        rule.onAllNodes(isSelectable() and hasAnyAncestor(isDialog())).assertCountEquals(cuantos)
        repeat(cuantos) { rule.onAllNodes(isSelectable() and hasAnyAncestor(isDialog()))[it].assertIsNotSelected() }
    }

    /** [cual]: su lugar en la lista. */
    private fun abrirQuitar(cual: Int = 0) {
        rule.onNodeWithText("Asistentes (", substring = true).performSemanticsAction(SemanticsActions.OnClick)
        rule.onAllNodesWithContentDescription("Eliminar")[cual].performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }

    private fun abrirCancelar() {
        rule.onNodeWithText("Cancelar sesión").performSemanticsAction(SemanticsActions.OnClick) // con la letra grande queda más abajo
        rule.waitForIdle()
    }

    // MARK: - Quitar a alguien

    @Test fun `P1 si se devuelve sin preguntar lo dice, y eso es lo que manda`() {
        lee("Ana López", seDevuelve())
        abrir(clase(devoluciones(1, "300")))
        abrirQuitar()
        sale(LA_DE_HOY)
        sale("Se le devuelven \$300.00 a su tarjeta.")
        nadaMarcado(0)
        tocar("Quitar")
        assertEquals(listOf("Ana López" to "REFUND"), quitadas)
        sale("¡Asistente eliminado!")
    }

    @Test fun `P1 si pregunta no deja quitar hasta elegir`() {
        lee("Ana López", pregunta())
        abrir(clase(devoluciones(1, "300")))
        abrirQuitar()
        sale(CON_PREGUNTA)
        noSale(LA_DE_HOY)
        sale("¿Qué hacemos con sus \$300.00?")
        nadaMarcado(2)
        enVentana("Quitar").assertIsNotEnabled().performClick()
        assertTrue(quitadas.isEmpty())
        tocar("El negocio se los queda")
        enVentana("Quitar").assertIsEnabled()
        tocar("Quitar")
        noSale("¿Quitar a Ana López de la clase?") // el aviso de que quedó también es una ventana
        assertEquals(listOf("Ana López" to "KEEP"), quitadas)
    }

    @Test fun `P1 mientras revisa no se puede quitar, y si no pudo lo dice y deja reintentar`() {
        val lectura = CompletableDeferred<Result<Reservation>>()
        coEvery { reservas.releer("Ana López") } coAnswers { lectura.await() }
        abrir(clase(devoluciones(1, "300")))
        abrirQuitar()
        sale("Cargando…")
        noSale(NO_PUDIMOS)
        enVentana("Quitar").assertIsNotEnabled()

        lectura.complete(Result.failure(SocketTimeoutException("timeout")))
        rule.waitForIdle()
        noSale("Cargando…")
        sale(NO_PUDIMOS)
        noSale(SIN_INTERNET)
        enVentana("Quitar").assertIsNotEnabled().performClick()
        assertTrue(quitadas.isEmpty())

        lee("Ana López", seDevuelve())
        tocar("Reintentar")
        noSale(NO_PUDIMOS)
        tocar("Quitar")
        assertEquals(listOf("Ana López" to "REFUND"), quitadas)
    }

    /** Al acabar de revisar, la ventana se encoge y «Quitar» sube a donde estaba «Reintentar»: el segundo toque era para repetir la consulta. */
    @Test fun `P1 dos toques en Reintentar no quitan a nadie`() {
        coEvery { reservas.releer("Ana López") } returns Result.failure(SocketTimeoutException("timeout"))
        abrir(clase(devoluciones(1, "300"))) // lo que se pagó es de otra
        abrirQuitar()
        lee("Ana López", null)
        tocar("Reintentar")
        sale(LA_DE_HOY)
        enVentana("Quitar").assertIsNotEnabled().performClick()
        assertTrue(quitadas.isEmpty())
        tocar("Quitar")
        assertEquals(listOf("Ana López" to null), quitadas)
    }

    @Test fun `sin internet la ventana dice por que no se puede revisar`() {
        coEvery { reservas.releer("Ana López") } returns Result.failure(SocketTimeoutException("timeout"))
        abrir(clase(devoluciones(1, "300")))
        conectado.value = false
        abrirQuitar()
        sale(NO_PUDIMOS)
        sale(SIN_INTERNET)
        enVentana("Reintentar").assertIsEnabled()
        conectado.value = true
        rule.waitForIdle()
        noSale(SIN_INTERNET)
    }

    /** hz:0e9fdf20:D22: en la tableta, picando junto al «+» se abrió esta ventana y el último toque quitó a otra clienta. */
    @Test fun `P1 una rafaga que cae en la ventana no quita a nadie`() {
        abrir(clase(""))
        abrirQuitar()
        rafagaQueAcabaEn("Quitar")
        assertTrue(quitadas.isEmpty())
        tocar("Quitar")
        assertEquals(listOf("Ana López" to null), quitadas)
    }

    @Test fun `P1 una rafaga que cae en la ventana no cancela la clase`() {
        abrir(clase(""))
        coEvery { api.cancel("s1") } returns Result.success(clase(""","status":"CANCELLED""""))
        abrirCancelar()
        rafagaQueAcabaEn("Cancelar sesión")
        coVerify(exactly = 0) { api.cancel("s1") }
        tocar("Cancelar sesión")
        coVerify(exactly = 1) { api.cancel("s1") }
    }

    /** Pica junto al botón y el último toque cae en él: antes sólo contaban los que caían en el botón. */
    private fun rafagaQueAcabaEn(texto: String) {
        val boton = enVentana(texto).fetchSemanticsNode().boundsInWindow
        repeat(8) {
            rule.onNode(isDialog()).performTouchInput { click(Offset(boton.left - 4f, boton.center.y)) }
            rule.mainClock.advanceTimeBy(300)
        }
        rule.onNode(isDialog()).performTouchInput { click(boton.center) }
        rule.waitForIdle()
    }

    @Test fun `quitar a dos seguidas - la segunda tambien dice que quedo`() {
        var respuesta = CompletableDeferred<Unit>()
        abrir(clase("")) { respuesta.await(); Result.success(Unit) }
        listOf("Ana López", "Eva Ruiz").forEachIndexed { cual, quien ->
            respuesta = CompletableDeferred()
            abrirQuitar(cual)
            tocar("Quitar")
            noSale("¡Asistente eliminado!")
            respuesta.complete(Unit)
            rule.waitForIdle()
            assertEquals(quien, quitadas.last().first)
            rule.onNodeWithText("¡Asistente eliminado!").assertExists("quitar a $quien")
            rule.mainClock.advanceTimeBy(3_000)
            noSale("¡Asistente eliminado!")
        }
    }

    @Test fun `en la clase hay dinero pero no es de esta persona - la ventana y el envio de siempre`() {
        lee("Ana López", null)
        abrir(clase(devoluciones(1, "300")))
        abrirQuitar()
        sale(LA_DE_HOY)
        noSale("Cargando…")
        nadaMarcado(0)
        tocar("Quitar")
        assertEquals(listOf("Ana López" to null), quitadas)
    }

    private fun laVentanaDeSiempre(clase: ClassSession) {
        abrir(clase)
        abrirQuitar()
        sale("¿Quitar a Ana López de la clase?")
        sale(LA_DE_HOY)
        noSale("Cargando…")
        tocar("Quitar")
        assertEquals(listOf("Ana López" to null), quitadas)
        coVerify(exactly = 0) { reservas.releer(any()) }
    }
    @Test fun `sin dinero en la clase no lee nada`() = laVentanaDeSiempre(clase(devoluciones(0, "0")))
    @Test fun `con un SERVIDOR anterior no lee nada`() {
        laVentanaDeSiempre(clase(""))
        assertEquals("la clase, al abrirla y después de quitar", 2, lecturas)
    }

    @Test fun `P1 a quien acaba de pagar con la clase abierta tambien se le pregunta`() {
        abrir(clase(devoluciones(0, "0")))
        laClase = clase(devoluciones(1, "300"))
        val laDeAna = CompletableDeferred<Result<Reservation>>()
        coEvery { reservas.releer("Ana López") } coAnswers { laDeAna.await() }
        val antes = lecturas
        abrirQuitar()
        assertEquals("se relee al tocar quitar", antes + 1, lecturas)
        sale("Cargando…")
        enVentana("Quitar").assertIsNotEnabled()

        laDeAna.complete(Result.success(ficha("Ana López", pregunta())))
        rule.waitForIdle()
        sale("¿Qué hacemos con sus \$300.00?")
        nadaMarcado(2)
        enVentana("Quitar").assertIsNotEnabled()
        tocar("El negocio se los queda")
        tocar("Quitar")
        assertEquals(listOf("Ana López" to "KEEP"), quitadas)
    }

    @Test fun `P1 lo que se marco para una persona no pasa a la otra`() {
        lee("Ana López", pregunta("300"))
        val laDeEva = CompletableDeferred<Result<Reservation>>()
        coEvery { reservas.releer("Eva Ruiz") } coAnswers { laDeEva.await() }
        abrir(clase(devoluciones(2, "550")))
        abrirQuitar(0)
        tocar("Se le devuelven")
        enVentana("Quitar").assertIsEnabled()
        rule.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()
        sinVentana()

        abrirQuitar(1)
        sale("¿Quitar a Eva Ruiz de la clase?")
        noSale("¿Qué hacemos con sus \$300.00?")
        enVentana("Quitar").assertIsNotEnabled()
        laDeEva.complete(Result.success(ficha("Eva Ruiz", pregunta("250"))))
        rule.waitForIdle()
        sale("¿Qué hacemos con sus \$250.00?")
        nadaMarcado(2)
        enVentana("Quitar").assertIsNotEnabled()
        assertTrue(quitadas.isEmpty())
    }

    @Test fun `otro aparato ya la quito - la ventana se cierra`() {
        lee("Ana López", pregunta())
        abrir(clase(devoluciones(1, "300")))
        abrirQuitar()
        laClase = laClase.copy(capacity = 39)
        vm.refresh(background = true)
        rule.waitForIdle()
        sale("¿Quitar a Ana López de la clase?") // sigue en la lista: la ventana también

        laClase = clase("", "Eva Ruiz")
        vm.refresh(background = true)
        rule.waitForIdle()
        sinVentana()
        assertTrue(quitadas.isEmpty())
    }

    @Test fun `P1 quitar sin respuesta - no afirma nada, dura y relee la clase`() {
        abrir(clase("")) { laClase = clase("", "Eva Ruiz"); Result.failure(ClaseSinConfirmar()) }
        abrirQuitar()
        val antes = lecturas
        tocar("Quitar")
        assertEquals("se relee una vez", antes + 1, lecturas)
        noSale("Ana López")
        rule.mainClock.advanceTimeBy(6_000)
        sale(NO_SABEMOS)
        noSale("¡Asistente eliminado!")
    }

    @Test fun `un no del SERVIDOR al quitar se dice, y la clase se relee`() {
        abrir(clase("")) { Result.failure(IllegalStateException("Ya llegó a la clase: no se puede quitar.")) }
        abrirQuitar()
        val antes = lecturas
        tocar("Quitar")
        sale("Ya llegó a la clase: no se puede quitar.")
        assertEquals(antes + 1, lecturas)
    }

    // MARK: - Cancelar la clase entera

    @Test fun `P1 cancelar la clase dice cuanto se devuelve, con lo que hay al abrir`() {
        abrir(clase(devoluciones(1, "300")))
        // Pagaron dos más con la pantalla abierta.
        laClase = clase(devoluciones(3, "900"))
        val antes = lecturas
        abrirCancelar()
        assertEquals("se relee al abrir", antes + 1, lecturas)
        sale(INSCRITOS)
        sale("Se devuelven \$900.00 en total de 3 reservas pagadas en línea.")
        noSale(SIN_PRESENTARSE)
        nadaMarcado(0)
        rule.mainClock.advanceTimeBy(1_100)
        enVentana("Cancelar sesión").assertIsEnabled()

        // Paga otro con la ventana ya quieta: hay que alcanzar a leer lo nuevo.
        laClase = clase(devoluciones(4, "1200"))
        vm.refresh(background = true)
        rule.waitForIdle()
        sale("Se devuelven \$1,200.00 en total de 4 reservas pagadas en línea.")
        enVentana("Cancelar sesión").assertIsNotEnabled()
        rule.mainClock.advanceTimeBy(1_100)
        enVentana("Cancelar sesión").assertIsEnabled()
    }

    /** Los dos se llaman igual que el que abrió su ventana, y según las notas o la lista pueden salir debajo del dedo. */
    @Test fun `P1 los toques que abren la ventana no cancelan la clase ni quitan a nadie`() {
        fun picar(texto: String) = repeat(6) {
            enVentana(texto).performClick()
            rule.mainClock.advanceTimeBy(350)
        }
        lee("Ana López", seDevuelve())
        abrir(clase(devoluciones(1, "300")))
        coEvery { api.cancel("s1") } returns Result.success(clase(""","status":"CANCELLED""""))
        abrirCancelar()
        picar("Cancelar sesión")
        coVerify(exactly = 0) { api.cancel("s1") }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_100) // la ✕ también espera
        rule.waitForIdle()
        rule.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()

        abrirQuitar()
        picar("Quitar")
        assertTrue(quitadas.isEmpty())
        tocar("Quitar")
        assertEquals(listOf("Ana López" to "REFUND"), quitadas)
    }

    @Test fun `cancelar la clase con una sola pagada, que ademas no se presento`() {
        abrir(clase(devoluciones(1, "300", noShowCount = 1)))
        abrirCancelar()
        sale("Se devuelven \$300.00 de una reserva pagada en línea.")
        sale(SIN_PRESENTARSE)
    }

    @Test fun `cancelar la clase con un monto ilegible no inventa cuanto`() {
        abrir(clase(devoluciones(2, "?")))
        abrirCancelar()
        sale("Se devuelve el dinero de 2 reservas pagadas en línea.")
    }

    @Test fun `cancelar la clase sin dinero dice lo de siempre`() {
        abrir(clase(devoluciones(0, "0")))
        abrirCancelar()
        sale(INSCRITOS)
        rule.onNodeWithText("Se devuelve", substring = true).assertDoesNotExist()
        noSale(SIN_PRESENTARSE)
    }

    @Test fun `con un SERVIDOR anterior cancelar la clase no la relee`() {
        abrir(clase(""))
        val antes = lecturas
        abrirCancelar()
        sale(INSCRITOS)
        rule.onNodeWithText("Se devuelve", substring = true).assertDoesNotExist()
        assertEquals(antes, lecturas)
    }

    /** [anunciado]: cuántas decía la ventana que se devolvían. */
    private fun cancelarYContesta(depositRefunds: String, anunciado: Int = 1) {
        abrir(clase(devoluciones(anunciado, "${anunciado * 300}")))
        coEvery { api.cancel("s1") } answers {
            laClase = laClase.copy(status = ClassSessionStatus.CANCELLED)
            Result.success(clase(""","status":"CANCELLED"$depositRefunds"""))
        }
        abrirCancelar()
        tocar("Cancelar sesión")
        sale("Sesión cancelada")
    }

    /** Sólo lo que el SERVIDOR confirma: que se pidió. El banco pudo rechazar alguna, o ya terminar. */
    private fun diceComoQuedo(depositRefunds: String, texto: String) {
        cancelarYContesta(""","depositRefunds":$depositRefunds""")
        sale(texto)
        rule.onNodeWithText("Se devuelve", substring = true).assertDoesNotExist()
        assertEquals("se cierra antes de leerlo", false, cerrada)
        rule.mainClock.advanceTimeBy(5_000)
        assertEquals(true, cerrada)
        noSale("Sesión cancelada")
    }

    /** La ventana decía una de $300; pagaron dos más mientras estaba abierta. */
    @Test fun `P1 la clase cancelada dice cuanto se pidio devolver de verdad, y se cierra despues de leerlo`() =
        diceComoQuedo("""{"count":3,"total":"900"}""", "Se pidió devolver \$900.00 en total de 3 reservas pagadas en línea.")

    @Test fun `la clase cancelada con una sola pagada`() =
        diceComoQuedo("""{"count":1,"total":"300"}""", "Se pidió devolver \$300.00 de una reserva pagada en línea.")

    @Test fun `la clase cancelada con un monto ilegible no inventa cuanto`() =
        diceComoQuedo("""{"count":3,"total":"?"}""", "Se pidió devolver el dinero de 3 reservas pagadas en línea.")

    /** Llegó el único que había pagado, u otra persona la canceló antes: la ventana prometía $300. */
    @Test fun `P1 se anuncio una devolucion y esta cancelacion no pidio ninguna - lo dice`() =
        diceComoQuedo("""{"count":0,"total":"0"}""", "En esta cancelación no se pidió ninguna devolución: revisa cómo quedó cada reserva.")

    @Test fun `P1 mientras se cancela la clase el boton lo dice, y no se puede tocar otra vez`() {
        val respuesta = CompletableDeferred<Result<ClassSession>>()
        abrir(clase(devoluciones(1, "300")))
        coEvery { api.cancel("s1") } coAnswers { respuesta.await() }
        abrirCancelar()
        tocar("Cancelar sesión")
        sinVentana()
        rule.onNodeWithText("Cancelando…").assertIsNotEnabled()
        noSale("Cancelar sesión")

        respuesta.complete(Result.failure(IllegalStateException("La clase ya empezó.")))
        rule.waitForIdle()
        rule.onNodeWithText("Cancelar sesión").assertIsEnabled()
        noSale("Cancelando…")
    }

    @Test fun `mientras quita a alguien no se puede cancelar la clase, y no dice que la cancela`() {
        val respuesta = CompletableDeferred<Unit>()
        abrir(clase("")) { respuesta.await(); Result.success(Unit) }
        abrirQuitar()
        tocar("Quitar")
        rule.onNodeWithText("Detalles").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.onNodeWithText("Cancelar sesión").assertIsNotEnabled()
        noSale("Cancelando…")
        respuesta.complete(Unit)
        rule.waitForIdle()
        rule.onNodeWithText("Cancelar sesión").assertIsEnabled()
    }

    private fun comoSiempre(depositRefunds: String, anunciado: Int) {
        cancelarYContesta(depositRefunds, anunciado)
        rule.onNodeWithText("evol", substring = true).assertDoesNotExist() // ni «Devolución» ni «devolvió»
        assertEquals(true, cerrada)
    }
    @Test fun `la clase cancelada sin nada que devolver dice lo de siempre`() = comoSiempre(""","depositRefunds":{"count":0,"total":"0"}""", anunciado = 0)
    @Test fun `la clase cancelada en un SERVIDOR anterior dice lo de siempre`() = comoSiempre("", anunciado = 1)

    @Test fun `P1 cancelar la clase sin respuesta - no afirma nada, dura y ensena como quedo`() {
        abrir(clase(devoluciones(1, "300")))
        coEvery { api.cancel("s1") } answers { laClase = laClase.copy(status = ClassSessionStatus.CANCELLED); Result.failure(ClaseSinConfirmar()) }
        abrirCancelar()
        tocar("Cancelar sesión")
        sale("Cancelada") // releída
        rule.mainClock.advanceTimeBy(6_000)
        sale(NO_SABEMOS)
        noSale("Sesión cancelada")
        assertEquals("sigue en la clase", false, cerrada)
        coVerify(exactly = 1) { api.cancel("s1") }
    }

    // MARK: - Cabe en un teléfono con la letra al máximo de Android

    /** El botón, a la vista sin deslizar; lo del dinero, entero al deslizar. */
    private fun cabe(boton: String, vararg textos: String) {
        val alBoton = enVentana(boton)
        alBoton.seVeEntero(boton)
        rule.textoCompleto(boton, hasAnyAncestor(isDialog()) and hasAnyAncestor(hasClickAction()))
        textos.forEach {
            val renglon = rule.onNode(hasText(it) and hasAnyAncestor(isDialog()), useUnmergedTree = true)
            renglon.performScrollTo()
            renglon.seVeEntero(it)
            rule.textoCompleto(it, hasAnyAncestor(isDialog()))
        }
        alBoton.seVeEntero(boton)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w360dp-h740dp")
    fun `cabe cancelar la clase en un telefono con la letra al maximo`() {
        RuntimeEnvironment.setFontScale(2f)
        abrir(clase(devoluciones(3, "900", noShowCount = 1)))
        abrirCancelar()
        cabe("Cancelar sesión", "Se devuelven \$900.00 en total de 3 reservas pagadas en línea.", SIN_PRESENTARSE)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w360dp-h740dp")
    fun `cabe quitar en un telefono con la letra al maximo`() {
        RuntimeEnvironment.setFontScale(2f)
        lee("Ana López", pregunta())
        abrir(clase(devoluciones(1, "300")))
        abrirQuitar()
        cabe(
            "Quitar", "¿Qué hacemos con sus \$300.00?",
            "Se le devuelven", "A su tarjeta. No se puede deshacer", "El negocio se los queda", "No tiene correo: avísale tú",
        )
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w360dp-h740dp")
    fun `cabe quitar sin internet en un telefono con la letra al maximo`() {
        RuntimeEnvironment.setFontScale(2f)
        coEvery { reservas.releer("Ana López") } returns Result.failure(SocketTimeoutException("timeout"))
        abrir(clase(devoluciones(1, "300")))
        conectado.value = false
        abrirQuitar()
        cabe("Quitar", NO_PUDIMOS, "Reintentar", SIN_INTERNET)
    }
}
