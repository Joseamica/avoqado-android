package com.avoqado.pos.reservations.presentation.classsessions

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.DescuentoDelCliente
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.components.ToquesDelPos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.InscripcionSinConfirmar
import com.avoqado.pos.reservations.data.YaSeConto
import com.avoqado.pos.reservations.data.model.AddAttendeeRequest
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionAttendee
import com.avoqado.pos.reservations.data.model.ClassSessionStatus
import com.avoqado.pos.reservations.data.model.PackageUse
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import android.os.SystemClock
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import io.mockk.coVerify
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.UndoNoShowPlan
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import kotlinx.coroutines.awaitCancellation
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:99e19f75:D3: al inscribir a mano se usa su paquete y se dice; si no la cubre, también, con «Cobrar» a la mano. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp")
class PaqueteAlInscribirTest {

    @get:Rule val compose = createComposeRule()

    private val pedidas = mutableListOf<AddAttendeeRequest>()
    private val porCobrar = ClassCheckoutSeed()
    private var idasACobrar = 0
    private var pestanasTrabadasAlIrACobrar = false
    private lateinit var contesta: suspend () -> Result<ClassSessionAttendee>
    private var lecturas = 0
    private val reservas = mockk<ReservationRepository>()

    private val usado = PackageUse(used = true, message = "Se usó 1 clase de «8 clases»: le quedan 4.")
    private val sinPaquete = PackageUse(used = false, message = "No tiene un paquete vigente para esta clase.", reason = "NO_PACKAGE")
    private val noAlcanza = PackageUse(used = false, message = "A su paquete «8 clases» le queda 1 clase y son 2 lugares.", reason = "NOT_ENOUGH")
    private val ana = Customer(
        id = "c1", firstName = "Ana", lastName = "Gómez",
        descuentoDelCliente = DescuentoDelCliente("d-10", "Cliente frecuente", "PERCENTAGE", 10.0),
    )
    private var clientas = listOf(ana)
    private lateinit var modelo: ClassSessionDetailViewModel
    private lateinit var atras: OnBackPressedDispatcher

    private var clase = Json { ignoreUnknownKeys = true }.decodeFromString(
        ClassSession.serializer(),
        """{"id":"s1","venueId":"v1","productId":"p1","product":{"id":"p1","name":"Yoga"},"startsAt":"2026-10-28T14:51:00.000Z",
            "endsAt":"2026-10-28T15:51:00.000Z","duration":60,"capacity":10,"reservations":[],"enrolled":0}""",
    )

    private fun abrir(respuesta: PackageUse?, cobra: Boolean = true) = abrir(cobra) { Result.success(ClassSessionAttendee(id = "r1", packageUse = respuesta)) }

