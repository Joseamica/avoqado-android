package com.avoqado.pos.reservations.presentation.classsessions

import android.os.Looper
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.lifecycle.SavedStateHandle
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClassSessionApi
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * hz:01434b10:D1: «Editar clase» › «Cualquiera» o vaciar «Notas internas» decía «¡Clase actualizada!» y no se guardaba: el null no viajaba y para el
 * SERVIDOR un campo ausente es «no lo toques». Aquí se lee el JSON que de verdad sale, con el [ClassSessionApi] de la app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h1280dp")
class EditarClaseQuitarTest {
    @get:Rule val rule = createComposeRule()

    /** Lo que contesta el SERVIDOR al leer la clase. */
    @Volatile private var laClase = clase()
    @Volatile private var sinRespuesta = false
    private val enviados = CopyOnWriteArrayList<String>()
    private lateinit var vm: ClassSessionDetailViewModel

    private fun clase(personal: String? = null, notas: String? = null): String {
        fun texto(s: String?) = s?.let { "\"$it\"" }
        return """{"id":"s1","venueId":"v1","productId":"p1","product":{"id":"p1","name":"Yoga"},"startsAt":"2026-10-28T14:51:00.000Z",
            "endsAt":"2026-10-28T15:51:00.000Z","duration":60,"capacity":10,"enrolled":0,"reservations":[],
            "assignedStaffId":${texto(personal)},"internalNotes":${texto(notas)}}"""
    }

    private fun abrir(clase: String) {
        laClase = clase
        val cliente = OkHttpClient.Builder().addInterceptor { chain ->
            val pedido = chain.request()
            if (pedido.method == "PATCH") {
                enviados += Buffer().also { pedido.body!!.writeTo(it) }.readUtf8()
                if (sinRespuesta) throw IOException("timeout")
            }
            Response.Builder().request(pedido).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(laClase.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val storage = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "v1"
            every { venueTimezone } returns "America/Mexico_City"
        }
        val red = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
            every { isFullyConnected } returns true
            every { isOnline() } returns true
        }
        vm = ClassSessionDetailViewModel(
            repository = ClassSessionRepository(ClassSessionApi(storage, cliente) { "http://localhost:1/api/v1" }, red),
            customersRepository = mockk<CustomersRepository>().also { coEvery { it.fetchCustomers(any(), any()) } returns Result.success(emptyList()) },
            staffRepository = mockk<StaffRepository>().also { coEvery { it.getActiveStaff(any()) } returns Result.success(emptyList()) },
            secureStorage = storage,
            classCheckoutSeed = ClassCheckoutSeed(),
            savedStateHandle = SavedStateHandle(mapOf("sessionId" to "s1")),
            reservationRepository = mockk(relaxed = true),
            capabilityProvider = { ReservationsCapability(true, true, true, true) },
            connectivity = red,
        )
        esperar { vm.session.value != null }
    }

    /** La respuesta llega por otro hilo: hay que dejar correr el principal para que la pantalla la reciba. */
    private fun esperar(listo: () -> Boolean) = rule.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        listo()
    }

    /** Guarda con [toque] y regresa el JSON que salió. */
    private fun loQueSale(toque: () -> Unit): String {
        val van = enviados.size + 1
        toque()
        esperar { enviados.size == van && !vm.isSubmitting.value }
        return enviados.last()
    }

    private fun guardar(personal: String?, notas: String, capacidad: Int = 10) = loQueSale { vm.update(capacidad, personal, notas) }

    @Test
    fun `en la pantalla - Cualquiera y vaciar las notas mandan null en los dos`() {
        abrir(clase(personal = "ana", notas = "Traer tapete"))
        rule.setContent { AvoqadoTheme { ClassSessionEditScreen(onClose = {}, viewModel = vm) } }
        rule.onNodeWithText("Cualquiera").performClick()
        rule.onNode(hasSetTextAction()).performTextClearance()
        assertEquals(
            """{"capacity":10,"assignedStaffId":null,"internalNotes":null}""",
            loQueSale { rule.onNodeWithText("Guardar").performClick() },
        )
        assertEquals("¡Clase actualizada!", vm.message.value?.getOrNull())
    }

    @Test
    fun `quitar sólo al personal no toca las notas, y al revés`() {
        abrir(clase(personal = "ana", notas = "Traer tapete"))
        assertEquals("""{"capacity":10,"assignedStaffId":null,"internalNotes":"Traer tapete"}""", guardar(null, "Traer tapete"))
        assertEquals("""{"capacity":10,"assignedStaffId":"ana","internalNotes":null}""", guardar("ana", ""))
    }

    @Test
    fun `dejar puros espacios en las notas también las quita`() {
        abrir(clase(notas = "Traer tapete"))
        assertEquals("""{"capacity":10,"internalNotes":null}""", guardar(null, "  \n "))
    }

    @Test
    fun `sin personal ni notas, cambiar la capacidad no manda null en ninguno`() {
        abrir(clase())
        assertEquals("""{"capacity":12}""", guardar(null, "", capacidad = 12))
    }

    @Test
    fun `lo que otra caja puso con el formulario abierto no se borra - RECEPCIÓN nunca lo vio`() {
        abrir(clase())
        laClase = clase(personal = "bea", notas = "Sala 2")
        vm.refresh()
        esperar { vm.session.value?.assignedStaffId == "bea" }
        assertEquals("""{"capacity":12}""", guardar(null, "", capacidad = 12))
    }

    @Test
    fun `elegir a otra persona y escribir notas siguen igual`() {
        abrir(clase(personal = "ana", notas = "Traer tapete"))
        assertEquals("""{"capacity":10,"assignedStaffId":"bea","internalNotes":"Sala 2"}""", guardar("bea", "Sala 2"))
    }

    @Test
    fun `lo que se mandó y no contestó pudo quedar - quitarlo después manda null`() {
        abrir(clase())
        sinRespuesta = true
        guardar("ana", "Sala 2")
        sinRespuesta = false
        assertEquals("""{"capacity":10,"assignedStaffId":null,"internalNotes":null}""", guardar(null, ""))
    }
}
