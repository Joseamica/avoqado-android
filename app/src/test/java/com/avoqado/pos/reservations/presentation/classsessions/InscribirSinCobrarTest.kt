package com.avoqado.pos.reservations.presentation.classsessions

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.navigation.MainGraphAccess
import com.avoqado.pos.navigation.MainTab
import com.avoqado.pos.navigation.MainTabsPolicy
import com.avoqado.pos.navigation.resolveMainGraphSnapshot
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.model.AddAttendeeRequest
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionAttendee
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.settings.domain.PosMode
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:d4b40380:D4: quien no tiene la pestaña «Cobrar» (recepción) no ve «Inscribir y cobrar», que lo mandaba a ella; «Solo inscribir» sí. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class InscribirSinCobrarTest {

    @get:Rule val compose = createComposeRule()

    private val inscritos = mutableListOf<AddAttendeeRequest>()
    private val porCobrar = ClassCheckoutSeed()
    private var idasACobrar = 0

    private val clase = Json { ignoreUnknownKeys = true }.decodeFromString(
        ClassSession.serializer(),
        """{"id":"s1","venueId":"v1","productId":"p1","product":{"id":"p1","name":"Yoga"},"startsAt":"2026-10-28T14:51:00.000Z",
            "endsAt":"2026-10-28T15:51:00.000Z","duration":60,"capacity":10,"reservations":[],"enrolled":0}""",
    )

    private fun vm() = ClassSessionDetailViewModel(
        repository = mockk<ClassSessionRepository>().also {
            every { it.changes } returns MutableSharedFlow()
            coEvery { it.fetchOne("s1", any()) } returns Result.success(clase)
            coEvery { it.addAttendee("s1", capture(inscritos)) } returns Result.success(ClassSessionAttendee(id = "r1"))
        },
        customersRepository = mockk<CustomersRepository>().also {
            coEvery { it.fetchCustomers(any(), any()) } returns Result.success(listOf(Customer(id = "c1", firstName = "P1")))
        },
        staffRepository = mockk<StaffRepository>().also { coEvery { it.getActiveStaff(any()) } returns Result.success(emptyList()) },
        secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueTimezone } returns "America/Mexico_City" },
        classCheckoutSeed = porCobrar,
        savedStateHandle = SavedStateHandle(mapOf("sessionId" to "s1")),
        reservationRepository = mockk(),
        capabilityProvider = { ReservationsCapability(true, true, true, true) },
        connectivity = mockk<ConnectivityMonitor>(relaxed = true).also {
            every { it.isConnected } returns MutableStateFlow(true)
            every { it.isServerReachable } returns MutableStateFlow(true)
            every { it.isFullyConnected } returns true
        },
    )

    /** La barra de abajo de ese puesto, por el mismo camino que la app: `RoleManager` → `MainTabsPolicy` → la foto del grafo. */
    private fun veCobrar(puesto: String): Boolean {
        val puestos = RoleManager(mockk<SecureStorage>(relaxed = true).also { every { it.userRole } returns puesto })
        val pestanas = MainTabsPolicy.visibleTabs(
            reservationsEnabled = true, planAllowsReservations = true, posMode = PosMode.RESERVATIONS,
            canAccessPOS = puestos.canAccessPOS, canAccessInventory = false, canAccessTransactions = false,
        )
        return MainTab.CHECKOUT in resolveMainGraphSnapshot(pestanas, pestanas.first(), MainGraphAccess(puestos.canAccessPOS, false, false)).visibleTabs
    }

    private fun abrirAgregarAsistente(puesto: String) {
        val vm = vm()
        val buscador = CustomersViewModel(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        compose.setContent {
            AvoqadoTheme {
                ClassSessionDetailScreen({}, {}, onChargeSeeded = if (veCobrar(puesto)) ({ idasACobrar++ }) else null, viewModel = vm, buscador = buscador)
            }
        }
        compose.onNodeWithText("Asistentes (0/10)").tocar()
        abrirHoja()
        compose.onNodeWithText("Cliente existente").assertExists()
    }

    private fun abrirHoja() {
        compose.onNodeWithText("Agregar asistente").tocar()
        compose.mainClock.advanceTimeBy(500) // la hoja sale cuando dejan de tocar (hz:01434b10:D2)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(600) // y el primer medio segundo no elige a nadie (hz:99e19f75:D12)
        compose.waitForIdle()
    }

    private fun SemanticsNodeInteraction.tocar() {
        performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun irAInvitado() {
        compose.onNodeWithText("Invitado").tocar()
        compose.onNodeWithText("Nombre*").performTextInput("P2")
    }

    @Test fun `recepcion inscribe a un cliente y no ve Inscribir y cobrar`() {
        abrirAgregarAsistente("HOST")
        compose.onNodeWithContentDescription("Inscribir y cobrar").assertDoesNotExist()
        compose.onNodeWithContentDescription("Solo inscribir").tocar()
        assertEquals(listOf("c1"), inscritos.map { it.customerId })
        assertFalse(porCobrar.hasPending())
        compose.onNodeWithText("Cliente existente").assertDoesNotExist() // la hoja se cerró, como siempre
    }

    @Test fun `recepcion inscribe a un invitado y no ve Inscribir y cobrar`() {
        abrirAgregarAsistente("HOST")
        irAInvitado()
        compose.onNodeWithText("Inscribir y cobrar").assertDoesNotExist()
        compose.onNodeWithText("Solo inscribir").tocar()
        assertEquals(listOf("P2"), inscritos.map { it.guestName })
        assertFalse(porCobrar.hasPending())
    }

    @Test fun `Solo inscribir aparta los Lugares elegidos con cliente y con invitado`() {
        abrirAgregarAsistente("HOST")
        repeat(2) { compose.onNodeWithText("+").tocar() }
        compose.onNodeWithContentDescription("Solo inscribir").tocar()
        assertEquals(listOf(3), inscritos.map { it.partySize })

        abrirHoja()
        irAInvitado()
        compose.onNodeWithText("+").tocar()
        compose.onNodeWithText("Solo inscribir").tocar()
        assertEquals(listOf(3, 2), inscritos.map { it.partySize })
    }

    @Test fun `quien cobra ve los dos con un cliente y Inscribir y cobrar lo lleva a Cobrar`() {
        abrirAgregarAsistente("CASHIER")
        compose.onNodeWithContentDescription("Solo inscribir").assertExists()
        compose.onNodeWithContentDescription("Inscribir y cobrar").tocar()
        assertEquals("c1", inscritos.single().customerId)
        assertEquals("r1", porCobrar.consume()?.reservationId)
        assertEquals(1, idasACobrar)
    }

    @Test fun `quien cobra ve los dos con un invitado y Inscribir y cobrar lo lleva a Cobrar`() {
        abrirAgregarAsistente("CASHIER")
        irAInvitado()
        compose.onNodeWithText("Solo inscribir").assertExists()
        compose.onNodeWithText("Inscribir y cobrar").tocar()
        assertEquals("P2", inscritos.single().guestName)
        assertEquals("r1", porCobrar.consume()?.reservationId)
        assertEquals(1, idasACobrar)
    }

    @Test fun `lo ven los mismos puestos que ven la pestana Cobrar`() {
        val puestos = listOf("HOST", "KITCHEN", "VIEWER", "WAITER", "CASHIER", "MANAGER", "ADMIN", "OWNER", "SUPERADMIN")
        assertEquals(listOf("HOST", "KITCHEN", "VIEWER"), puestos.filterNot(::veCobrar))
        // En tableta y en teléfono, la clase lo decide con la lista que pinta la barra, no con otra de puestos.
        val fuente = File("src/main/java/com/avoqado/pos/navigation/AvoqadoNavGraph.kt").readLines().filter { "onChargeSeeded =" in it }
        assertEquals(2, fuente.size)
        fuente.forEach { assertEquals("onChargeSeeded = if (MainTab.CHECKOUT in graphVisibleTabs) ({ navigateToTab(MainTab.CHECKOUT) }) else null,", it.trim()) }
    }
}
