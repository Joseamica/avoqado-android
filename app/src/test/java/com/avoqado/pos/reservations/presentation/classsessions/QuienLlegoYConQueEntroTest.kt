package com.avoqado.pos.reservations.presentation.classsessions

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.presentation.components.ClassSessionBlock
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.UnknownHostException

/** hz:2d212ea6:D7: la lista de la clase dice quién llegó, a qué hora y con qué entró, con las palabras del panel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h1280dp")
class QuienLlegoYConQueEntroTest {

    @get:Rule val compose = createComposeRule()

    private val servidor = MutableStateFlow(true)
    private var lecturas = 0
    private var falla = false

    private fun persona(nombre: String, access: String?, extra: String = "") =
        """{"id":"$nombre","guestName":"$nombre","guestPhone":"55","status":"CONFIRMED","partySize":1${access?.let { ""","access":$it""" }.orEmpty()}$extra}"""

    private fun clase(personas: List<String>, resto: String = "") = Json { ignoreUnknownKeys = true; isLenient = true }.decodeFromString(
        ClassSession.serializer(),
        """{"id":"s1","venueId":"v1","productId":"p1","product":{"id":"p1","name":"Yoga"},"startsAt":"2026-10-28T14:51:00.000Z",
            "endsAt":"2026-10-28T15:51:00.000Z","duration":60,"capacity":40,"reservations":[${personas.joinToString()}],"enrolled":${personas.size}$resto}""",
    )

    private fun abrir(clase: ClassSession) {
        val vm = ClassSessionDetailViewModel(
            repository = mockk<ClassSessionRepository>().also {
                every { it.changes } returns MutableSharedFlow()
                coEvery { it.fetchOne("s1", any()) } answers {
                    lecturas++
                    if (falla) Result.failure(UnknownHostException()) else Result.success(clase)
                }
            },
            customersRepository = mockk<CustomersRepository>().also { coEvery { it.fetchCustomers(any(), any()) } returns Result.success(emptyList()) },
            staffRepository = mockk<StaffRepository>().also { coEvery { it.getActiveStaff(any()) } returns Result.success(emptyList()) },
            secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueTimezone } returns "America/Mexico_City" },
            classCheckoutSeed = ClassCheckoutSeed(),
            savedStateHandle = SavedStateHandle(mapOf("sessionId" to "s1")),
            reservationRepository = mockk(),
            capabilityProvider = { ReservationsCapability(true, true, true, true) },
            connectivity = mockk<ConnectivityMonitor>(relaxed = true).also {
                every { it.isConnected } returns MutableStateFlow(true)
                every { it.isServerReachable } returns servidor
                every { it.isFullyConnected } returns true
            },
        )
        val buscador = CustomersViewModel(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        compose.setContent { AvoqadoTheme { ClassSessionDetailScreen({}, {}, onChargeSeeded = null, viewModel = vm, buscador = buscador) } }
        compose.onNodeWithText("Asistentes (", substring = true).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun seLee(texto: String) {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(texto, substring = true))
    }
    private fun noSeLee(texto: String) = compose.onNodeWithText(texto, substring = true).assertDoesNotExist()

    @Test fun `cada forma de entrar dice lo mismo que el panel`() {
        abrir(
            clase(
                listOf(
                    persona("Pase", """{"kind":"PASS","provider":"WELLHUB"}"""),
                    persona("Paquete", """{"kind":"CREDIT_PACK","packName":"8 clases","coveredSeats":1}"""),
                    persona("Dos lugares", """{"kind":"CREDIT_PACK","packName":"Mensual","coveredSeats":1}""").replace("\"partySize\":1", "\"partySize\":2"),
                    persona("Pagada", """{"kind":"PAID_ORDER"}"""),
                    persona("Abono", """{"kind":"PARTIAL_ORDER"}"""),
                    persona("En línea", """{"kind":"ONLINE_PAYMENT","amount":1250.5}"""),
                    persona("Cortesía", """{"kind":"NO_CHARGE"}"""),
                    persona("Gratis", """{"kind":"FREE"}"""),
                    persona("Devuelta", """{"kind":"REFUNDED"}"""),
                    persona("Nada", """{"kind":"NONE"}"""),
                ),
            ),
        )
        listOf(
            "Wellhub", "8 clases", "Mensual · cubre 1 de 2 lugares", "Clase pagada", "Con abono, falta el resto", "Pagó $1,250.50 en línea",
            "Cortesía o descuento: $0", "Clase gratis", "Pago devuelto", "Sin pago registrado", "Si le descontaste la clase a mano",
        ).forEach(::seLee)
        noSeLee("debe")
    }

    @Test fun `quien llego trae su hora y las Completada salen en la lista, cuentan arriba y no se quitan`() {
        abrir(
            clase(
                listOf(persona("Ana", null, ""","arrivedAt":"2026-10-28T14:45:00.000Z"""").replace("CONFIRMED", "CHECKED_IN")),
                ""","completed":[${persona("Karla", """{"kind":"FREE"}""", ""","arrivedAt":null""").replace("CONFIRMED", "COMPLETED")}],"completedTotal":3""",
            ),
        )
        seLee("Llegó")
        seLee("08:45")
        seLee("Karla")
        seLee("Completada")
        seLee("2 más")
        compose.onNodeWithText("Asistentes (2/40)").assertExists()
        compose.onAllNodesWithContentDescription("Eliminar").assertCountEquals(1) // sólo Ana
    }

    @Test fun `el calendario cuenta tambien las Completada y dice Lleno`() {
        val base = clase(emptyList()).copy(capacity = 3, enrolled = 1)
        compose.setContent {
            AvoqadoTheme {
                Column {
                    ClassSessionBlock(base.copy(completedSeats = 2), {})
                    ClassSessionBlock(base.copy(completedSeats = 1), {})
                    ClassSessionBlock(base, {}) // SERVIDOR anterior: como hoy
                }
            }
        }
        listOf("3/3", "Lleno", "2/3", "1 cupo", "1/3", "2 cupos").forEach { compose.onNodeWithText(it).assertExists() }
    }

    @Test fun `un tipo que esta version no conoce, uno sin proveedor o un SERVIDOR anterior no pintan nada`() {
        abrir(clase(listOf(persona("Nuevo", """{"kind":"CRIPTO","cosa":1}"""), persona("Pase raro", """{"kind":"PASS","provider":"OTRO"}"""), persona("Vieja", null))))
        seLee("Vieja")
        noSeLee("CRIPTO")
        noSeLee("OTRO")
        noSeLee("Sin pago registrado")
        noSeLee("Esta lista es de las")
    }

    @Test fun `sin red dice de que hora es la lista y al volver se pide sola`() {
        abrir(clase(listOf(persona("Ana", null))))
        val antes = lecturas
        noSeLee("Esta lista es de las")
        servidor.value = false
        compose.waitForIdle()
        seLee("Sin conexión. Esta lista es de las")
        falla = true
        servidor.value = true
        compose.waitForIdle()
        assertEquals("se pide una vez al volver", antes + 1, lecturas)
        seLee("No se pudo actualizar. Esta lista es de las") // volvió la red pero la lectura no: no se calla
        falla = false
        servidor.value = false
        compose.waitForIdle()
        servidor.value = true
        compose.waitForIdle()
        noSeLee("Esta lista es de las")
    }
}
