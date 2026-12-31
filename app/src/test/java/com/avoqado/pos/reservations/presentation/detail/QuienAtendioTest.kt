package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.PersonaFija
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.StaffLite
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.settings.domain.PosMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException

/** hz:db4e970e:D1 · la clienta ya llegó y la atendió otra persona: se corrige en la ficha y su cuenta va con ella. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h1280dp")
class QuienAtendioTest {

    @get:Rule val rule = createComposeRule()

    private val ana = StaffLite(id = "ana", firstName = "Ana", lastName = "Pérez")
    private val bea = StaffLite(id = "bea", firstName = "Bea", lastName = "Ruiz")
    private val cuenta = CuentaSinCobrar("o1", "RES-77", 70_000)
    private val llego = Reservation(
        id = "r1", venueId = "v", confirmationCode = "RES-LAU", cancelSecret = "s",
        status = ReservationStatus.CHECKED_IN, channel = ReservationChannel.DASHBOARD,
        startsAt = "2026-04-29T16:00:00.000Z", endsAt = "2026-04-29T17:00:00.000Z",
        duration = 60, guestName = "Laura", createdAt = "...", updatedAt = "2026-04-29T16:02:00.000Z",
        assignedStaffId = "ana", assignedStaff = ana, staffLocked = null, unpaidOrder = cuenta,
    )
    /** Lo que contesta el `PUT`: sin `staffLocked` ni su cuenta, como el SERVIDOR. */
    private val conBea = llego.copy(
        assignedStaffId = "bea", assignedStaff = bea, updatedAt = "2026-04-29T16:05:00.000Z", staffLocked = PersonaFija.NO_SE_SABE, unpaidOrder = null,
    )

    private val hayRed = MutableStateFlow(true)
    private val api = mockk<ReservationApi>(relaxed = true)
    private val equipo = mockk<StaffRepository> {
        coEvery { getActiveStaff(any()) } returns Result.success(
            listOf(StaffMember("ana", "Ana", "Pérez"), StaffMember("bea", "Bea", "Ruiz", showAsSeller = false)),
        )
    }
    private val reloj = mockk<SecureStorage>(relaxed = true) {
        every { venueTimezone } returns "America/Mexico_City"
        every { venueId } returns "v"
        every { venueType } returns "BEAUTY_SALON"
    }

    @Before fun preparar() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun soltar() = Dispatchers.resetMain()

    private fun abrir(r: Reservation, puedeEditar: Boolean = true): ReservationDetailViewModel {
        coEvery { api.get("r1", any(), any()) } returns Result.success(r)
        coEvery { api.releer("r1") } returns Result.success(r)
        val red = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isOnline() } answers { hayRed.value }
            every { isConnected } returns hayRed
            every { isServerReachable } returns MutableStateFlow(true)
            every { isFullyConnected } answers { hayRed.value }
        }
        val vm = ReservationDetailViewModel(
            ReservationRepository(api, mockk(relaxed = true), red), { ReservationsCapability(true, true, puedeEditar, true) }, reloj,
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            SavedStateHandle(mapOf("reservationId" to "r1")), red, mockk { every { currentMode } returns MutableStateFlow(PosMode.RETAIL) }, mockk(relaxed = true),
            equipo,
        )
        rule.setContent {
            ReservationDetailScreen(onClose = {}, onReschedule = {}, onCancel = {}, formatter = VenueDateTimeFormatter(reloj), viewModel = vm)
        }
        rule.waitForIdle()
        return vm
    }

    private val boton = "Cambiar quién atendió"
    /** El toque directo: la hoja sube animada y su renglón puede quedar fuera de la vista de la prueba. */
    private fun tocarEnLaLista(nombre: String) {
        rule.onNode(hasText(nombre) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
    }
    private fun elegir(nombre: String) {
        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.waitForIdle()
        tocarEnLaLista(nombre)
        rule.waitForIdle()
    }
    private fun noSePuede() = rule.onNodeWithText(boton).assertDoesNotExist()

    @Test
    fun `P1 se elige a Bea - va con quien ensenaba la ficha, se ve Bea y se dice`() {
        val mandados = mutableListOf<UpdateReservationRequest>()
        coEvery { api.update("r1", capture(mandados), any()) } answers {
            coEvery { api.get("r1", any(), any()) } returns Result.success(conBea.copy(staffLocked = null, unpaidOrder = cuenta))
            Result.success(conBea)
        }
        abrir(llego)

        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.onNodeWithText("¿Quién atendió a Laura?").assertExists()
        rule.onNodeWithText("La cuenta RES-77 también pasa a nombre de quien elijas. Si pagas comisión a quien atiende, al cobrarla será de esa persona.").assertExists()
        rule.onNodeWithText("que ya pagó no cambia", substring = true).assertDoesNotExist()
        tocarEnLaLista("Bea Ruiz")
        rule.waitForIdle()

        val json = Json { encodeDefaults = false }
        assertEquals(listOf("""{"assignedStaffId":"bea","expectedStaffId":"ana"}"""), mandados.map { json.encodeToString(UpdateReservationRequest.serializer(), it) })
        rule.onNodeWithText("Listo: Bea Ruiz atendió a Laura").assertExists()
        rule.onNodeWithText("Bea Ruiz").assertExists()
        rule.onNodeWithText(boton).performScrollTo().assertIsEnabled()
    }

    @Test
    fun `P1 no tenia a nadie - dice Sin asignar y manda que no habia nadie`() {
        val mandados = mutableListOf<UpdateReservationRequest>()
        coEvery { api.update("r1", capture(mandados), any()) } returns Result.success(conBea)
        abrir(llego.copy(assignedStaffId = null, assignedStaff = null, unpaidOrder = cuenta.copy(paidCents = 30_000)))
        rule.onNodeWithText("Sin asignar").assertExists()

        rule.onNodeWithText(boton).performScrollTo().performClick()
        rule.onNodeWithText("La comisión de los $300.00 que ya pagó no cambia.").assertExists()
        tocarEnLaLista("Bea Ruiz")
        rule.waitForIdle()

        assertEquals("""{"assignedStaffId":"bea","expectedStaffId":null}""", Json.encodeToString(UpdateReservationRequest.serializer(), mandados.single()))
    }

    @Test
    fun `P1 cobrada o separada - sin boton, y dice por que`() {
        for ((codigo, texto) in listOf(
            "ORDER_CLOSED" to "La cuenta RES-77 ya se cerró: quién atendió ya no se cambia.",
            "ORDER_SHARED" to "La cuenta se separó o se juntó con la RES-77: quién atendió ya no se cambia.",
            "OTRO_NUEVO" to "Quién atendió ya no se cambia.",
        )) assertEquals(texto, porQueNoSeCambia(PersonaFija(codigo, "RES-77")))
        abrir(llego.copy(status = ReservationStatus.COMPLETED, staffLocked = PersonaFija("ORDER_CLOSED", "RES-77"), unpaidOrder = null))
        noSePuede()
        rule.onNodeWithText("La cuenta RES-77 ya se cerró: quién atendió ya no se cambia.").assertExists()
    }

    @Test
    fun `P1 con la lista abierta otra caja la cobra - la lista se cierra y no se manda nada`() {
        val vm = abrir(llego)
        rule.onNodeWithText(boton).performScrollTo().performClick()
        coEvery { api.get("r1", any(), any()) } returns
            Result.success(llego.copy(staffLocked = PersonaFija("ORDER_CLOSED", "RES-77"), unpaidOrder = null))
        vm.refrescar()
        rule.waitForIdle()
        rule.onNodeWithText("¿Quién atendió a Laura?").assertDoesNotExist()
        coVerify(exactly = 0) { api.update(any(), any(), any()) }
    }

    @Test
    fun `un SERVIDOR anterior no lo dice - ni boton ni motivo`() {
        abrir(llego.copy(staffLocked = PersonaFija.NO_SE_SABE))
        noSePuede()
        rule.onNodeWithText("Quién atendió ya no se cambia.").assertDoesNotExist()
    }

    @Test
    fun `quien no puede editar no lo ve, ni el motivo`() {
        abrir(llego.copy(staffLocked = PersonaFija("ORDER_CLOSED", "RES-77")), puedeEditar = false)
        noSePuede()
        rule.onNodeWithText("quién atendió ya no se cambia.", substring = true).assertDoesNotExist()
    }

    @Test
    fun `antes de llegar va con Editar`() {
        abrir(llego.copy(status = ReservationStatus.CONFIRMED))
        noSePuede()
    }

    @Test
    fun `la de una clase no se cambia`() {
        abrir(llego.copy(classSessionId = "c1"))
        noSePuede()
    }

    @Test
    fun `tocar a la misma persona no manda nada`() {
        abrir(llego)
        rule.onNodeWithText(boton).performScrollTo().performClick()
        // «Ana Pérez» sale en la ficha y en la lista: la de la lista es la que se toca.
        tocarEnLaLista("Ana Pérez")
        rule.waitForIdle()
        coVerify(exactly = 0) { api.update(any(), any(), any()) }
    }

    @Test
    fun `sin internet sale en gris y dice por que`() {
        hayRed.value = false
        abrir(llego)
        rule.onNodeWithText(boton).performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Sin conexión: para cambiar quién atendió necesitas internet. Inténtalo cuando regrese.").assertExists()
    }

    @Test
    fun `P1 respuesta perdida - no dice listo, y repetirla pregunta de nuevo, no repite lo de entonces`() {
        val llaves = mutableListOf<String>()
        coEvery { api.update("r1", any(), capture(llaves)) } returns Result.failure(SocketTimeoutException("timeout"))
        val vm = abrir(llego)
        elegir("Bea Ruiz")
        assertNull(vm.state.value.justCompletedAction)
        rule.onNodeWithText(ReservationRepository.SIN_SABER_SI_SE_GUARDO).assertExists()

        coEvery { api.update("r1", any(), capture(llaves)) } returns Result.success(conBea)
        elegir("Bea Ruiz")
        rule.onNodeWithText("Listo: Bea Ruiz atendió a Laura").assertExists()
        assertEquals(2, llaves.distinct().size)
    }

    @Test
    fun `P1 guardado y la lectura siguiente falla - sigue diciendo cuanto falta cobrar y se puede volver a cambiar`() {
        coEvery { api.update("r1", any(), any()) } answers {
            coEvery { api.get("r1", any(), any()) } returns Result.failure(SocketTimeoutException("timeout"))
            coEvery { api.releer("r1") } returns Result.failure(SocketTimeoutException("timeout"))
            Result.success(conBea)
        }
        val vm = abrir(llego)
        elegir("Bea Ruiz")
        assertEquals("bea" to cuenta, vm.state.value.reservation.let { it?.assignedStaffId to it?.unpaidOrder })
        rule.onNodeWithText(boton).performScrollTo().assertIsEnabled()
    }

    @Test
    fun `el no del SERVIDOR se dice tal cual`() {
        val texto = "Esa persona ya tiene otra a esa hora: RES-OTRA. Toca «Completar» en ésta y vuelve a cambiarla."
        coEvery { api.update("r1", any(), any()) } returns Result.failure(ReservationApiException(409, texto, "RESERVATION_STAFF_BUSY_COMPLETE_FIRST"))
        abrir(llego)
        elegir("Bea Ruiz")
        rule.onNodeWithText(texto).assertExists()
        rule.onNodeWithText("Ana Pérez").assertExists()
    }

    @Test
    fun `P1 staffLocked se lee como lo manda el SERVIDOR - null, un motivo, o nada`() {
        val json = Json { ignoreUnknownKeys = true; isLenient = true }
        fun lee(extra: String) = json.decodeFromString(
            Reservation.serializer(),
            """{"id":"r1","venueId":"v","confirmationCode":"X","cancelSecret":"s","status":"CHECKED_IN","channel":"DASHBOARD",
               "startsAt":"2026-04-29T16:00:00.000Z","endsAt":"2026-04-29T17:00:00.000Z","duration":60,"createdAt":"a","updatedAt":"b"$extra}""",
        ).staffLocked
        assertNull(lee(""","staffLocked":null"""))
        assertEquals(PersonaFija("ORDER_SHARED", "RES-9"), lee(""","staffLocked":{"code":"ORDER_SHARED","orderNumber":"RES-9"}"""))
        assertEquals(PersonaFija.NO_SE_SABE, lee(""))
    }
}