    private fun abrir(cobra: Boolean = true, hoja: Boolean = true, respuesta: suspend () -> Result<ClassSessionAttendee>) {
        contesta = respuesta
        modelo = modelo()
        val buscador = CustomersViewModel(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        compose.setContent {
            atras = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            AvoqadoTheme { Box(ToquesDelPos.modifier) { ClassSessionDetailScreen({}, { ediciones++ }, onChargeSeeded = if (cobra) ({ idasACobrar++; pestanasTrabadasAlIrACobrar = PantallaDelPos.guardandoAlta.value }) else null, viewModel = modelo, buscador = buscador) } }
        }
        compose.onNodeWithText("Asistentes (0/10)").tocar()
        if (hoja) abrirHoja()
    }

    private fun modelo() = ClassSessionDetailViewModel(
            repository = mockk<ClassSessionRepository>().also {
                every { it.changes } returns MutableSharedFlow()
                coEvery { it.fetchOne("s1", any()) } answers { lecturas++; Result.success(clase) }
                coEvery { it.addAttendee("s1", capture(pedidas)) } coAnswers { contesta() }
            },
            customersRepository = mockk<CustomersRepository>().also {
                coEvery { it.fetchCustomers(any(), any()) } returns Result.success(clientas)
            },
            staffRepository = mockk<StaffRepository>().also { coEvery { it.getActiveStaff(any()) } returns Result.success(emptyList()) },
            secureStorage = mockk<SecureStorage>(relaxed = true).also { every { it.venueTimezone } returns "America/Mexico_City" },
            classCheckoutSeed = porCobrar,
            savedStateHandle = SavedStateHandle(mapOf("sessionId" to "s1")),
            reservationRepository = reservas,
            capabilityProvider = { ReservationsCapability(true, true, true, true) },
            connectivity = mockk<ConnectivityMonitor>(relaxed = true).also {
                every { it.isConnected } returns MutableStateFlow(true)
                every { it.isServerReachable } returns MutableStateFlow(true)
                every { it.isFullyConnected } returns true
            },
        )

    @After fun soltar() { PantallaDelPos.guardandoAlta.value = false }

    private fun abrirHoja() {
        compose.onNodeWithText("Agregar asistente").tocar()
        compose.mainClock.advanceTimeBy(500) // la hoja sale cuando dejan de tocar (hz:01434b10:D2)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(600) // y el primer medio segundo no elige a nadie (hz:99e19f75:D12)
        compose.waitForIdle()
    }
    /** Un segundo sin tocar. Con la pantalla al día antes y después: adelantar el reloj no le avisa del último toque. */
    private fun conCalma() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1_100)
        compose.waitForIdle()
    }
    private fun soloInscribir() = compose.onNodeWithContentDescription("Solo inscribir").tocar()
    private fun inscribirYCobrar() = compose.onNodeWithContentDescription("Inscribir y cobrar").tocar()
    private fun seLee(texto: String) = compose.onNodeWithText(texto).assertExists()
    private fun noSeLee(texto: String) = compose.onNodeWithText(texto).assertDoesNotExist()

    private fun SemanticsNodeInteraction.tocar() {
        performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun noFueACobrar() {
        assertFalse(porCobrar.hasPending())
        assertEquals(0, idasACobrar)
    }

    @Test fun `Solo inscribir usa su paquete y lo dice, sin nada que tocar`() {
        abrir(usado)
        soloInscribir()
        assertEquals(true, pedidas.single().usePackage)
        seLee("¡Asistente agregado!")
        seLee("Se usó 1 clase de «8 clases»: le quedan 4.")
        noFueACobrar()
    }

    @Test fun `Inscribir y cobrar con paquete no la lleva a pagar otra vez`() {
        abrir(usado)
        inscribirYCobrar()
        seLee("Se usó 1 clase de «8 clases»: le quedan 4. No hay nada que cobrar.")
        noSeLee("Cliente existente") // la hoja se cerró
        noFueACobrar()
    }

    @Test fun `sin paquete, Solo inscribir lo avisa y Cobrar la lleva a la caja`() {
        abrir(sinPaquete)
        soloInscribir()
        seLee("Ana G. ya tiene su lugar")
        seLee("No tiene un paquete vigente para esta clase.")
        noFueACobrar()
        compose.onNodeWithText("Cobrar").tocar()
        assertEquals("r1", porCobrar.consume()?.reservationId)
        assertEquals(1, idasACobrar)
        noSeLee("Ana G. ya tiene su lugar")
    }

    @Test fun `sin paquete, Ahora no la deja inscrita sin cobrar`() {
        abrir(sinPaquete)
        soloInscribir()
        compose.onNodeWithText("Ahora no").tocar()
        noSeLee("Ana G. ya tiene su lugar")
        noFueACobrar()
    }

    @Test fun `recepcion, que no cobra, lo lee y sólo cierra`() {
        abrir(sinPaquete, cobra = false)
        soloInscribir()
        noSeLee("Cobrar")
        compose.onNodeWithText("Entendido").tocar()
        noSeLee("Ana G. ya tiene su lugar")
        noFueACobrar()
    }

    @Test fun `sin paquete, Inscribir y cobrar va directo a la caja, como siempre`() {
        abrir(sinPaquete)
        inscribirYCobrar()
        assertEquals("r1", porCobrar.consume()?.reservationId)
        assertEquals(1, idasACobrar)
        noSeLee("Ana G. ya tiene su lugar")
    }

    @Test fun `su paquete no alcanza - Inscribir y cobrar lo dice antes de llevarla a la caja`() {
        abrir(noAlcanza)
        inscribirYCobrar()
        seLee("Ana G. ya tiene su lugar")
        seLee("A su paquete «8 clases» le queda 1 clase y son 2 lugares.")
        noFueACobrar()
        compose.onNodeWithText("Cobrar").tocar()
        assertEquals("r1", porCobrar.consume()?.reservationId)
        assertEquals(1, idasACobrar)
    }

    @Test fun `pidieron usar su paquete y no tiene - se dice antes de cobrar`() {
        abrir {
            if (pedidas.size == 1) Result.failure(YaSeConto("¿Fue por esta clase?", aMano = true))
            else Result.success(ClassSessionAttendee(id = "r2", packageUse = sinPaquete))
        }
        inscribirYCobrar()
        compose.onNodeWithText("No, usar su paquete").tocar()
        seLee("No tiene un paquete vigente para esta clase.")
        noFueACobrar()
    }

    @Test fun `mientras inscribe no se puede salir de la clase`() {
        val llega = CompletableDeferred<Unit>()
        abrir { llega.await(); Result.success(ClassSessionAttendee(id = "r1", packageUse = usado)) }
        soloInscribir()
        compose.onNodeWithContentDescription("Cerrar").assertIsNotEnabled()
        assertTrue(atras.hasEnabledCallbacks())
        assertTrue("ni por las pestañas, ni la misma de «Calendario»", PantallaDelPos.guardandoAlta.value)
        llega.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Cerrar").assertIsEnabled()
        assertFalse(atras.hasEnabledCallbacks())
        assertFalse(PantallaDelPos.guardandoAlta.value)
        seLee("Se usó 1 clase de «8 clases»: le quedan 4.")
    }

    /** `navigateToTab` no navega mientras algo se guarda: si «Cobrar» llega con la marca puesta, la clase se queda sin abrir la caja. */
    @Test fun `al ir a cobrar las pestanas ya estan libres`() {
        val llega = CompletableDeferred<Unit>()
        abrir { llega.await(); Result.success(ClassSessionAttendee(id = "r1", packageUse = sinPaquete)) }
        inscribirYCobrar()
        llega.complete(Unit)
        compose.waitForIdle()
        assertEquals(1, idasACobrar)
        assertFalse(pestanasTrabadasAlIrACobrar)
    }

    /** El primer intento contesta la pregunta; el que sigue, que se usó su paquete. */
    private fun abrirCon(pregunta: YaSeConto) = abrir {
        if (pedidas.size == 1) Result.failure(pregunta) else Result.success(ClassSessionAttendee(id = "r2", packageUse = usado))
    }

    @Test fun `ya estaba en la clase - no se agrega otra vez salvo que lo pidan`() {
        abrirCon(YaSeConto("Ya tiene lugar en esta clase, con su paquete «8 clases».", aMano = false))
        inscribirYCobrar()
        seLee("Ana G. ya estaba en esta clase")
        seLee("Ya tiene lugar en esta clase, con su paquete «8 clases».")
        noFueACobrar()
        compose.onNodeWithText("Agregar otro lugar").tocar()
        assertEquals(listOf(null, true), pedidas.map { it.addAnother })
        seLee("Se usó 1 clase de «8 clases»: le quedan 4. No hay nada que cobrar.")
    }

    @Test fun `ya estaba en la clase - Entendido no manda nada`() {
        abrirCon(YaSeConto("Ya tiene lugar en esta clase.", aMano = false))
        soloInscribir()
        compose.onNodeWithText("Entendido").tocar()
        assertEquals(1, pedidas.size)
        noSeLee("Ana G. ya estaba en esta clase")
    }

    @Test fun `ya descontada a mano - Si aparta su lugar sin descontar ni cobrar`() {
        abrir { if (pedidas.size == 1) Result.failure(YaSeConto("¿Fue por esta clase?", aMano = true)) else Result.success(ClassSessionAttendee(id = "r2")) }
        inscribirYCobrar()
        compose.onNodeWithText("Sí, sólo apartar su lugar").tocar()
        assertEquals(listOf(true, null), pedidas.map { it.usePackage })
        seLee("¡Asistente agregado!")
        noFueACobrar()
    }

    @Test fun `ya descontada a mano, pero por otra clase - usa su paquete`() {
        abrirCon(YaSeConto("¿Fue por esta clase?", aMano = true))
        soloInscribir()
        compose.onNodeWithText("No, usar su paquete").tocar()
        assertEquals(true to true, pedidas.last().usePackage to pedidas.last().addAnother)
    }

    @Test fun `con Usar su paquete apagado se inscribe como antes`() {
        clase = clase.copy(acceptsPackages = true)
        abrir(null)
        compose.onNodeWithText("Usar su paquete").assertIsOn().tocar() // tocar el texto también lo apaga
        soloInscribir()
        assertEquals(null, pedidas.single().usePackage)
    }

    @Test fun `una clase gratis no se manda a cobrar`() {
        clase = clase.copy(product = clase.product!!.copy(price = JsonPrimitive("0")))
        abrir(null)
        compose.onNodeWithContentDescription("Inscribir y cobrar").assertDoesNotExist()
        soloInscribir()
        assertEquals(1, pedidas.size)
    }

    @Test fun `una clase sin paquetes no ofrece Usar su paquete`() {
        abrir(null)
        noSeLee("Usar su paquete")
    }

    /** SAMSUNG acostada, 24-dic: con el teclado abierto quedan ~320 dp y el buscador se escribía a ciegas. */
    @Config(qualifiers = "w1280dp-h360dp")
    @Test fun `con poca altura la hoja se desliza hasta el buscador y la ultima de la lista`() {
        clientas = (1..8).map { Customer(id = "c$it", firstName = "Ana", lastName = "$it") }
        abrir(usado)
        compose.onNodeWithText("Buscar cliente").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Solo inscribir")[7].performScrollTo().assertIsDisplayed()
    }

    @Test fun `el mismo aviso se lee otra vez con la siguiente alumna`() {
        abrir(sinPaquete)
        repeat(2) {
            if (it > 0) abrirHoja()
            soloInscribir()
            seLee("No tiene un paquete vigente para esta clase.")
            compose.onNodeWithText("Ahora no").tocar()
        }
        assertEquals(2, pedidas.size)
    }

    @Test fun `sin confirmar, lo dice y no ofrece cobrar`() {
        abrir { Result.failure(InscripcionSinConfirmar()) }
        inscribirYCobrar()
        seLee("No se pudo confirmar")
        noSeLee("Cobrar")
        compose.onNodeWithText("Ahora no").tocar()
        assertEquals(1, pedidas.size)
        noFueACobrar()
    }

    @Test fun `sin confirmar, Intentar otra vez repite lo mismo aunque ese lugar fuera el último`() {
        abrir {
            if (pedidas.size > 1) Result.success(ClassSessionAttendee(id = "r1", packageUse = usado))
            else { clase = clase.copy(enrolled = 10); Result.failure(InscripcionSinConfirmar()) }
        }
        inscribirYCobrar()
        compose.onNodeWithText("Intentar otra vez").tocar()
        assertEquals(pedidas[0], pedidas[1])
        seLee("Se usó 1 clase de «8 clases»: le quedan 4. No hay nada que cobrar.")
        noFueACobrar()
    }

    /** Opus, 24-dic: repetir sin red cerraba la ventana con «Sin conexión, intenta de nuevo», como si la primera tampoco hubiera salido. */
    @Test fun `sin confirmar, repetir sin red deja la misma ventana, y al volver se sabe`() {
        abrir { Result.failure(if (pedidas.size == 1) InscripcionSinConfirmar() else ClassSessionRepository.OfflineRequiredException()) }
        inscribirYCobrar()
        repeat(2) {
            compose.onNodeWithText("Intentar otra vez").tocar()
            seLee("No se pudo confirmar")
            seLee("Sin conexión. No se sabe si quedó en la clase. Inténtalo otra vez cuando vuelva el internet: no se inscribe ni se descuenta dos veces.")
            noSeLee("Sin conexión, intenta de nuevo")
        }
        contesta = { Result.success(ClassSessionAttendee(id = "r1", packageUse = usado)) }
        compose.onNodeWithText("Intentar otra vez").tocar()
        assertEquals(1, pedidas.toSet().size)
        seLee("Se usó 1 clase de «8 clases»: le quedan 4. No hay nada que cobrar.")
        noFueACobrar()
    }

    @Test fun `sin red desde el principio no salió nada y se dice como siempre`() {
        abrir { Result.failure(ClassSessionRepository.OfflineRequiredException()) }
        soloInscribir()
        noSeLee("No se pudo confirmar")
        seLee("Sin conexión, intenta de nuevo")
    }

    /** QA en la tablet (24-dic): con la red lenta, tras el toque la pantalla no decía nada y un segundo toque se perdía callado. */
    @Test fun `mientras inscribe, la hoja se cierra y no se puede tocar otra vez`() {
        for (toque in listOf(::soloInscribir, ::inscribirYCobrar)) {
            val llega = CompletableDeferred<Unit>()
            if (pedidas.isEmpty()) abrir { llega.await(); Result.success(ClassSessionAttendee(id = "r1", packageUse = usado)) }
            else { contesta = { llega.await(); Result.success(ClassSessionAttendee(id = "r1", packageUse = usado)) }; abrirHoja() }
            toque()
            compose.onNodeWithContentDescription("Solo inscribir").assertDoesNotExist()
            noSeLee("Agregar asistente") // gira, apagado
            llega.complete(Unit)
            compose.waitForIdle()
            compose.onNodeWithText("Agregar asistente").assertIsEnabled()
        }
        assertEquals(2, pedidas.size)
    }

    // hz:2c557f40:D1: la venta de la clase salía sin ella: sin sus sellos, sus puntos ni su descuento.

    @Test fun `Inscribir y cobrar lleva a la caja la clase con su clienta y su descuento`() {
        abrir(sinPaquete)
        inscribirYCobrar()
        assertEquals(ana, porCobrar.consume()?.clienta)
    }

    @Test fun `Cobrar de la ventana tambien la lleva`() {
        abrir(sinPaquete)
        soloInscribir()
        compose.onNodeWithText("Cobrar").tocar()
        assertEquals(ana, porCobrar.consume()?.clienta)
    }

    @Test fun `repetir la peticion o agregar otro lugar no la pierde`() {
        for ((falla, boton) in listOf(
            InscripcionSinConfirmar() to "Intentar otra vez",
            YaSeConto("Ya tiene lugar en esta clase.", aMano = false) to "Agregar otro lugar",
        )) {
            val antes = pedidas.size
            val respuesta: suspend () -> Result<ClassSessionAttendee> = {
                if (pedidas.size == antes + 1) Result.failure(falla) else Result.success(ClassSessionAttendee(id = "r1"))
            }
            if (antes == 0) abrir(respuesta = respuesta) else { contesta = respuesta; abrirHoja() }
            inscribirYCobrar()
            compose.onNodeWithText(boton).tocar()
            assertEquals(boton, ana, porCobrar.consume()?.clienta)
        }
    }

    @Test fun `una invitada sin ficha llega a la caja sin clienta, como siempre`() {
        abrir(null)
        compose.onNodeWithText("Invitado").tocar()
        compose.onNodeWithText("Nombre*").performTextInput("Ana Gómez")
        compose.waitForIdle()
        compose.onNodeWithText("Inscribir y cobrar").tocar()
        val clase = porCobrar.consume()!!
        assertEquals("Ana Gómez", clase.persona)
        assertNull(clase.clienta)
    }

    @Test fun `sin confirmar, vuelve a leer la lista por si sí quedó`() {
        abrir { Result.failure(InscripcionSinConfirmar()) }
        val antes = lecturas
        soloInscribir()
        assertEquals(antes + 1, lecturas)
    }

    // hz:0e9fdf20:D22: quien pica con la red lenta no aprieta lo que sale debajo del dedo: apartaba otro lugar y descontaba otra clase.

    @Test fun `P1 la ventana recien salida no toma los toques que ya venian`() {
        for ((pregunta, boton) in listOf(
            YaSeConto("Ya tiene lugar en esta clase.", aMano = false) to "Agregar otro lugar",
            YaSeConto("¿Fue por esta clase?", aMano = true) to "No, usar su paquete",
        )) {
            val antes = pedidas.size
            val respuesta: suspend () -> Result<ClassSessionAttendee> = {
                if (pedidas.size == antes + 1) Result.failure(pregunta) else Result.success(ClassSessionAttendee(id = "r2"))
            }
            if (antes == 0) abrir(respuesta = respuesta) else { contesta = respuesta; abrirHoja() }
            soloInscribir()
            repeat(12) {
                compose.onNodeWithText(boton).performClick()
                compose.mainClock.advanceTimeBy(350)
            }
            assertEquals(boton, antes + 1, pedidas.size)

            conCalma()
            compose.onNodeWithText(boton).performClick()
            compose.waitForIdle()
            assertEquals(boton, true, pedidas.last().addAnother)
            assertEquals(boton, antes + 2, pedidas.size)
        }
    }

    /** En un teléfono, el «+» de la tercera queda debajo de «Agregar otro lugar»; en una tableta, justo afuera de la ventana. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 en un telefono, picar el mas no aparta otro lugar`() = picarElMasDeLaTercera()
    @Test fun `P1 en una tableta, picar el mas no cierra la ventana sin leerse`() = picarElMasDeLaTercera()

    private fun picarElMasDeLaTercera() {
        clientas = (1..8).map { ana.copy(id = "c$it", firstName = "Ana$it") }
        clase = clase.copy(acceptsPackages = true)
        abrirCon(YaSeConto("Ya tiene lugar en esta clase, con su paquete «8 clases».", aMano = false))
        val mas = compose.onAllNodesWithContentDescription("Solo inscribir")[2]
        val dedo = mas.fetchSemanticsNode().boundsInWindow.center
        mas.tocar()
        repeat(12) {
            compose.onNode(isDialog()).performTouchInput { click(dedo) }
            compose.mainClock.advanceTimeBy(350)
        }
        compose.waitForIdle()
        assertEquals(1, pedidas.size)
        seLee("Ana3 G. ya estaba en esta clase")
    }

    private fun yaEstaba() {
        abrirCon(YaSeConto("Ya tiene lugar en esta clase, con su paquete «8 clases».", aMano = false))
        soloInscribir()
    }
    private fun centroDe(texto: String) = compose.onNodeWithText(texto).fetchSemanticsNode().boundsInWindow.center

    /** El dedo se quedó puesto desde que el botón estaba en gris: soltarlo ya encendido no aparta otro lugar. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 soltar un dedo que empezo en gris no aparta otro lugar`() {
        yaEstaba()
        val otro = centroDe("Agregar otro lugar")
        compose.onNode(isDialog()).performTouchInput { down(otro) }
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNode(isDialog()).performTouchInput { up() }
        compose.mainClock.advanceTimeBy(200)
        compose.onNode(isDialog()).performTouchInput { click(otro) } // el segundo empieza al soltar
        compose.waitForIdle()
        assertEquals(1, pedidas.size)
        conCalma()
        compose.onNode(isDialog()).performTouchInput { click(otro) } // con calma, sí
        compose.waitForIdle()
        assertEquals(2, pedidas.size)
    }

    /** Los toques de la ráfaga que caen junto al botón, en el margen de la tarjeta o afuera, también cuentan. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 una rafaga junto al boton que acaba en el no aparta otro lugar`() {
        yaEstaba()
        val otro = compose.onNodeWithText("Agregar otro lugar").fetchSemanticsNode().boundsInWindow
        for (junto in listOf(Offset(otro.right + 8f, otro.center.y), Offset(otro.center.x, otro.bottom + 120f))) {
            repeat(6) {
                compose.onNode(isDialog()).performTouchInput { click(junto) }
                compose.mainClock.advanceTimeBy(300)
            }
            compose.onNode(isDialog()).performTouchInput { click(otro.center) }
            compose.waitForIdle()
            assertEquals(1, pedidas.size)
        }
    }

    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 la equis tampoco toma los toques que ya venian`() {
        yaEstaba()
        val equis = compose.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).fetchSemanticsNode().boundsInWindow.center
        repeat(5) {
            compose.onNode(isDialog()).performTouchInput { click(equis) }
            compose.mainClock.advanceTimeBy(350)
        }
        seLee("Ana G. ya estaba en esta clase")
        conCalma()
        compose.onNode(isDialog()).performTouchInput { click(equis) }
        compose.waitForIdle()
        noSeLee("Ana G. ya estaba en esta clase")
    }

    /** Decide la hora del toque, no lo que se alcanzó a pintar: uno que cae justo al vencer el segundo también lo renueva. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 un toque al filo del segundo lo renueva aunque no se haya pintado`() {
        yaEstaba()
        val otro = centroDe("Agregar otro lugar")
        compose.onNode(isDialog()).performTouchInput { click(otro) }
        compose.mainClock.autoAdvance = false
        repeat(3) {
            compose.mainClock.advanceTimeBy(970)
            compose.onNode(isDialog()).performTouchInput { click(otro) }
            compose.mainClock.advanceTimeBy(60) // aquí vencía el segundo de antes
            compose.onNode(isDialog()).performTouchInput { click(otro) }
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(1, pedidas.size)
    }

    /** Con un dedo apoyado, el otro toca «Intentar otra vez» y el aviso cambia: lo que sigue picando no cierra el nuevo sin leerse. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 con otro dedo apoyado, el aviso que cambia tampoco toma los toques de antes`() {
        abrir { Result.failure(if (pedidas.size == 1) InscripcionSinConfirmar() else ClassSessionRepository.OfflineRequiredException()) }
        soloInscribir()
        conCalma()
        val apoyado = centroDe("No se pudo confirmar")
        val otraVez = centroDe("Intentar otra vez")
        compose.onNode(isDialog()).performTouchInput { down(0, apoyado); down(1, otraVez); up(1) }
        compose.waitForIdle()
        assertEquals(2, pedidas.size)
        compose.onNodeWithText("Sin conexión. No se sabe", substring = true).assertExists()
        val ahoraNo = centroDe("Ahora no")
        repeat(6) {
            compose.onNode(isDialog()).performTouchInput { down(1, ahoraNo); up(1) }
            compose.mainClock.advanceTimeBy(300)
        }
        compose.onNodeWithText("Sin conexión. No se sabe", substring = true).assertExists()
        compose.onNode(isDialog()).performTouchInput { up(0) }
        conCalma()
        compose.onNode(isDialog()).performTouchInput { click(ahoraNo) }
        compose.waitForIdle()
        noSeLee("No se pudo confirmar")
    }

    /** El dedo que ya estaba en la lista cuando salió la ventana no le llega a ella: el segundo empieza al levantarlo. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 un dedo apoyado desde antes tambien cuenta`() {
        val llega = CompletableDeferred<Unit>()
        abrir { if (pedidas.size == 1) { llega.await(); Result.failure(YaSeConto("Ya tiene lugar en esta clase.", aMano = false)) } else Result.success(ClassSessionAttendee(id = "r2")) }
        soloInscribir()
        val lista = compose.onAllNodes(isRoot()).onFirst()
        lista.performTouchInput { down(center) }
        llega.complete(Unit)
        conCalma()
        conCalma()
        lista.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(200)
        compose.onNodeWithText("Agregar otro lugar").performClick()
        compose.waitForIdle()
        assertEquals(1, pedidas.size)
        conCalma()
        compose.onNodeWithText("Agregar otro lugar").performClick()
        compose.waitForIdle()
        assertEquals(2, pedidas.size)
    }

    /** Si Android cancela el toque (la palma, otro lápiz), Compose lo suelta con la hora en que bajó: el segundo cuenta desde que se supo. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 un toque que Android cancela tambien renueva el segundo`() {
        yaEstaba()
        val equis = compose.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).fetchSemanticsNode().boundsInWindow.center
        compose.onNode(isDialog()).performTouchInput { down(equis) }
        compose.mainClock.advanceTimeBy(1_400)
        ShadowSystemClock.advanceBy(Duration.ofMillis(compose.mainClock.currentTime - SystemClock.uptimeMillis()))
        compose.onNode(isDialog()).performTouchInput { cancel() }
        compose.mainClock.advanceTimeBy(100)
        compose.onNode(isDialog()).performTouchInput { click(equis) }
        compose.waitForIdle()
        seLee("Agregar otro lugar")
        conCalma()
        compose.onNode(isDialog()).performTouchInput { click(equis) }
        compose.waitForIdle()
        noSeLee("Agregar otro lugar")
    }

    /** Entre que llega la respuesta y sale la ventana, la lista ya respondía: un toque abría «Quitar» de otra clienta. */
    @Test fun `P1 con el aviso puesto, el bote de otra clienta no abre nada`() {
        clase = clase.copy(reservations = listOf(ClassSessionAttendee(id = "r9", guestName = "Eva Ruiz")))
        yaEstaba()
        val bote = compose.onNodeWithContentDescription("Eliminar")
        bote.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        noSeLee("¿Quitar a Eva Ruiz de la clase?")
        conCalma()
        compose.onNodeWithText("Entendido").performClick()
        compose.waitForIdle()
        bote.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        seLee("¿Quitar a Eva Ruiz de la clase?")
    }

    /** Un dedo en la lista y el otro en la ventana: levantar el de la ventana no empieza el segundo mientras el de antes siga puesto. */
    @Test @Config(qualifiers = "w411dp-h891dp") fun `P1 con el dedo de antes puesto, tocar con el otro no adelanta el segundo`() {
        val llega = CompletableDeferred<Unit>()
        abrir { if (pedidas.size == 1) { llega.await(); Result.failure(YaSeConto("Ya tiene lugar en esta clase.", aMano = false)) } else Result.success(ClassSessionAttendee(id = "r2")) }
        soloInscribir()
        val lista = compose.onAllNodes(isRoot()).onFirst()
        lista.performTouchInput { down(center) }
        llega.complete(Unit)
        compose.waitForIdle()
        compose.onNodeWithText("Agregar otro lugar").performClick()
        conCalma()
        lista.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithText("Agregar otro lugar").performClick()
        compose.waitForIdle()
        assertEquals(1, pedidas.size)
        conCalma()
        compose.onNodeWithText("Agregar otro lugar").performClick()
        compose.waitForIdle()
        assertEquals(2, pedidas.size)
    }

    /** «Sí llegó» de otra persona vuelve a descontarle su clase: ni se abre mientras se inscribe, ni la confirma una ráfaga. */
    @Test fun `P1 una rafaga no corrige la llegada de otra clienta`() {
        clase = clase.copy(noShows = listOf(ClassSessionAttendee(id = "r9", guestName = "Eva Ruiz", status = ReservationStatus.NO_SHOW)))
        coEvery { reservas.previewUndoNoShow("r9", any()) } returns Result.success(UndoNoShowPlan(creditToReconsume = 1))
        coEvery { reservas.undoNoShow("r9", any(), any()) } coAnswers { awaitCancellation() }
        val llega = CompletableDeferred<Unit>()
        abrir { llega.await(); Result.failure(YaSeConto("Ya tiene lugar en esta clase.", aMano = false)) }
        soloInscribir()
        fun siLlego() {
            compose.onNodeWithText(UndoNoShowTexts.BUTTON).performSemanticsAction(SemanticsActions.OnClick)
            compose.waitForIdle()
        }
        siLlego()
        llega.complete(Unit)
        compose.waitForIdle()
        siLlego()
        coVerify(exactly = 0) { reservas.previewUndoNoShow(any(), any()) }
        conCalma()
        compose.onNodeWithText("Entendido").performClick()
        compose.waitForIdle()

        siLlego()
        repeat(6) {
            compose.onNodeWithText("Sí, llegó").performClick()
            compose.mainClock.advanceTimeBy(300)
        }
        coVerify(exactly = 0) { reservas.undoNoShow(any(), any(), any()) }
        conCalma()
        compose.onNodeWithText("Sí, llegó").performClick()
        compose.waitForIdle()
        coVerify(exactly = 1) { reservas.undoNoShow("r9", any(), any()) }
    }

    /** Al revés que la de arriba: «Sí llegó» empezó primero y su respuesta llega cuando ya inscriben a otra. */
    @Test fun `P1 mientras se revisa Si llego no se abre otra pregunta, y al cerrarla si`() {
        clase = clase.copy(
            reservations = listOf(ClassSessionAttendee(id = "r8", guestName = "Luz Paz")),
            noShows = listOf(ClassSessionAttendee(id = "r9", guestName = "Eva Ruiz", status = ReservationStatus.NO_SHOW)),
        )
        val revisa = CompletableDeferred<Unit>()
        coEvery { reservas.previewUndoNoShow("r9", any()) } coAnswers { revisa.await(); Result.success(UndoNoShowPlan(creditToReconsume = 1)) }
        abrir(hoja = false) { awaitCancellation() }
        // Los tres toques antes de que la pantalla se pinte otra vez, como en una ráfaga.
        val agregar = compose.onNodeWithText("Agregar asistente").alTocar()
        val bote = compose.onNodeWithContentDescription("Eliminar").alTocar()
        val siLlego = compose.onNodeWithText(UndoNoShowTexts.BUTTON).alTocar()
        compose.runOnUiThread { siLlego(); agregar(); bote() }
        compose.waitForIdle()
        noSeLee("Buscar cliente")
        noSeLee("¿Quitar a Luz Paz de la clase?")
        revisa.complete(Unit)
        compose.waitForIdle()
        seLee("Sí, llegó")
        compose.runOnUiThread { agregar(); bote() }
        compose.waitForIdle()
        noSeLee("Buscar cliente")
        noSeLee("¿Quitar a Luz Paz de la clase?")
        conCalma()
        compose.onNode(hasContentDescription("Cerrar") and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
        abrirHoja()
        seLee("Buscar cliente")
    }

    @Test fun `P1 con la hoja de agregar ya pedida, Si llego no empieza`() {
        clase = clase.copy(noShows = listOf(ClassSessionAttendee(id = "r9", guestName = "Eva Ruiz", status = ReservationStatus.NO_SHOW)))
        coEvery { reservas.previewUndoNoShow("r9", any()) } returns Result.success(UndoNoShowPlan(creditToReconsume = 1))
        abrir(hoja = false) { awaitCancellation() }
        val agregar = compose.onNodeWithText("Agregar asistente").alTocar()
        val siLlego = compose.onNodeWithText(UndoNoShowTexts.BUTTON).alTocar()
        compose.runOnUiThread { agregar(); siLlego() }
        conCalma()
        seLee("Buscar cliente")
        coVerify(exactly = 0) { reservas.previewUndoNoShow(any(), any()) }
    }

    // hz:01434b10:D2: la hoja y «Editar» salían debajo del dedo que seguía picando: apagaba «Usar su paquete», subía «Lugares» o guardaba.

    private var ediciones = 0
    private fun rafaga(donde: Offset, veces: Int = 7) = repeat(veces) {
        compose.onAllNodes(isRoot()).onFirst().performTouchInput { click(donde) }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        noSeLee("Buscar cliente")
        assertEquals(0, ediciones)
    }
    private fun abrirClase() {
        clase = clase.copy(acceptsPackages = true, reservations = listOf(ClassSessionAttendee(id = "r8", guestName = "Luz Paz")))
        abrir(hoja = false) { Result.success(ClassSessionAttendee(id = "r1")) }
    }

    @Test fun `P1 picar Agregar asistente abre una hoja, sin toques encima y con el paquete prendido`() {
        abrirClase()
        rafaga(centroDe("Agregar asistente"))
        conCalma()
        conCalma()
        compose.onNodeWithText("Usar su paquete").assertIsOn()
        soloInscribir()
        assertEquals(1 to true, pedidas.single().let { it.partySize to it.usePackage })
        conCalma()
        noSeLee("Buscar cliente") // y no quedó otra detrás
    }

    @Test fun `P1 picar Editar abre una sola vez, cuando dejan de picar`() {
        abrirClase()
        rafaga(centroDe("Editar"))
        conCalma()
        conCalma()
        assertEquals(1, ediciones)
    }

    @Test fun `un toque solo abre, y mientras tanto se ve que se registro`() {
        abrirClase()
        compose.onAllNodes(isRoot()).onFirst().performTouchInput { click(centroDe("Agregar asistente")) }
        compose.waitForIdle()
        noSeLee("Agregar asistente") // gira, apagado
        compose.onNodeWithText("Editar").assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        seLee("Buscar cliente")
    }

    /** Un dedo que baja mientras espera es parte de la ráfaga aunque se quede puesto: abre cuando se levanta. */
    @Test fun `P1 con el dedo sostenido no abre hasta que se levanta`() {
        abrirClase()
        val pantalla = compose.onAllNodes(isRoot()).onFirst()
        val boton = centroDe("Agregar asistente")
        pantalla.performTouchInput { click(boton) }
        compose.mainClock.advanceTimeBy(200)
        pantalla.performTouchInput { down(boton) }
        conCalma()
        conCalma()
        noSeLee("Buscar cliente")
        pantalla.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        noSeLee("Buscar cliente")
        conCalma()
        seLee("Buscar cliente")
    }

    /** El pulgar con que se detiene la tableta, o la mano que ya venía deslizando la lista: sin esto se quedaba girando hasta soltarla. */
    @Test fun `P1 el dedo que ya estaba apoyado, aunque se mueva, no la deja esperando`() {
        abrirClase()
        val pantalla = compose.onAllNodes(isRoot()).onFirst()
        val boton = centroDe("Agregar asistente")
        pantalla.performTouchInput { down(0, Offset(5f, bottom - 5f)); down(1, boton); up(1) }
        repeat(6) {
            pantalla.performTouchInput { moveBy(0, Offset(0f, -20f)) }
            compose.mainClock.advanceTimeBy(100)
        }
        compose.waitForIdle()
        seLee("Buscar cliente")
    }

    @Test fun `P1 con la apertura en camino no se abre otra pregunta, y al reves`() {
        clase = clase.copy(noShows = listOf(ClassSessionAttendee(id = "r9", guestName = "Eva Ruiz", status = ReservationStatus.NO_SHOW)))
        coEvery { reservas.previewUndoNoShow("r9", any()) } returns Result.success(UndoNoShowPlan(creditToReconsume = 1))
        abrirClase()
        val editar = compose.onNodeWithText("Editar").alTocar()
        val agregar = compose.onNodeWithText("Agregar asistente").alTocar()
        val bote = compose.onNodeWithContentDescription("Eliminar").alTocar()
        val siLlego = compose.onNodeWithText(UndoNoShowTexts.BUTTON).alTocar()
        compose.runOnUiThread { editar(); agregar(); bote(); siLlego() }
        conCalma()
        assertEquals(1, ediciones)
        noSeLee("Buscar cliente")
        noSeLee("¿Quitar a Luz Paz de la clase?")
        coVerify(exactly = 0) { reservas.previewUndoNoShow(any(), any()) }

        compose.runOnUiThread { bote(); editar(); agregar() }
        conCalma()
        seLee("¿Quitar a Luz Paz de la clase?")
        assertEquals(1, ediciones)
        noSeLee("Buscar cliente")
    }

    @Test fun `P1 si cambian a Detalles o la clase se cancela mientras espera, no se abre nada`() {
        abrirClase()
        compose.onNodeWithText("Agregar asistente").tocar()
        compose.onNodeWithText("Detalles").tocar()
        conCalma()
        noSeLee("Buscar cliente")

        compose.onNodeWithText("Asistentes (0/10)").tocar()
        compose.onNodeWithText("Agregar asistente").tocar()
        clase = clase.copy(status = ClassSessionStatus.CANCELLED)
        compose.runOnUiThread { modelo.refresh() }
        conCalma()
        noSeLee("Buscar cliente")
    }

    /** Codex r1 #3: el SERVIDOR contesta «cancelada» en el último cuadro de la espera, y la pantalla todavía no lo pinta. */
    @Test fun `P1 cancelada justo antes de abrir, no se abre`() {
        abrirClase()
        compose.mainClock.autoAdvance = false
        val editar = compose.onNodeWithText("Editar").alTocar()
        fun pideEditar() { compose.runOnUiThread { editar() }; compose.waitForIdle() }
        pideEditar()
        var cuadros = 0
        while (ediciones == 0 && cuadros < 100) { compose.mainClock.advanceTimeByFrame(); cuadros++ }
        assertEquals(1, ediciones)
        repeat(3) { compose.mainClock.advanceTimeByFrame() }

        pideEditar()
        repeat(cuadros - 1) { compose.mainClock.advanceTimeByFrame() }
        assertEquals("todavía espera", 1, ediciones)
        clase = clase.copy(status = ClassSessionStatus.CANCELLED)
        compose.runOnUiThread { modelo.refresh() }
        assertEquals(ClassSessionStatus.CANCELLED, modelo.session.value?.status)
        repeat(20) { compose.mainClock.advanceTimeByFrame() }
        assertEquals(1, ediciones)
    }

    /** Con la navegación de verdad: al salir, la pantalla se sigue pintando ~700 ms mientras se desvanece, y ahí se cumplía la espera. */
    @Test fun `P1 salir antes no abre nada`() {
        clase = clase.copy(acceptsPackages = true)
        contesta = { awaitCancellation() }
        lateinit var nav: NavHostController
        val buscador = CustomersViewModel(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        modelo = modelo()
        compose.setContent {
            nav = rememberNavController()
            atras = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            AvoqadoTheme {
                NavHost(nav, "calendario") {
                    composable("calendario") { Text("Calendario") }
                    composable("clase") { ClassSessionDetailScreen({ nav.popBackStack() }, { ediciones++ }, null, modelo, buscador) }
                }
            }
        }
        for (boton in listOf("Editar", "Agregar asistente")) for (sale in listOf("equis", "atras", "pestana")) {
            compose.runOnUiThread { nav.navigate("clase") }
            conCalma()
            compose.onNodeWithText("Asistentes (0/10)").tocar()
            compose.onNodeWithText(boton).tocar()
            if (sale == "equis") compose.onNodeWithContentDescription("Cerrar").tocar()
            else compose.runOnUiThread { if (sale == "atras") atras.onBackPressed() else nav.navigate("calendario") { popUpTo("calendario") { inclusive = true; saveState = true } } }
            repeat(3) {
                compose.mainClock.advanceTimeBy(300)
                noSeLee("Buscar cliente")
            }
            conCalma()
            seLee("Calendario")
            noSeLee("Buscar cliente")
            assertEquals("$boton, $sale", 0, ediciones)
        }
    }

    private fun SemanticsNodeInteraction.alTocar(): () -> Boolean = fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
}
