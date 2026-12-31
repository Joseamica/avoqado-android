package com.avoqado.pos.auth.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.lan.RachaSinAcuse
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.InventoryCountSyncCoordinator
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.settings.domain.VenueSwitchState
import com.avoqado.pos.tables.data.TableSyncCoordinator
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppStateVenueRecoveryTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @After
    fun soltarElCobroAbierto() {
        PaymentOverlayState.setPaying(false)
        PaymentOverlayState.avisoSiSeCierraLaSesion = null
    }

    @Test
    fun `repairs the persisted venue token before starting offline replay`() {
        val events = mutableListOf<String>()

        createAppState(
            repairResult = true,
            onRepair = { events += "repair" },
            onPaymentStart = { events += "payments" },
            onInventoryStart = { events += "inventory" },
            onOutboxStart = { events += "outbox" },
        )

        assertEquals(listOf("repair", "inventory", "payments", "outbox"), events.take(4))
    }

    @Test
    fun `still starts offline services when venue token repair cannot reach the server`() {
        val events = mutableListOf<String>()

        createAppState(
            repairResult = false,
            onRepair = { events += "repair-failed" },
            onPaymentStart = { events += "payments" },
            onInventoryStart = { events += "inventory" },
            onOutboxStart = { events += "outbox" },
        )

        assertEquals(listOf("repair-failed", "inventory", "payments", "outbox"), events.take(4))
    }

    @Test
    fun `startup refresh completes without leaking an initialization exception`() = runTest {
        val appState = createAppState(
            repairResult = true,
            onRepair = {},
            onPaymentStart = {},
            onInventoryStart = {},
            onOutboxStart = {},
        )

        advanceUntilIdle()

        assertEquals(false, appState.visibleTabs.value.isEmpty())
    }

    // ── hz:0cf0dda9:D4: «Activar reservas» desde Mostrador cambia el modo, y cambiar de modo rearma toda la navegación
    //    (AvoqadoNavGraph, key(contentKey)) ANTES de que la pantalla alcance a llamar refreshTabs(). Las pestañas que se
    //    calculan con ese cambio de modo tienen que traer ya el Calendario (WINDOWS, 5-nov: no salía y caía en Cobrar). ──

    @Test
    fun `P2 D4 al prender reservas desde Mostrador el cambio de modo ya trae el Calendario sin refreshTabs`() = runTest {
        val modo = MutableStateFlow(PosMode.RETAIL)
        var reservasPrendidas = false
        val plan = mockk<PlanManager>(relaxed = true) { every { hasFeature("RESERVATIONS") } returns true }
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, modo = modo, planManager = plan,
            configurarSesion = { every { reservationsEnabled } answers { reservasPrendidas } },
        )
        runCurrent()
        assertTrue(com.avoqado.pos.navigation.MainTab.CALENDAR !in appState.visibleTabs.value)

        // Lo que hace ActivateReservationsViewModel.activate(): guarda el interruptor y pasa el aparato a «Citas».
        reservasPrendidas = true
        modo.value = PosMode.RESERVATIONS
        runCurrent()

        assertTrue(
            "con el modo nuevo las pestañas deben traer el Calendario: ${appState.visibleTabs.value}",
            com.avoqado.pos.navigation.MainTab.CALENDAR in appState.visibleTabs.value,
        )
    }

    // ── D8: los carritos guardados siguen a la sucursal de la sesión al entrar y al salir, no sólo al cambiar ──

    @Test
    fun `D8 entrar y salir les avisan a los carritos guardados`() = runTest {
        val carritos = mockk<com.avoqado.pos.pos.data.SavedCartsRepository>(relaxed = true)
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, savedCartsRepository = carritos)
        advanceUntilIdle()
        clearMocks(carritos, answers = false)

        appState.onLoginSuccess()
        verify(atLeast = 1) { carritos.alCambiarLaSesion() }
        clearMocks(carritos, answers = false)

        appState.onLogout()
        advanceUntilIdle()
        verify(atLeast = 1) { carritos.alCambiarLaSesion() }
    }

    // ── La marca del negocio en la pantalla del cliente sigue a la sesión (QA F2-1) ──

    @Test
    fun `iniciar sesion pone la marca del negocio en la pantalla del cliente sin pasar por onResume`() = runTest {
        val pantalla = com.avoqado.pos.customerdisplay.CustomerDisplayState()
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, configurarSesion = {
            every { venueDisplayName } returns "Taquería Lupe"
            every { venueLogo } returns "https://storage.googleapis.com/b/lupe.png"
        })
        appState.customerDisplayState = pantalla
        advanceUntilIdle()

        appState.onLoginSuccess()

        assertEquals("Taquería Lupe", pantalla.venueName.value)
        assertEquals("https://storage.googleapis.com/b/lupe.png", pantalla.venueLogoUrl.value)
    }

    @Test
    fun `cerrar sesion deja la pantalla del cliente sin la marca del negocio`() = runTest {
        var conSesion = true
        val pantalla = com.avoqado.pos.customerdisplay.CustomerDisplayState()
            .apply { setVenueBranding("Taquería Lupe", "https://storage.googleapis.com/b/lupe.png") }
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, configurarSesion = {
            every { venueDisplayName } answers { if (conSesion) "Taquería Lupe" else null }
            every { venueLogo } answers { if (conSesion) "https://storage.googleapis.com/b/lupe.png" else null }
            every { clearSession() } answers { conSesion = false }
        })
        appState.customerDisplayState = pantalla
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        assertEquals(null, pantalla.venueName.value)
        assertEquals(null, pantalla.venueLogoUrl.value)
    }

    // ── hz:427d8cf9:D4: «Cerrar sesión» soltaba sin avisar la venta con una parte ya cobrada, y quedaba debiendo ──

    @Test
    fun `con una parte ya cobrada cerrar sesion no suelta la venta y dice por que`() = runTest {
        val pasos = mutableListOf<String>()
        val appState = createAppState(true, {}, {}, {}, onInventoryStop = { pasos += "cerró" }, onOutboxStart = {})
        advanceUntilIdle()
        val aviso = com.avoqado.pos.pos.presentation.cart.VENTA_A_MEDIAS_NO_SE_GUARDA
        appState.anotarCarritoDeCobrar(Any(), { null }, { aviso })

        appState.onLogout()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), pasos)
        assertTrue(appState.isLoggedIn.value)
        assertEquals(aviso, appState.sessionGuardMessage.value)
        assertEquals("Venta a medias", appState.tituloDelAviso(aviso))

        appState.anotarCarritoDeCobrar(Any(), { null }, { null }) // la terminó de cobrar, o la vació
        appState.onLogout()
        advanceUntilIdle()
        assertEquals(listOf("cerró"), pasos)
    }

    /** «Vaciar» no deja soltar los vales con abono: si cerrar sesión tampoco, la caja se quedaba sin salida. */
    @Test
    fun `lo demas que frena Cambiar usuario no frena cerrar sesion`() = runTest {
        val pasos = mutableListOf<String>()
        val appState = createAppState(true, {}, {}, {}, onInventoryStop = { pasos += "cerró" }, onOutboxStart = {})
        advanceUntilIdle()
        appState.anotarCarritoDeCobrar(Any(), { null }, { com.avoqado.pos.payment.presentation.VALES_CON_ABONO })

        appState.onLogout()
        advanceUntilIdle()

        assertEquals(listOf("cerró"), pasos)
    }

    // hz:52819893:D4: el aviso del cambio vive en memoria mientras la app siga abierta; a quien entra después no se le pide.
    @Test
    fun `cerrar sesion olvida los cambios por entregar de las mesas`() = runTest {
        val avisos = com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa().apply {
            anotar("venue-atole", "orden-1", com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa("p-1", 1_000, 4_000, 5_000))
        }
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, avisosDeCambio = avisos)
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        assertTrue(avisos.leer("venue-atole", "orden-1").isEmpty())
    }

    @Test
    fun `logout detiene inventory sync sin bloquear por trabajo durable separado`() = runTest {
        val events = mutableListOf<String>()
        val appState = createAppState(
            repairResult = true,
            onRepair = {},
            onPaymentStart = {},
            onInventoryStart = {},
            onInventoryStop = { events += "inventory-stop" },
            onOutboxStart = {},
        )

        appState.onLogout()
        advanceUntilIdle()

        assertEquals(listOf("inventory-stop"), events)
    }

    @Test
    fun `logout detiene la sesion y el login siguiente inicia un solo replay nuevo`() = runTest {
        val events = mutableListOf<String>()
        val appState = createAppState(
            repairResult = true,
            onRepair = {},
            onPaymentStart = {},
            onInventoryStart = { events += "inventory-start" },
            onInventoryStop = { events += "inventory-stop" },
            onOutboxStart = {},
        )
        advanceUntilIdle()
        events.clear()

        appState.onLogout()
        advanceUntilIdle()
        appState.onLoginSuccess()

        assertEquals(listOf("inventory-stop", "inventory-start"), events)
    }

    @Test
    fun `reconnect refreshes paid access without rebuilding the checkout or refreshing after logout`() = runTest {
        val connected = MutableStateFlow(false)
        var refreshes = 0
        val state = createAppState(true, {}, {}, {}, onOutboxStart = {}, connected = connected,
            onSettingsRefresh = { refreshes++ })
        advanceUntilIdle()
        val initial = refreshes
        val checkoutKey = state.mainNavigation.value.contentKey
        connected.value = true
        advanceTimeBy(1100)
        runCurrent()
        assertEquals(initial + 1, refreshes)
        assertEquals(checkoutKey, state.mainNavigation.value.contentKey)
        state.onLogout()
        advanceUntilIdle()
        connected.value = false
        connected.value = true
        advanceTimeBy(1100)
        runCurrent()
        assertEquals(initial + 1, refreshes)
    }

    // ── hz:1f4cd856:D1: al entrar otra persona la pantalla se rehace aunque muera la ventana que pidió el cambio («×», otro tamaño de
    //    ventana, el candado). Si no, quien entra cobra la venta que dejó la anterior y sale a nombre equivocado. ──

    @Test
    fun `P1 si entra otra persona la pantalla se rehace sin que nadie llame a refreshTabs`() = runTest {
        var persona = "ana"
        val generacion = MutableStateFlow(1L)
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = { every { userId } answers { persona }; every { generacionDeSesion } returns generacion },
        )
        advanceUntilIdle()
        val deAna = appState.mainNavigation.value.contentKey

        generacion.value = 2L // Ana sigue siendo quien está (p. ej. su propio PIN): su venta no se borra
        advanceUntilIdle()
        assertEquals(deAna, appState.mainNavigation.value.contentKey)

        persona = "luis"
        generacion.value = 3L
        advanceUntilIdle()
        val deLuis = appState.mainNavigation.value.contentKey
        org.junit.Assert.assertNotEquals(deAna, deLuis)

        generacion.value = 4L
        advanceUntilIdle()
        assertEquals("una sola vez por persona", deLuis, appState.mainNavigation.value.contentKey)
    }

    // ── hz:83064746:D6: «Más › Cambiar usuario» con tu PROPIO PIN rehacía la pantalla y borraba la venta que traías. ──

    @Test
    fun `D6 tu propio PIN conserva la venta y otra persona, sucursal o permisos la rehacen`() = runTest {
        var persona = "ana"
        var sucursal = "venue-1"
        var permisos = listOf("orders:create")
        var reservas = false
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = {
                every { userId } answers { persona }
                every { venueId } answers { sucursal }
                every { venuePermissions } answers { permisos }
                every { reservationsEnabled } answers { reservas }
            },
        )
        advanceUntilIdle()
        fun llave() = appState.mainNavigation.value.contentKey
        fun rehecha(porque: String, cambio: () -> Unit) {
            val antes = llave()
            cambio()
            appState.refreshTabsSiCambio()
            advanceUntilIdle()
            org.junit.Assert.assertNotEquals(porque, antes, llave())
        }

        val deAna = llave()
        appState.refreshTabsSiCambio() // Ana volvió a poner su propio PIN
        advanceUntilIdle()
        assertEquals(deAna, llave())

        rehecha("otra persona") { persona = "luis" }
        rehecha("otra sucursal") { sucursal = "venue-2" }
        rehecha("otros permisos") { permisos = listOf("orders:create", "payments:create") }
        // hz:d3f49dab:D1: el Calendario cambia sólo la barra.
        val conReservas = llave()
        reservas = true
        appState.refreshTabsSiCambio()
        advanceUntilIdle()
        assertEquals(conReservas, llave())
    }

    /** hz:d3f49dab:D1: el dueño lo pone o lo quita en el panel con la app abierta. La pantalla no se rehace: se llevaría la venta. */
    @Test
    fun `hz d3f49dab D1 el Calendario que llega de la sucursal cambia la barra y no rehace la pantalla`() = runTest {
        var prendido = false
        var avisar: (() -> Unit)? = null
        val ajustes = AjustesQueTardan()
        every { ajustes.repo.alGuardarLosAjustes = any() } answers { avisar = firstArg() }
        val appState = recienIniciada(ajustes, configurarSesion = { every { reservationsEnabled } answers { prendido } })
        ajustes.alContestar = { prendido = true; avisar!!() } // también con los ajustes que llegan al entrar
        val llave = appState.mainNavigation.value.contentKey
        val calendario = com.avoqado.pos.navigation.MainTab.CALENDAR
        org.junit.Assert.assertFalse(calendario in appState.visibleTabs.value)

        ajustes.contesta(); advanceUntilIdle()
        assertTrue(calendario in appState.visibleTabs.value)
        assertEquals(llave, appState.mainNavigation.value.contentKey)

        prendido = false; avisar!!(); advanceUntilIdle()
        org.junit.Assert.assertFalse(calendario in appState.visibleTabs.value)
        assertEquals(llave, appState.mainNavigation.value.contentKey)

        // El plan perdió Reservas con el interruptor igual: también se quita, sin reabrir la app (Codex código r1 #4).
        prendido = true; avisar!!(); advanceUntilIdle()
        assertTrue(calendario in appState.visibleTabs.value)
        ajustes.plan = null; avisar!!(); advanceUntilIdle()
        org.junit.Assert.assertFalse(calendario in appState.visibleTabs.value)
        assertEquals(llave, appState.mainNavigation.value.contentKey)
    }

    @Test
    fun `hz 45c542ef D4 las checadas que el servidor no acepto suman en por revisar, las de la sucursal abierta`() = runTest {
        var sucursal = "venue-1"
        fun fila(llave: String, de: String) = com.avoqado.pos.timeclock.data.ChecadaPendienteEntity(
            llave = llave, venueId = de, staffId = "ana", nombre = "Ana", tipo = "ENTRADA", ocurrioAt = 0, firma = "f",
        )
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = { every { venueId } answers { sucursal } },
            colaDeChecadas = com.avoqado.pos.timeclock.data.ColaDeChecadas(
                dao = mockk { every { enRevision(any()) } answers { MutableStateFlow(listOf(fila("a", "venue-1"), fila("b", "venue-1")).filter { it.venueId == firstArg<String>() }) } },
                transporte = mockk(), memoria = mockk(), red = mockk(),
            ),
        )
        advanceUntilIdle()
        assertEquals(2, appState.payLaterReviewCount.first())

        sucursal = "venue-2"
        appState.refreshTabsSiCambio()
        advanceUntilIdle()
        assertEquals(0, appState.payLaterReviewCount.first())
    }

    // ── hz:e218a244:D1: si entra OTRA persona, la venta a medias se guarda ANTES de rehacer la pantalla (que destruye el carrito). ──

    @Test
    fun `D1 otra persona guarda la venta antes de rehacer y avisa, tu propio PIN y otra sucursal no`() = runTest {
        var persona = "ana"
        var sucursal = "venue-1"
        val guardadas = mutableListOf<String>()
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = {
                every { userId } answers { persona }
                every { venueId } answers { sucursal }
            },
        )
        advanceUntilIdle()
        val aviso = "La venta de $115.00 que estaba en «Cobrar» quedó en «Carritos guardados»."
        // Lo que hace la pestaña «Cobrar» al pintarse. La llave todavía no cambia cuando se guarda: el carrito sigue vivo.
        fun anotar() = appState.anotarCarritoDeCobrar(Any(), guardar = { guardadas += "${persona}@${appState.mainNavigation.value.contentKey}"; aviso })
        anotar()
        val deAna = appState.mainNavigation.value.contentKey

        appState.refreshTabsSiCambio() // Ana pone su propio PIN
        advanceUntilIdle()
        assertEquals(emptyList<String>(), guardadas)
        assertEquals(null, appState.avisoAlCambiarDePersona.value)

        persona = "luis"
        appState.refreshTabsSiCambio()
        advanceUntilIdle()
        assertEquals(listOf("luis@$deAna"), guardadas)
        assertEquals(aviso, appState.avisoAlCambiarDePersona.value)
        org.junit.Assert.assertNotEquals(deAna, appState.mainNavigation.value.contentKey)

        // Codex r2 #2: el segundo refresco del candado (misma persona, otros permisos) no borra el aviso que no ha visto.
        appState.refreshTabs()
        advanceUntilIdle()
        assertEquals(aviso, appState.avisoAlCambiarDePersona.value)

        // Codex r1 #1: el carrito anotado era el de la pantalla que se fue; si la nueva no pinta «Cobrar», no hay qué guardar.
        // Codex r1 #2: el aviso es sólo de ese relevo: el siguiente lo quita (o pone el suyo).
        persona = "eva"
        appState.refreshTabsSiCambio()
        advanceUntilIdle()
        assertEquals(1, guardadas.size)
        assertEquals(null, appState.avisoAlCambiarDePersona.value)

        // Otra persona Y otra sucursal: la venta se termina a propósito (su cliente es de la sucursal anterior), no se guarda aquí.
        anotar()
        persona = "rosa"
        sucursal = "venue-2"
        appState.refreshTabsSiCambio()
        advanceUntilIdle()
        assertEquals(1, guardadas.size)
    }

    // ── hz:d4b40380:D1: con tu PROPIO PIN la pantalla también se rehace si cambiaron tus permisos o el plan, y ahí la venta
    //    a medias se borraba sin aviso y sin copia. Se guarda siempre que la pantalla se rehace en la misma sucursal. ──

    @Test
    fun `P1 la venta se guarda antes de soltar la mesa que se estaba cobrando`() = runTest {
        var persona = "ana"
        val pasos = mutableListOf<String>()
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, onTableStart = { pasos += "mesas al día" },
            configurarSesion = { every { userId } answers { persona } },
        )
        advanceUntilIdle()
        appState.anotarCarritoDeCobrar(Any(), guardar = { pasos += "venta guardada"; null })
        pasos.clear()

        persona = "luis"
        appState.refreshTabsSiCambio()

        assertEquals(listOf("venta guardada", "mesas al día"), pasos)
    }

    @Test
    fun `P1 AppState dice si hay venta en Cobrar solo mientras ese carrito es el de la pantalla`() = runTest {
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {})
        advanceUntilIdle()
        assertEquals(false, appState.hayVentaEnCobrar())
        var conVenta = true
        appState.anotarCarritoDeCobrar("pantalla", guardar = { null }, hayVenta = { conVenta })
        assertEquals(true, appState.hayVentaEnCobrar())
        conVenta = false
        assertEquals(false, appState.hayVentaEnCobrar())
        conVenta = true
        appState.soltarCarritoDeCobrar("pantalla")
        assertEquals(false, appState.hayVentaEnCobrar())
    }

    @Test
    fun `P1 con tu propio PIN y algo cambiado la venta se guarda antes de rehacer y avisa`() = runTest {
        var permisos = listOf("orders:create")
        var conTarjetasDeRegalo = false
        val guardadas = mutableListOf<String>()
        val plan = mockk<PlanManager>(relaxed = true) { every { hasFeature(any()) } answers { conTarjetasDeRegalo && firstArg<String>() == "GIFT_CARDS" } }
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, planManager = plan,
            configurarSesion = {
                every { userId } returns "ana"
                every { venuePermissions } answers { permisos }
            },
        )
        advanceUntilIdle()
        fun llave() = appState.mainNavigation.value.contentKey
        fun conSuPropioPin(que: String, cambio: () -> Unit) {
            guardadas.clear()
            appState.cerrarAvisoAlCambiarDePersona()
            appState.anotarCarritoDeCobrar(Any(), guardar = { guardadas += llave(); "quedó guardada: $que" })
            val antes = llave()
            appState.refreshTabsSiCambio() // sin ningún cambio: la venta se queda en pantalla (hz:83064746:D6)
            advanceUntilIdle()
            assertEquals(antes, llave())
            assertEquals(emptyList<String>(), guardadas)

            cambio()
            appState.refreshTabsSiCambio()
            advanceUntilIdle()
            org.junit.Assert.assertNotEquals("$que: se rehace", antes, llave())
            assertEquals("$que: se guarda una vez y con su pantalla todavía viva", listOf(antes), guardadas)
            assertEquals("quedó guardada: $que", appState.avisoAlCambiarDePersona.value)
        }

        conSuPropioPin("permisos") { permisos = listOf("orders:create", "payments:create") }
        conSuPropioPin("plan") { conTarjetasDeRegalo = true }
    }

    @Test
    fun `P1 con la misma persona un carrito vacio no borra el aviso ni lo repite y otra sucursal ni guarda ni avisa`() = runTest {
        var persona = "ana"
        var sucursal = "venue-1"
        var permisos = listOf("orders:create")
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = {
                every { userId } answers { persona }
                every { venueId } answers { sucursal }
                every { venuePermissions } answers { permisos }
            },
        )
        advanceUntilIdle()
        appState.anotarCarritoDeCobrar(Any(), guardar = { "la venta de Ana quedó guardada" })
        persona = "luis"
        appState.refreshTabsSiCambio()
        advanceUntilIdle()
        assertEquals("la venta de Ana quedó guardada", appState.avisoAlCambiarDePersona.value)

        // El segundo refresco del candado llega con la pantalla nueva ya pintada: su carrito está vacío (guardar = null).
        appState.anotarCarritoDeCobrar(Any(), guardar = { null })
        appState.refreshTabs()
        advanceUntilIdle()
        assertEquals("Luis todavía no lo lee", "la venta de Ana quedó guardada", appState.avisoAlCambiarDePersona.value)
        appState.anotarCarritoDeCobrar(Any(), guardar = { null })
        permisos = listOf("orders:create", "payments:create")
        appState.refreshTabsSiCambio()
        advanceUntilIdle()
        assertEquals("la venta de Ana quedó guardada", appState.avisoAlCambiarDePersona.value)

        appState.cerrarAvisoAlCambiarDePersona() // «Entendido»
        appState.anotarCarritoDeCobrar(Any(), guardar = { null })
        appState.refreshTabs()
        advanceUntilIdle()
        assertEquals("no se repite", null, appState.avisoAlCambiarDePersona.value)

        val guardadas = mutableListOf<String>()
        appState.anotarCarritoDeCobrar(Any(), guardar = { guardadas += "de venue-1"; "no debe salir" })
        sucursal = "venue-2" // Luis cambia de sucursal: la venta se termina a propósito
        appState.refreshTabsSiCambio()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), guardadas)
        assertEquals(null, appState.avisoAlCambiarDePersona.value)
    }

    @Test
    fun `D1 un inicio de sesion olvida el carrito y el aviso de la sesion anterior`() = runTest {
        var persona = "ana"
        val guardadas = mutableListOf<String>()
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = { every { userId } answers { persona } },
        )
        advanceUntilIdle()
        appState.anotarCarritoDeCobrar(Any(), guardar = { guardadas += "vieja"; "aviso viejo" })

        persona = "luis"
        appState.onLoginSuccess()
        advanceUntilIdle()

        assertEquals(emptyList<String>(), guardadas)
        assertEquals(null, appState.carritoDeCobrar)
        assertEquals(null, appState.avisoAlCambiarDePersona.value)
    }

    @Test
    fun `D1 la pantalla que se desmonta suelta su carrito y nunca el de la pantalla nueva`() = runTest {
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {})
        advanceUntilIdle()
        val vieja = Any()
        val nueva = Any()
        appState.anotarCarritoDeCobrar(vieja, guardar = { "vieja" })
        appState.anotarCarritoDeCobrar(nueva, guardar = { "nueva" })

        appState.soltarCarritoDeCobrar(vieja) // la pantalla vieja se desmonta después de que la nueva anotó el suyo
        assertEquals(nueva, appState.carritoDeCobrar?.first)

        appState.soltarCarritoDeCobrar(nueva) // cambio de modo: la pantalla se va sin rehacer por refreshTabs (Codex r2 #1)
        assertEquals(null, appState.carritoDeCobrar)

        // Lo que frena «Cambiar usuario» viene del carrito anotado; sin carrito, nada.
        appState.anotarCarritoDeCobrar(nueva, { null }, { "cobro parcial" })
        assertEquals("cobro parcial", appState.motivoParaNoCambiarUsuario())
        appState.soltarCarritoDeCobrar(nueva)
        assertEquals(null, appState.motivoParaNoCambiarUsuario())
    }

    // ── hz:77a30fe8:D8: el SERVIDOR cierra la sesión (sucursal suspendida, llave vencida) con una venta a medias en «Cobrar». ──

    @Test
    fun `P1 D8 al cerrarse la sesion guarda la venta antes de soltar la sucursal y dice el motivo y donde quedo`() = runTest {
        val cierre = MutableSharedFlow<Long>()
        var motivo: String? = "Esta sucursal está suspendida temporalmente."
        val pasos = mutableListOf<String>()
        val carritos = mockk<com.avoqado.pos.pos.data.SavedCartsRepository>(relaxed = true)
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, sessionInvalidated = cierre, savedCartsRepository = carritos,
            configurarSesion = {
                every { motivoDelCierre } answers { motivo }
                every { motivoDelCierre = any() } answers { motivo = firstArg() }
            },
        )
        advanceUntilIdle()
        every { carritos.alCambiarLaSesion() } answers { pasos += "los carritos sueltan la sucursal" }
        appState.anotarCarritoDeCobrar(Any(), guardar = { pasos += "guardar"; "La venta quedó en Centro." })

        cierre.emit(2L)
        advanceUntilIdle()

        assertEquals(listOf("guardar", "los carritos sueltan la sucursal"), pasos)
        val aviso = appState.sessionGuardMessage.value
        assertEquals("Esta sucursal está suspendida temporalmente.\n\nLa venta quedó en Centro.", aviso)
        assertEquals("Se cerró la sesión", appState.tituloDelAviso(aviso!!))
        assertEquals("el motivo es de este cierre, no del siguiente", null, motivo)
        assertEquals(null, appState.carritoDeCobrar)
        assertEquals(false, appState.isLoggedIn.value)
    }

    @Test
    fun `P2 D8 sin motivo ni venta a medias el cierre no abre ningun aviso`() = runTest {
        val cierre = MutableSharedFlow<Long>()
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, sessionInvalidated = cierre,
            configurarSesion = { every { motivoDelCierre } returns null },
        )
        advanceUntilIdle()

        cierre.emit(2L)
        advanceUntilIdle()

        assertEquals(null, appState.sessionGuardMessage.value)
        assertEquals(false, appState.isLoggedIn.value)
        assertEquals("Sincronización pendiente", appState.tituloDelAviso("Hay 1 operación sin enviar."))
    }

    @Test
    fun `P2 D8 cerrar sesion a mano no guarda la venta ni abre el aviso`() = runTest {
        val cierre = MutableSharedFlow<Long>(extraBufferCapacity = 1)
        var guardo = false
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, sessionInvalidated = cierre,
            configurarSesion = {
                every { motivoDelCierre } returns null
                every { clearSession() } answers { cierre.tryEmit(2L) }
            },
        )
        advanceUntilIdle()
        appState.anotarCarritoDeCobrar(Any(), guardar = { guardo = true; "La venta quedó en Centro." })

        appState.onLogout()
        advanceUntilIdle()

        assertEquals(false, guardo)
        assertEquals(null, appState.sessionGuardMessage.value)
        assertEquals(false, appState.isLoggedIn.value)
    }

    /** Un cierre de sesión con la pantalla de cobro de una mesa o cuenta abierta (o cerrada: [abierta]). Devuelve el aviso que ve la CAJERA. */
    private fun kotlinx.coroutines.test.TestScope.avisoAlCerrarse(abierta: Boolean, cobro: String?, aMano: Boolean = false): String? {
        val cierre = MutableSharedFlow<Long>(extraBufferCapacity = 1)
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, sessionInvalidated = cierre,
            configurarSesion = {
                every { motivoDelCierre } returns if (aMano) null else "Esta sucursal está suspendida temporalmente."
                every { clearSession() } answers { cierre.tryEmit(2L) }
            },
        )
        advanceUntilIdle()
        PaymentOverlayState.setPaying(abierta)
        PaymentOverlayState.avisoSiSeCierraLaSesion = { cobro }
        if (aMano) appState.onLogout() else cierre.tryEmit(2L)
        advanceUntilIdle()
        assertEquals("es de este cierre, no del siguiente", null, PaymentOverlayState.avisoSiSeCierraLaSesion)
        return appState.sessionGuardMessage.value
    }

    @Test
    fun `P1 D8 con una cuenta a medio registrar el aviso pide revisarla antes de volver a cobrarla`() = runTest {
        assertEquals(
            "Esta sucursal está suspendida temporalmente.\n\nEstabas cobrando una cuenta de Centro: revisa.",
            avisoAlCerrarse(abierta = true, cobro = "Estabas cobrando una cuenta de Centro: revisa."),
        )
    }

    @Test
    fun `P2 D8 el aviso de la cuenta no sale con la pantalla quieta - ni para la venta de Cobrar - ni al cerrar a mano`() = runTest {
        val soloElMotivo = "Esta sucursal está suspendida temporalmente."
        assertEquals("pantalla quieta", soloElMotivo, avisoAlCerrarse(abierta = true, cobro = null))
        assertEquals("«Cobrar» trae su propio aviso", soloElMotivo, avisoAlCerrarse(abierta = false, cobro = "Estabas cobrando"))
        assertEquals("a mano", null, avisoAlCerrarse(abierta = true, cobro = "Estabas cobrando", aMano = true))
    }

    @Test
    fun `una sesion que se cierra no rehace la pantalla`() = runTest {
        var dentro = true
        val generacion = MutableStateFlow(1L)
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = {
                every { isLoggedIn } answers { dentro }
                every { userId } answers { if (dentro) "ana" else null }
                every { generacionDeSesion } returns generacion
            },
        )
        advanceUntilIdle()
        val antes = appState.mainNavigation.value.contentKey

        dentro = false
        generacion.value = 2L
        advanceUntilIdle()

        assertEquals(antes, appState.mainNavigation.value.contentKey)
    }

    // ── D17 (hz:248b195b:D17): al arrancar o iniciar sesión, `/settings` (hasta 30 s con red lenta) terminaba en refreshTabs(),
    //    que sube el contador de la llave SIEMPRE: rehacía toda la pantalla y la venta empezada en esos segundos se borraba
    //    aunque no hubiera cambiado nada (o aunque `/settings` hubiera fallado). ──

    /** Una sesión cuyos permisos y plan puede cambiar `/settings`, y un `/settings` que contesta cuando la prueba lo suelta. */
    private class AjustesQueTardan {
        var permisos = listOf("orders:create", "payments:create")
        var plan: com.avoqado.pos.core.domain.PlanSnapshot? = com.avoqado.pos.core.domain.PlanSnapshot(
            tier = "PRO",
            accessSchemaVersion = 1,
            accessObservedAt = "2026-11-21T10:00:00Z",
            grantedFeatureCodes = listOf("RESERVATIONS", "GIFT_CARDS"),
        )
        var alContestar: () -> Unit = {}
        var respuesta = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sesion: SecureStorage.() -> Unit = {
            every { userRole } returns "CASHIER"
            every { venuePermissions } answers { permisos }
            every { planSnapshot } answers { plan }
        }
        val repo = mockk<TpvSettingsRepository>(relaxed = true) {
            every { terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings.DEFAULT)
            coEvery { refreshSettings() } coAnswers { respuesta.await(); alContestar() }
        }

        /** Lo que da el plan guardado, como PlanManager con `accessSchemaVersion = 1`. */
        val planManager = mockk<PlanManager>(relaxed = true) {
            every { hasFeature(any()) } answers { firstArg<String>() in plan?.grantedFeatureCodes.orEmpty() }
        }

        /** `/settings` contesta (lo que haga [alContestar]) y el siguiente vuelve a esperar. */
        fun contesta() {
            val esta = respuesta
            respuesta = kotlinx.coroutines.CompletableDeferred()
            esta.complete(Unit)
        }
    }

    private fun kotlinx.coroutines.test.TestScope.recienIniciada(
        ajustes: AjustesQueTardan,
        configurarSesion: SecureStorage.() -> Unit = {},
        alArrancarLaCola: () -> Unit = {},
    ): AppState {
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = alArrancarLaCola, tpvSettingsRepository = ajustes.repo,
            planManager = ajustes.planManager, configurarSesion = { ajustes.sesion(this); configurarSesion() },
        )
        runCurrent()
        ajustes.contesta() // el refresco del arranque
        advanceUntilIdle()
        appState.onLoginSuccess() // refreshTabs() síncrono + `/settings` en vuelo
        runCurrent()
        return appState
    }

    @Test
    fun `D17 al arrancar con ajustes iguales la pantalla no se rehace`() = runTest {
        val ajustes = AjustesQueTardan()
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, tpvSettingsRepository = ajustes.repo, configurarSesion = ajustes.sesion,
            planManager = ajustes.planManager,
        )
        runCurrent()
        val antes = appState.mainNavigation.value // la cajera ya empezó a vender

        ajustes.contesta()
        advanceUntilIdle()

        assertEquals("ajustes iguales: la venta empezada no se borra", antes, appState.mainNavigation.value)
    }

    @Test
    fun `D17 al iniciar sesion sin cambio de permisos ni plan la pantalla no se rehace`() = runTest {
        // Iguales, sin red, 30 s de espera o un 4xx: en todos el repositorio deja permisos y plan como estaban (escribe sólo
        // en la respuesta buena; el 4xx mueve la terminal, que es del #325). Llave Y pestaña de inicio iguales: cambiar la de
        // inicio también rehace el NavHost (Codex r1 #1). Con reservas prendidas y pagadas, para que haya Calendario.
        val ajustes = AjustesQueTardan()
        val appState = recienIniciada(ajustes, configurarSesion = { every { reservationsEnabled } returns true })
        val antes = appState.mainNavigation.value
        assertTrue(com.avoqado.pos.navigation.MainTab.CALENDAR in appState.visibleTabs.value)

        ajustes.contesta()
        advanceUntilIdle()

        assertEquals(antes, appState.mainNavigation.value)
    }

    @Test
    fun `D17 el plan leido otra vez con su hora nueva no cuenta como cambio`() = runTest {
        val ajustes = AjustesQueTardan()
        val appState = recienIniciada(ajustes)
        val antes = appState.mainNavigation.value

        // storePlanSnapshot guarda cada lectura más nueva: la hora cambia en CADA `/settings` aunque el plan sea el mismo.
        ajustes.alContestar = { ajustes.plan = ajustes.plan?.copy(accessObservedAt = "2026-11-21T10:00:20Z") }
        ajustes.contesta()
        advanceUntilIdle()

        assertEquals(antes, appState.mainNavigation.value)
    }

    @Test
    fun `D17 los mismos permisos en otro orden no cuentan como cambio`() = runTest {
        val ajustes = AjustesQueTardan()
        val appState = recienIniciada(ajustes)
        val antes = appState.mainNavigation.value

        ajustes.alContestar = { ajustes.permisos = ajustes.permisos.reversed() }
        ajustes.contesta()
        advanceUntilIdle()

        assertEquals(antes, appState.mainNavigation.value)
    }

    @Test
    fun `D17 permisos distintos rehacen la pantalla como hoy`() = runTest {
        val ajustes = AjustesQueTardan()
        val appState = recienIniciada(ajustes)
        val antes = appState.mainNavigation.value.contentKey

        ajustes.alContestar = { ajustes.permisos = ajustes.permisos + "inventory:read" }
        ajustes.contesta()
        advanceUntilIdle()

        assertTrue("un permiso nuevo repinta la pantalla", antes != appState.mainNavigation.value.contentKey)
    }

    @Test
    fun `P1 si los ajustes del arranque o del login rehacen la pantalla la venta empezada queda guardada y se avisa`() = runTest {
        // hz:d4b40380:D1: es la misma persona; antes la venta de esos segundos se borraba sin aviso.
        fun revisa(donde: String, ajustes: AjustesQueTardan, appState: AppState) {
            val antes = appState.mainNavigation.value.contentKey
            val guardadas = mutableListOf<String>()
            appState.anotarCarritoDeCobrar(Any(), guardar = { guardadas += donde; "quedó guardada" })

            ajustes.alContestar = { ajustes.permisos = ajustes.permisos + "inventory:read" }
            ajustes.contesta()
            advanceUntilIdle()

            org.junit.Assert.assertNotEquals(donde, antes, appState.mainNavigation.value.contentKey)
            assertEquals(listOf(donde), guardadas)
            assertEquals(donde, "quedó guardada", appState.avisoAlCambiarDePersona.value)
        }

        val delLogin = AjustesQueTardan()
        revisa("login", delLogin, recienIniciada(delLogin))

        val delArranque = AjustesQueTardan()
        val reabierta = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, tpvSettingsRepository = delArranque.repo, configurarSesion = delArranque.sesion,
            planManager = delArranque.planManager,
        )
        runCurrent()
        revisa("arranque", delArranque, reabierta)
    }

    @Test
    fun `D17 plan distinto rehace la pantalla como hoy`() = runTest {
        val ajustes = AjustesQueTardan()
        val appState = recienIniciada(ajustes)
        val antes = appState.mainNavigation.value.contentKey

        ajustes.alContestar = { ajustes.plan = ajustes.plan?.copy(grantedFeatureCodes = listOf("GIFT_CARDS")) }
        ajustes.contesta()
        advanceUntilIdle()

        assertTrue(antes != appState.mainNavigation.value.contentKey)
    }

    @Test
    fun `D17 sin cambio hace todo lo de refreshTabs menos rehacer la pantalla`() = runTest {
        // Codex r1 #4 y r2 #3: saltarse refreshTabs() entero dejaba sin arrancar el hub entre cajas cuando llega el plan y sin
        // el segundo intento de la config de impresión. Ahora corre igual que antes; sólo la llave se queda.
        val ajustes = AjustesQueTardan()
        var arranquesDeLaCola = 0
        val appState = recienIniciada(ajustes, alArrancarLaCola = { arranquesDeLaCola++ })
        val antes = appState.mainNavigation.value
        val arranquesAntes = arranquesDeLaCola

        ajustes.contesta()
        advanceUntilIdle()

        assertEquals(antes, appState.mainNavigation.value)
        assertEquals("startOfflineOutbox() corre como antes", arranquesAntes + 1, arranquesDeLaCola)
    }

    @Test
    fun `D17 un plan que llego por otro camino antes de settings si rehace la pantalla`() = runTest {
        // Codex r2 #1 y r3: al arrancar, el sondeo de la pantalla del cliente puede guardar el plan nuevo MIENTRAS el arranque
        // renueva el token, antes de pedir `/settings`. La comparación es contra lo que tenía la pantalla al montarse, no contra
        // lo guardado justo antes de pedir (con eso, B contra B, no se rehacía y las pestañas atrasadas cambiaban la de inicio).
        val ajustes = AjustesQueTardan().apply { plan = plan?.copy(grantedFeatureCodes = listOf("GIFT_CARDS")) }
        val reparacion = kotlinx.coroutines.CompletableDeferred<Unit>()
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, tpvSettingsRepository = ajustes.repo, planManager = ajustes.planManager,
            configurarSesion = { ajustes.sesion(this); every { reservationsEnabled } returns true }, reparacion = reparacion,
        )
        runCurrent() // la pantalla ya se montó con el plan A; el arranque espera la renovación del token
        val antes = appState.mainNavigation.value.contentKey
        ajustes.plan = ajustes.plan?.copy(grantedFeatureCodes = listOf("GIFT_CARDS", "RESERVATIONS")) // el sondeo guarda B
        reparacion.complete(Unit)
        runCurrent() // ahora sí sale `/settings`, con B ya guardado

        ajustes.contesta() // contesta B, lo mismo que ya estaba guardado
        advanceUntilIdle()

        assertTrue(antes != appState.mainNavigation.value.contentKey)
    }

    @Test
    fun `D17 el relevo por PIN y el cambio de sucursal siguen rehaciendo la pantalla`() = runTest {
        // Fuera de D17 a propósito: rehacen al tocar (rol o sucursal nuevos), no cuando llega `/settings`.
        val ajustes = AjustesQueTardan()
        val appState = recienIniciada(ajustes)
        ajustes.contesta()
        advanceUntilIdle()
        val antes = appState.mainNavigation.value.contentKey

        appState.refreshTabs() // lo que llaman SwitchUserSheet y VenueSwitcherSheet (onTabsShouldRefresh)
        runCurrent()

        assertTrue(antes != appState.mainNavigation.value.contentKey)
    }

    /**
     * D72 (D3, 13-nov): «No se pudieron actualizar los tiempos» seguía en la mesa con la red de vuelta: los tiempos sólo se
     * releían al abrir la cuenta. Al volver la red se releen si hay ese aviso; sin aviso no se gasta la petición.
     */
    @Test
    fun `D72 al volver la red se releen los tiempos sólo si quedó el aviso de que no se actualizaron`() = runTest {
        val connected = MutableStateFlow(false)
        val aviso = MutableStateFlow<String?>("No se pudieron actualizar los tiempos. Se usa la última lista guardada.")
        val tiempos = mockk<com.avoqado.pos.tables.data.ServiceCoursesRepository>(relaxed = true) {
            every { notice } returns aviso
            coEvery { refresh(any()) } coAnswers { aviso.value = null }
        }
        createAppState(true, {}, {}, {}, onOutboxStart = {}, connected = connected, serviceCoursesRepository = tiempos)
        advanceUntilIdle()
        connected.value = true
        advanceTimeBy(1100)
        runCurrent()
        io.mockk.coVerify(exactly = 1) { tiempos.refresh("venue-atole") }
        org.junit.Assert.assertNull("el aviso viejo se quita", aviso.value)

        connected.value = false
        connected.value = true
        advanceTimeBy(1100)
        runCurrent()
        io.mockk.coVerify(exactly = 1) { tiempos.refresh(any()) }
    }

    /** D72 (Codex r1 #2): con la red ya de vuelta, una lectura que falla después deja el aviso; se relee sin otro corte. */
    @Test
    fun `D72 si el aviso de tiempos aparece con la red ya arriba también se relee`() = runTest {
        val aviso = MutableStateFlow<String?>(null)
        val tiempos = mockk<com.avoqado.pos.tables.data.ServiceCoursesRepository>(relaxed = true) {
            every { notice } returns aviso
            coEvery { refresh(any()) } coAnswers { aviso.value = null }
        }
        createAppState(true, {}, {}, {}, onOutboxStart = {}, serviceCoursesRepository = tiempos)
        advanceUntilIdle()
        io.mockk.coVerify(exactly = 0) { tiempos.refresh(any()) }
        aviso.value = "No se pudieron actualizar los tiempos. Se usa la última lista guardada."
        advanceTimeBy(1100)
        runCurrent()
        io.mockk.coVerify(exactly = 1) { tiempos.refresh("venue-atole") }
        org.junit.Assert.assertNull(aviso.value)
    }

    /**
     * D72 (Codex r1 #1): la relectura que hace caer la bandera del servidor (cocina contesta 500) no se cancela a sí misma,
     * y su rebote no la repite en ciclo: a lo más una relectura automática por minuto.
     */
    @Test
    fun `D72 la relectura de tiempos no se cancela con la caida que ella misma provoca ni se repite en ciclo`() = runTest {
        val connected = MutableStateFlow(false)
        val servidor = MutableStateFlow(true)
        val aviso = MutableStateFlow<String?>("No se pudieron actualizar los tiempos. Se usa la última lista guardada.")
        var terminadas = 0
        val tiempos = mockk<com.avoqado.pos.tables.data.ServiceCoursesRepository>(relaxed = true) {
            every { notice } returns aviso
            coEvery { refresh(any()) } coAnswers {
                servidor.value = false // la cocina contestó 500: el interceptor baja la bandera
                kotlinx.coroutines.delay(50)
                servidor.value = true // el ping la sube otra vez
                kotlinx.coroutines.delay(50)
                terminadas++ // y los tiempos siguen fallando: el aviso se queda
            }
        }
        createAppState(true, {}, {}, {}, onOutboxStart = {}, connected = connected, reachable = servidor,
            serviceCoursesRepository = tiempos)
        advanceUntilIdle()
        connected.value = true
        advanceTimeBy(1100)
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("la relectura llegó al final", 1, terminadas)
        // Y el rebote de después (el servidor cae y el ping lo sube a los 10 s) no la repite en ciclo…
        servidor.value = false
        advanceTimeBy(10_000)
        servidor.value = true
        advanceTimeBy(1100)
        runCurrent()
        io.mockk.coVerify(exactly = 1) { tiempos.refresh(any()) }
        // …pero tampoco se pierde: al cumplirse el minuto, con el aviso y la red arriba, se relee otra vez (Codex r2 #1).
        advanceTimeBy(60_000)
        runCurrent()
        io.mockk.coVerify(exactly = 2) { tiempos.refresh(any()) }
        assertEquals(2, terminadas)
        // La siguiente espera es del doble: a los 60 s de la segunda todavía no hay tercera.
        advanceTimeBy(65_000)
        runCurrent()
        io.mockk.coVerify(exactly = 2) { tiempos.refresh(any()) }
        // El servidor ya contesta bien: se quita el aviso y el ciclo termina (si no, la prueba nunca se queda quieta).
        aviso.value = null
        advanceUntilIdle()
        io.mockk.coVerify(exactly = 2) { tiempos.refresh(any()) }
    }

    /**
     * Etapa 3 del KDS (3.5, D12): la red local sigue a la sesión. La sucursal la enciende (el hub del venue viejo se
     * desengancha ANTES de iniciar el transporte), y al cerrar sesión se apaga el hub antes que el transporte.
     */
    @Test
    fun `la red local se enciende con la sucursal y al cerrar sesion se apaga el hub antes que el transporte`() = runTest {
        val appState = createAppState(repairResult = true, onRepair = {}, onPaymentStart = {}, onInventoryStart = {}, onOutboxStart = {})
        val transporte = mockk<com.avoqado.pos.core.data.lan.TransporteLan>(relaxed = true)
        val hub = mockk<com.avoqado.pos.core.data.lan.LanHubService>(relaxed = true)
        appState.transporteLan = transporte
        appState.lanHubService = hub

        appState.onLoginSuccess()
        io.mockk.verifyOrder {
            hub.sincronizarVenue("venue-atole")
            transporte.iniciar("venue-atole")
        }

        appState.onLogout()
        advanceUntilIdle()
        io.mockk.verifyOrder {
            hub.stop()
            transporte.detener()
        }
    }

    /**
     * D12 (paso 2): el hub Premium se enciende con la sesión, no sólo al abrir el plano de Mesas: otra caja de Mostrador
     * tiene que poder pedir el candado de una cuenta sin pasar por Mesas. Falla abierto con `hasFeature`, como Mesas.
     */
    @Test
    fun `D12 con OFFLINE_LAN_HUB el hub se enciende al arrancar la sesion`() = runTest {
        val plan = mockk<PlanManager>(relaxed = true) { every { hasFeature("OFFLINE_LAN_HUB") } returns true }
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, planManager = plan)
        val transporte = mockk<com.avoqado.pos.core.data.lan.TransporteLan>(relaxed = true)
        val hub = mockk<com.avoqado.pos.core.data.lan.LanHubService>(relaxed = true)
        appState.transporteLan = transporte
        appState.lanHubService = hub

        appState.onLoginSuccess()
        io.mockk.verifyOrder {
            hub.sincronizarVenue("venue-atole")
            transporte.iniciar("venue-atole")
            hub.start()
        }
    }

    @Test
    fun `D12 sin OFFLINE_LAN_HUB no se enciende`() = runTest {
        val plan = mockk<PlanManager>(relaxed = true) { every { hasFeature("OFFLINE_LAN_HUB") } returns false }
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, planManager = plan)
        val transporte = mockk<com.avoqado.pos.core.data.lan.TransporteLan>(relaxed = true)
        val hub = mockk<com.avoqado.pos.core.data.lan.LanHubService>(relaxed = true)
        appState.transporteLan = transporte
        appState.lanHubService = hub

        appState.onLoginSuccess()
        verify { transporte.iniciar("venue-atole") }
        verify(exactly = 0) { hub.start() }
    }

    @Test
    fun `Q15 arranque y cambio PIN sincronizan contexto antes de iniciar observador`() {
        var contextReady = false
        val contextsAtStart = mutableListOf<Boolean>()
        val appState = createAppState(
            repairResult = true, onRepair = {}, onPaymentStart = {}, onInventoryStart = {},
            onTableStart = { contextReady = true },
            onOutboxStart = { contextsAtStart += contextReady },
        )
        org.junit.Assert.assertTrue(contextsAtStart.isNotEmpty())
        assertEquals("El contador debe capturar la identidad vigente al arrancar", true, contextsAtStart.all { it })
        contextReady = false // cambio de identidad por PIN: refreshTabs es el caller real
        val previousStarts = contextsAtStart.size
        appState.refreshTabs()
        org.junit.Assert.assertTrue(contextsAtStart.size > previousStarts)
        assertEquals("El contador debe capturar la identidad vigente tras PIN", true, contextsAtStart.drop(previousStarts).all { it })
    }

    /**
     * Task 4.1: un refresco de ajustes que sigue en vuelo cuando cambia la sesión. El login lanza el suyo (la respuesta
     * vieja ya no puede escribir: la descarta el boleto del repositorio) y el logout suelta los ajustes y cancela.
     */
    private class RefrescoQueNoTermina {
        val soltar = kotlinx.coroutines.CompletableDeferred<Unit>()
        var lanzados = 0
        var cancelados = 0
        val repo = mockk<TpvSettingsRepository>(relaxed = true) {
            every { terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings.DEFAULT)
            coEvery { refreshSettings() } coAnswers {
                lanzados++
                try {
                    soltar.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelados++
                    throw e
                }
            }
        }
    }

    @Test
    fun `onLoginSuccess con un refresco en vuelo lanza uno nuevo`() = runTest {
        val refresco = RefrescoQueNoTermina()
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, tpvSettingsRepository = refresco.repo)
        runCurrent()
        assertEquals("el arranque ya dejó uno en vuelo", 1, refresco.lanzados)

        appState.onLoginSuccess()
        runCurrent()

        assertEquals("el login no puede quedarse con los ajustes de la sesión anterior", 2, refresco.lanzados)
        assertEquals(1, refresco.cancelados)
        refresco.soltar.complete(Unit)
    }

    /**
     * Modo Autoservicio 0.e: las llegadas del kiosco guardadas sin red sólo se mandan con SU sucursal activa. Cerrar
     * sesión y entrar a otra las dejaría varadas, igual que los cobros sin red.
     */
    /** Retiro con gerente (Task 9, Codex r3 #12): un retiro o ingreso sin subir se manda con la sesión de quien esté; no se cierra encima. */
    @Test
    fun `con un retiro sin subir no se cierra sesion`() = runTest {
        var cerro = false
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = { every { clearSession() } answers { cerro = true } },
            movimientosDeCaja = 1,
        )
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        org.junit.Assert.assertFalse(cerro)
        val aviso = appState.sessionGuardMessage.value.orEmpty()
        org.junit.Assert.assertTrue("esperaba el aviso de pendientes, llegó «$aviso»", aviso.contains("Hay 1 operación sin enviar. Espera a que se sincronice antes de cerrar sesión."))
    }

    /** D40: «N por sincronizar» cuenta también el ingreso, el retiro y el cierre de caja hechos sin red. */
    @Test
    fun `P1 la banda por sincronizar suma los movimientos de caja sin subir`() {
        val recuentos = java.util.concurrent.atomic.AtomicInteger()
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {}, movimientosDeCaja = 2, alRecontarCaja = { recuentos.incrementAndGet() },
        )
        val antes = recuentos.get()

        // Con tope, como la de la banda de cocina: si la cuenta nunca llega a 2, falla en vez de colgar la corrida.
        val cuenta = runBlocking { withTimeout(10_000) { appState.offlinePendingCount.first { it == 2 } } }

        org.junit.Assert.assertEquals("la banda suma los 2 movimientos de caja", 2, cuenta)
        org.junit.Assert.assertTrue("al suscribirse la banda recuenta la cola guardada (${recuentos.get()} vs $antes)", recuentos.get() > antes)
    }

    /** R5#2: los cobros de la máquina sin subir o en duda suben con la sesión y la credencial de esta PC: no se cierra encima. */
    @Test
    fun `cerrar sesion se bloquea con un cobro de la maquina sin subir`() = runTest {
        var cerro = false
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = { every { clearSession() } answers { cerro = true } },
            cobrosEnMaquina = 1,
        )
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        org.junit.Assert.assertFalse(cerro)
        val aviso = appState.sessionGuardMessage.value.orEmpty()
        org.junit.Assert.assertTrue("esperaba el aviso de pendientes, llegó «$aviso»", aviso.contains("1 operación sin enviar"))
    }

    /** D34: el freno se queda, pero a un mesero no se le dice «resuélvela»: no puede «Marcar resuelta». */
    @Test
    fun `P1 un mesero con un cobro rechazado no cierra sesion y el aviso le dice que entre un gerente`() = runTest {
        var cerro = false
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = { every { clearSession() } answers { cerro = true } },
            cobrosRechazados = 1,
        )
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        org.junit.Assert.assertFalse(cerro)
        org.junit.Assert.assertEquals(
            "Hay 1 operación por revisar. Pídele a un gerente que la resuelva: Más › Cambiar usuario.",
            appState.sessionGuardMessage.value,
        )
    }

    @Test
    fun `P1 un gerente con un cobro rechazado sabe donde resolverlo`() = runTest {
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, cobrosRechazados = 1, puedeResolver = true)
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        org.junit.Assert.assertEquals(
            "Hay 1 operación por revisar. Resuélvela en Ventas › Pendientes › «Otras operaciones y revisiones anteriores» antes de cerrar sesión.",
            appState.sessionGuardMessage.value,
        )
    }

    /**
     * D52 (a): cerrar sesión con los cobros y la cola de mesas REALES, sobre sus DAO, ARRANCADOS (Codex r4 #2: apagados, su `stop()`
     * volvía antes de hacer nada). Sin red para que no drenen; corren en el reloj de la prueba. El cierre de la sesión avisa como el de
     * verdad (`sessionInvalidated`), así que también corre el colector de AppState. [fallidos] = los cobros fallidos del aparato.
     * Devuelve si se cerró, el aviso y los DAO, ya con lo de antes del cierre olvidado.
     */
    private suspend fun kotlinx.coroutines.test.TestScope.cerrarSesionDeVerdad(
        fallidos: List<com.avoqado.pos.core.data.local.database.PendingPaymentEntity>,
    ): Triple<Boolean, String?, Pair<com.avoqado.pos.core.data.local.database.PendingPaymentDao, com.avoqado.pos.core.data.local.database.SyncIntentDao>> {
        val pagosDao = mockk<com.avoqado.pos.core.data.local.database.PendingPaymentDao>(relaxed = true) {
            coEvery { getUnsyncedPayments() } returns emptyList()
            coEvery { enVueloDeTodas() } returns emptyList()
            coEvery { getFailedPayments() } returns fallidos
            coEvery { getPendingPayments(any()) } returns emptyList()
            every { getPendingCount() } returns kotlinx.coroutines.flow.flowOf(0)
            every { getFailedCount() } returns kotlinx.coroutines.flow.flowOf(0)
        }
        val mesasDao = mockk<com.avoqado.pos.core.data.local.database.SyncIntentDao>(relaxed = true) {
            coEvery { pendingFifo(any(), any()) } returns emptyList()
        }
        val red = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isConnected } returns MutableStateFlow(false)
            every { isServerReachable } returns MutableStateFlow(false)
        }
        val sesion = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-atole" }
        val reloj = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val cola = SyncOutbox(mesasDao, mockk(relaxed = true), red, sesion, mockk(relaxed = true),
            mockk<android.content.Context>(relaxed = true), mockk(relaxed = true)).apply { usarContextoDeSincronizacion(reloj) }
        val pagos = PaymentSyncService(pagosDao, sesion, mockk(relaxed = true), red, mockk(relaxed = true), cola, mockk(relaxed = true))
            .apply { usarContextoDeSincronizacion(reloj) }
        var cerro = false
        val invalidada = MutableSharedFlow<Long>(extraBufferCapacity = 1)
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            sessionInvalidated = invalidada,
            configurarSesion = {
                every { clearSession() } answers { cerro = true; invalidada.tryEmit(1L) }
                every { venuesList } returns listOf(com.avoqado.pos.core.data.local.StoredVenue(id = "venue-centro", name = "Sucursal Centro"))
            },
            pagosReales = pagos,
            colaReal = cola,
        )
        // Sin advanceUntilIdle: los temporizadores de los servicios arrancados no se acaban nunca.
        runCurrent()
        // Arrancaron de verdad: el arranque de cada uno ya tocó su base.
        io.mockk.coVerify { pagosDao.resetSyncingToPending(); mesasDao.deleteOldAcked(any()) }
        clearMocks(pagosDao, mesasDao, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)

        appState.onLogout()
        runCurrent()
        return Triple(cerro, appState.sessionGuardMessage.value, pagosDao to mesasDao)
    }

    /**
     * D52 (a), antes de dejar salir: cerrar sesión de verdad NO toca la base de los cobros ni la cola de mesas; sólo la LEE para el freno.
     * Si un cambio futuro borrara algo al salir, esta prueba lo dice (`confirmVerified` falla con cualquier otra llamada al DAO).
     */
    @Test
    fun `P1 D52 cerrar sesion no borra los cobros ni la cola de mesas`() = runTest {
        val (cerro, _, daos) = cerrarSesionDeVerdad(fallidos = emptyList())
        val (pagosDao, mesasDao) = daos

        assertTrue(cerro)
        io.mockk.coVerify { pagosDao.getUnsyncedPayments(); pagosDao.enVueloDeTodas(); pagosDao.getFailedPayments() }
        io.mockk.coVerify { mesasDao.pendingCount("venue-atole"); mesasDao.heldCount("venue-atole"); mesasDao.rejectedCount("venue-atole") }
        io.mockk.confirmVerified(pagosDao, mesasDao)
    }

    /** D52 (a): el cierre de sesión de verdad (`SecureStorage.clearSession`) no toca la cola de la caja de ninguna sucursal. */
    @Test
    fun `P1 D52 cerrar sesion no borra la cola de la caja de otra sucursal`() {
        val storage = com.avoqado.pos.giftcards.SolicitudesDeTarjetaTest.Preferencias().almacen()
        storage.setPendingDrawerOpsJson("venue-centro", """[{"id":"retiro-1"}]""")

        storage.clearSession()

        assertEquals("""[{"id":"retiro-1"}]""", storage.pendingDrawerOpsJson("venue-centro"))
    }

    /**
     * D52 (a) de la conversación principal: lo ÚNICO que frena es de otra sucursal → se puede cerrar sesión (no borra nada, pruebas de
     * arriba) y el aviso dice, honesto, que queda en el aparato y dónde aparece (Codex r4-r6).
     */
    @Test
    fun `P1 D52 con lo pendiente solo de otra sucursal se puede cerrar sesion y avisa que queda`() = runTest {
        val deCentro = com.avoqado.pos.core.data.local.database.PendingPaymentEntity(
            "cobro-centro", "venue-centro", "mesero", 2_500, 0, "CASH", "FAST", syncStatus = "FAILED",
        )
        val (cerro, aviso, daos) = cerrarSesionDeVerdad(fallidos = listOf(deCentro))

        assertTrue(cerro)
        assertEquals(
            "Queda 1 operación de Sucursal Centro en este aparato (no se borra): al entrar alguien de Sucursal Centro se sube o, si " +
                "queda por revisar, un gerente de Sucursal Centro la ve en Ventas › Pendientes › «Otras operaciones y revisiones anteriores».",
            aviso,
        )
        io.mockk.coVerify { daos.first.getUnsyncedPayments(); daos.first.enVueloDeTodas(); daos.first.getFailedPayments() }
        io.mockk.confirmVerified(daos.first)
    }

    /** D52 (a): con algo de ESTA sucursal se sigue frenando, y el aviso sólo habla de eso (lo de otra sucursal ya no frena). */
    @Test
    fun `P1 D52 con algo de esta sucursal y algo de otra se frena solo por lo de aqui`() = runTest {
        var cerro = false
        val appState = createAppState(
            true, {}, {}, {}, onOutboxStart = {},
            configurarSesion = {
                every { clearSession() } answers { cerro = true }
                every { venuesList } returns listOf(com.avoqado.pos.core.data.local.StoredVenue(id = "venue-centro", name = "Sucursal Centro"))
            },
            cobrosRechazados = 1,
            deOtrasSucursales = mapOf("venue-centro" to 1),
        )
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        org.junit.Assert.assertFalse(cerro)
        assertEquals(
            "Hay 1 operación por revisar. Pídele a un gerente que la resuelva: Más › Cambiar usuario.",
            appState.sessionGuardMessage.value,
        )
    }

    @Test
    fun `onLogout limpia los ajustes y cancela el refresco`() = runTest {
        val refresco = RefrescoQueNoTermina()
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, tpvSettingsRepository = refresco.repo)
        runCurrent()

        appState.onLogout()
        advanceUntilIdle()

        io.mockk.verify(exactly = 1) { refresco.repo.clearCache() }
        assertEquals(1, refresco.cancelados)
        refresco.soltar.complete(Unit)
    }

    @Test
    fun `sesion expirada limpia los ajustes y cancela el refresco`() = runTest {
        val refresco = RefrescoQueNoTermina()
        val invalidada = MutableSharedFlow<Long>()
        createAppState(true, {}, {}, {}, onOutboxStart = {}, tpvSettingsRepository = refresco.repo, sessionInvalidated = invalidada)
        runCurrent()

        invalidada.emit(1L) // TokenRefreshAuthenticator: el refresco del token fue rechazado de verdad
        runCurrent()

        io.mockk.verify(exactly = 1) { refresco.repo.clearCache() }
        assertEquals(1, refresco.cancelados)
        refresco.soltar.complete(Unit)
    }

    @Test
    fun `D4 H4 el aviso de cierre de A que se procesa despues de que entro B no la apaga`() = runTest {
        val refresco = RefrescoQueNoTermina()
        val invalidada = MutableSharedFlow<Long>()
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, tpvSettingsRepository = refresco.repo,
            sessionInvalidated = invalidada, configurarSesion = {
                every { siSigueLaGeneracion(1L, any()) } returns false // el cierre de A (gen 1); ya entró B
            })
        runCurrent()

        invalidada.emit(1L)
        runCurrent()

        assertTrue("B sigue adentro", appState.isLoggedIn.value)
        io.mockk.verify(exactly = 0) { refresco.repo.clearCache() }
        refresco.soltar.complete(Unit)
    }

    @Test
    fun `D4 H6 si B entra con su PIN mientras el cierre de A espera, no se cierra la sesion de B`() = runTest {
        var gen = 5L
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, configurarSesion = {
            every { generacion } answers { gen }
            every { siSigueLaGeneracion(any(), any()) } answers { firstArg<Long>() == gen }
            every { clearSessionSiSigueLaGeneracion(any()) } answers { firstArg<Long>() == gen }
        })
        // B entra con su PIN justo mientras el cierre de A vacía la merma (la espera del cierre a mano).
        appState.wasteSyncCoordinator = mockk(relaxed = true) {
            coEvery { vaciarAntesDeCerrarSesion(any(), any()) } coAnswers { gen = 6L }
        }
        advanceUntilIdle()

        appState.onLogout() // A toca «Cerrar sesión» (sello 5)
        advanceUntilIdle()

        assertTrue("B sigue adentro", appState.isLoggedIn.value)
    }

    @Test
    fun `P1 cerrar sesion sube antes la merma de quien sale - la de las demas ni se espera ni pierde su sesion`() = runTest {
        val orden = mutableListOf<String>()
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, configurarSesion = {
            every { userId } returns "carla"
            every { sesionesGuardadas } returns listOf("ana", "beto").map { com.avoqado.pos.core.data.local.SesionGuardada(it, "access-$it", "refresh-$it") }
            every { clearSessionSiSigueLaGeneracion(any()) } answers { orden += "cierra la de la pantalla"; true }
            every { soltarGuardada(any()) } answers { orden += "suelta ${firstArg<String>()}"; "refresh-${firstArg<String>()}" }
        })
        appState.wasteSyncCoordinator = mockk(relaxed = true) {
            coEvery { drenarAhora() } answers { orden += "espera la de todas" }
            coEvery { vaciarAntesDeCerrarSesion(any(), any()) } answers { orden += "sube la de ${firstArg<String>()}" }
            coEvery { faltaSubirDe("ana") } returns true // la suya no alcanzó a subir
            coEvery { faltaSubirDe("beto") } returns false
        }
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        assertEquals(listOf("sube la de carla", "cierra la de la pantalla", "suelta beto"), orden)
    }

    @Test
    fun `P1 cerrar sesion no se queda por una cuenta de Pagar despues y conserva la sesion de otra persona a quien le falte la suya`() = runTest {
        val orden = mutableListOf<String>()
        val appState = createAppState(true, {}, {}, {}, onOutboxStart = {}, configurarSesion = {
            every { userId } returns "carla"
            every { sesionesGuardadas } returns listOf("ana", "beto", "dani").map { com.avoqado.pos.core.data.local.SesionGuardada(it, "access-$it", "refresh-$it") }
            every { clearSessionSiSigueLaGeneracion(any()) } answers { orden += "cierra la de la pantalla"; true }
            every { soltarGuardada(any()) } answers { orden += "suelta ${firstArg<String>()}"; "refresh-${firstArg<String>()}" }
        }, payLaterQueue = mockk(relaxed = true) {
            every { porSubir } returns kotlinx.coroutines.flow.flowOf(1)
            every { porRevisar } returns kotlinx.coroutines.flow.flowOf(0)
            every { faltaSubirDe(any()) } answers { firstArg<String>() in listOf("ana", "carla") }
        }, cancelacionDeCobro = mockk(relaxed = true) {   // hz:7f6c365e:D1: a Dani le falta terminar una cancelación de cobro
            every { faltaSubirDe(any()) } answers { firstArg<String>() in listOf("dani", "carla") }
        })
        advanceUntilIdle()

        appState.onLogout()
        advanceUntilIdle()

        assertEquals(listOf("cierra la de la pantalla", "suelta beto"), orden)
        assertEquals(null, appState.sessionGuardMessage.value)
    }

    private fun createAppState(
        repairResult: Boolean,
        onRepair: () -> Unit,
        onPaymentStart: () -> Unit,
        onInventoryStart: () -> Unit,
        onInventoryStop: () -> Unit = {},
        onOutboxStart: () -> Unit,
        onTableStart: () -> Unit = {},
        connected: MutableStateFlow<Boolean> = MutableStateFlow(true),
        reachable: MutableStateFlow<Boolean> = MutableStateFlow(true),
        onSettingsRefresh: () -> Unit = {},
        tpvSettingsRepository: TpvSettingsRepository? = null,
        sessionInvalidated: MutableSharedFlow<Long> = MutableSharedFlow(),
        printConfigRepository: com.avoqado.pos.printing.routing.PrintConfigRepository =
            mockk<com.avoqado.pos.printing.routing.PrintConfigRepository>(relaxed = true) {
                every { config } returns MutableStateFlow(com.avoqado.pos.printing.routing.PrintConfig())
            },
        configurarSesion: SecureStorage.() -> Unit = {},
        storageReal: SecureStorage? = null,
        resolverReal: com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta? = null,
        movimientosDeCaja: Int = 0,
        /** D40: se llama cada vez que `AppState` pide recontar la cola del cajón. */
        alRecontarCaja: () -> Unit = {},
        savedCartsRepository: com.avoqado.pos.pos.data.SavedCartsRepository? = null,
        modo: MutableStateFlow<PosMode> = MutableStateFlow(PosMode.RETAIL),
        planManager: PlanManager = mockk(relaxed = true),
        /** D34: cobros fallidos sin revisar (lo que `blockingWorkCount` suma y `sinEnviarCount` no). */
        cobrosRechazados: Int = 0,
        /** D34: ¿quien está puede «Marcar resuelta»? */
        puedeResolver: Boolean = false,
        /** D52: lo que frena de OTRAS sucursales, por sucursal (también suma en `blockingWorkCount`). */
        deOtrasSucursales: Map<String, Int> = emptyMap(),
        /** D52 (a): los cobros y la cola de mesas de verdad (sobre sus DAO), en vez de los de mentira. */
        pagosReales: PaymentSyncService? = null,
        colaReal: SyncOutbox? = null,
        serviceCoursesRepository: com.avoqado.pos.tables.data.ServiceCoursesRepository? = null,
        /** R5#2: filas de `cobros_en_maquina` sin subir o en duda de la sucursal activa. */
        cobrosEnMaquina: Int = 0,
        /** D17: si viene, el arranque espera aquí (renovación del token) antes de pedir `/settings`. */
        reparacion: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        avisosDeCambio: com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa? = null,
        colaDeChecadas: com.avoqado.pos.timeclock.data.ColaDeChecadas? = null,
        payLaterQueue: com.avoqado.pos.payment.data.PayLaterQueue? = null,
        cancelacionDeCobro: com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator? = null,
    ): AppState {
        val secureStorage = storageReal ?: mockk<SecureStorage>(relaxed = true) {
            every { isLoggedIn } returns true
            every { venueId } returns "venue-atole"
            every { reservationsEnabled } returns false
            every { this@mockk.sessionInvalidated } returns sessionInvalidated
            every { generacionDeSesion } returns MutableStateFlow(0L)
            // D4: por defecto nadie entra ni sale a media prueba (la sesión sigue siendo la de su sello).
            every { siSigueLaGeneracion(any(), any()) } answers { secondArg<() -> Unit>().invoke(); true }
            every { clearSessionSiSigueLaGeneracion(any()) } answers { clearSession(); true }
            configurarSesion()
        }
        val authRepository = mockk<AuthRepository>(relaxed = true) {
            coEvery { repairCurrentVenueBinding() } coAnswers {
                reparacion?.await()
                onRepair()
                repairResult
            }
        }
        val paymentSyncService = pagosReales ?: mockk<PaymentSyncService>(relaxed = true) {
            every { pendingCount } returns MutableStateFlow(0)
            every { failedCount } returns MutableStateFlow(0)
            every { start() } answers { onPaymentStart() }
            coEvery { blockingWorkCount() } returns cobrosRechazados + deOtrasSucursales.values.sum()
            coEvery { porRevisarCount() } returns cobrosRechazados
            coEvery { porRevisarDeLaSucursal(any()) } returns cobrosRechazados
            coEvery { frenoPorSucursal(any()) } returns PaymentSyncService.FrenoPorSucursal(cobrosRechazados, deOtrasSucursales)
            coEvery { sinEnviarCount() } returns 0
        }
        val syncOutbox = colaReal ?: mockk<SyncOutbox>(relaxed = true) {
            every { pendingCount } returns MutableStateFlow(0)
            every { rejectedCount } returns MutableStateFlow(0)
            every { start("venue-atole") } answers { onOutboxStart() }
        }
        val reservationRepository = mockk<ReservationRepository>(relaxed = true) {
            every { quarantinedCount } returns MutableStateFlow(0)
        }
        val posModeManager = mockk<PosModeManager>(relaxed = true) {
            every { currentMode } returns modo
        }
        val tpvSettingsRepository = tpvSettingsRepository ?: mockk<TpvSettingsRepository>(relaxed = true) {
            every { terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings.DEFAULT)
            coEvery { refreshSettings() } coAnswers { onSettingsRefresh() }
        }
        val connectivityMonitor = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isConnected } returns connected
            every { isServerReachable } returns reachable
        }
        val inventorySync = mockk<InventoryCountSyncCoordinator>(relaxed = true) {
            every { start(any()) } answers { onInventoryStart() }
            every { stop() } answers { onInventoryStop() }
            every { blockingWorkCount() } returns 0
        }

        val plantilla = AppState(
            secureStorage = secureStorage,
            authRepository = authRepository,
            timeEntryRepository = mockk<TimeEntryRepository>(relaxed = true),
            roleManager = mockk<RoleManager>(relaxed = true) { every { canResolveQuarantine } returns puedeResolver },
            planManager = planManager,
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = paymentSyncService,
            comandasPendientesStore = mockk(relaxed = true),
            replayDeComandas = mockk(relaxed = true),
            syncOutbox = syncOutbox,
            reservationRepository = reservationRepository,
            tableSyncCoordinator = mockk<TableSyncCoordinator>(relaxed = true) {
                every { start() } answers { onTableStart() }
            },
            posModeManager = posModeManager,
            inventoryCountSyncCoordinator = inventorySync,
            cashDrawerRepository = mockk<com.avoqado.pos.cashdrawer.data.CashDrawerRepository>(relaxed = true) {
                every { estadoDeLosCobros } returns MutableStateFlow(
                    com.avoqado.pos.cashdrawer.data.EstadoDeLosCobros.LIBRES,
                )
                every { cierreEsperaVentas } returns MutableStateFlow(0)
                every { movimientosSinSubir(any()) } returns movimientosDeCaja
                every { movimientosPorSubir } returns MutableStateFlow(movimientosDeCaja)
                every { recontarMovimientosPorSubir() } answers { alRecontarCaja() }
            },
            venueSwitchState = mockk<VenueSwitchState>(relaxed = true),
            connectivityMonitor = connectivityMonitor,
            printConfigRepository = printConfigRepository,
            savedCartsRepository = savedCartsRepository,
            serviceCoursesRepository = serviceCoursesRepository,
            cobrosEnMaquinaDao = mockk<com.avoqado.pos.maquina.CobroEnMaquinaDao> {
                coEvery { pendientes(any()) } returns cobrosEnMaquina
            },
            avisosDeCambioDeMesa = avisosDeCambio,
            colaDeChecadas = colaDeChecadas,
            payLaterQueue = payLaterQueue,
            cancelacionDeCobro = cancelacionDeCobro,
        )
        if (resolverReal == null) return plantilla
        // La fábrica generada ejecuta también la inyección de miembros de Hilt.
        val factory = Class.forName("com.avoqado.pos.auth.presentation.AppState_Factory")
        val crear = factory.methods.single { it.name == "create" }
        val providers = crear.genericParameterTypes.map { provider ->
            val tipo = (provider as java.lang.reflect.ParameterizedType).actualTypeArguments.single() as Class<*>
            val valor = when (tipo) {
                com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta::class.java -> resolverReal
                ConnectivityMonitor::class.java -> connectivityMonitor
                com.avoqado.pos.cashdrawer.data.CashDrawerRepository::class.java -> mockk<com.avoqado.pos.cashdrawer.data.CashDrawerRepository>(relaxed = true) {
                    every { estadoDeLosCobros } returns MutableStateFlow(com.avoqado.pos.cashdrawer.data.EstadoDeLosCobros.LIBRES)
                    every { movimientosPorSubir } returns MutableStateFlow(0)
                }
                else -> AppState::class.java.declaredFields.firstOrNull { it.type == tipo }
                    ?.let { runCatching { it.isAccessible = true; it.get(plantilla) }.getOrNull() }
                    ?: io.mockk.mockkClass(tipo.kotlin, relaxed = true)
            }
            dagger.internal.Provider<Any> { valor }
        }.toTypedArray()
        return (factory.getMethod("get").invoke(crear.invoke(null, *providers)) as AppState).also {
            androidx.lifecycle.ViewModelStore().apply { put("plantilla", plantilla); clear() }
        }
    }

    /**
     * Etapa 3 del KDS (3.4): la config de impresión se precarga al arrancar (la GUARDADA si no hay red), para que la
     * banda de «Sin conexión» diga qué estaciones salen en papel desde el primer minuto, no desde la primera comanda.
     */
    @Test
    fun `P1 al arrancar precarga la config de impresion sin esperar a la red`() {
        val printConfig = mockk<com.avoqado.pos.printing.routing.PrintConfigRepository>(relaxed = true) {
            every { config } returns MutableStateFlow(com.avoqado.pos.printing.routing.PrintConfig())
        }

        createAppState(
            repairResult = true,
            onRepair = {},
            onPaymentStart = {},
            onInventoryStart = {},
            onOutboxStart = {},
            printConfigRepository = printConfig,
        )

        // atLeast(1), no exactly(1): startOfflineOutbox() YA se invoca dos veces al arrancar (init
        // directo + refreshPlanAndSettings -> refreshTabs -> startOfflineOutbox), algo previo a esta
        // tarea (ver AppState.kt) — exactly(1) es un falso rojo. atLeast(1) con los args exactos sigue
        // cayendo si la precarga se quita.
        io.mockk.coVerify(atLeast = 1) { printConfig.refreshConTope("venue-atole", 0L) }
    }

    /** Etapa 3 del KDS (3.5, D11): en la tablet que ES la pantalla la banda no dice lo del papel; la racha se dice con o sin red. */
    @Test
    fun `P1 con el receptor vivo la banda calla lo del papel, y tras 3 sin acuse dice que la pantalla no se alcanza`() {
        val barra = StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true)
        val printConfig = mockk<com.avoqado.pos.printing.routing.PrintConfigRepository>(relaxed = true) {
            every { config } returns MutableStateFlow(com.avoqado.pos.printing.routing.PrintConfig(stations = listOf(barra)))
        }
        val receptorActivo = MutableStateFlow(false)
        val racha = RachaSinAcuse()
        val transporte = mockk<TransporteLan>(relaxed = true) {
            every { this@mockk.receptorActivo } returns receptorActivo
            every { this@mockk.racha } returns racha
        }
        val appState = createAppState(repairResult = true, onRepair = {}, onPaymentStart = {}, onInventoryStart = {}, onOutboxStart = {}, printConfigRepository = printConfig)
        appState.transporteLan = transporte
        val guardadas = MutableStateFlow(emptyList<com.avoqado.pos.printing.data.model.SavedPrinter>())
        appState.printerService = mockk { every { savedPrinters } returns guardadas }

        // Con tope: si la banda nunca llega al texto esperado, la prueba falla en vez de colgar la corrida entera.
        runBlocking {
            withTimeout(10_000) {
                // hz:74e85c6b:D2: sin ninguna impresora no salen en papel: la banda no lo dice.
                assertEquals(null, kotlinx.coroutines.withTimeoutOrNull(500) { appState.avisoDeCocinaSinRed.first { it != null } })
                guardadas.value = listOf(com.avoqado.pos.printing.data.model.SavedPrinter(id = "r", name = "Recibos", connectionType = "wifi", address = "192.168.1.60", roles = listOf("receipt")))
                assertEquals("Las comandas de Barra salen en papel si la pantalla no contesta", appState.avisoDeCocinaSinRed.first { it != null })
                receptorActivo.value = true
                assertEquals(null, appState.avisoDeCocinaSinRed.first { it == null })
                repeat(3) { racha.registrar(setOf("st_barra"), emptySet()) }
                assertEquals("La pantalla de Barra no se alcanza por el WiFi", appState.avisoDeRacha.first { it != null })
            }
        }
    }

    @Test fun `R6 Hilt real recupera al entrar y cambiar negocio con red arriba sin duplicar callbacks`() = runBlocking {
        val prefs = com.avoqado.pos.giftcards.SolicitudesDeTarjetaTest.Preferencias()
        val storage = prefs.almacen()
        SecureStorage::class.java.getDeclaredField("sessionInvalidated").apply { isAccessible = true }
            .set(storage, SecureStorage::class.java.getDeclaredField("_sessionInvalidated").apply { isAccessible = true }.get(storage))
        val preferencias = SecureStorage::class.java.getDeclaredField("prefs").apply { isAccessible = true }.get(storage) as android.content.SharedPreferences
        every { preferencias.getBoolean(any(), any()) } answers { secondArg() }
        val store = com.avoqado.pos.giftcards.data.SolicitudesDeTarjetaStore(storage)
        for (venue in listOf("a", "b")) org.junit.Assert.assertTrue(store.guardar(com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta(
            tipo = "GIFT_CARD_SALE", llave = "k-$venue", venueId = venue, creadaEn = 1, orderId = "o-$venue", cuerpo = "{}")))
        val red = mockk<ConnectivityMonitor> {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
        }
        val repo = mockk<com.avoqado.pos.giftcards.data.GiftCardsRepository>()
        val consultas = java.util.concurrent.CopyOnWriteArrayList<String>()
        io.mockk.coEvery { repo.cuenta(any(), any()) } coAnswers {
            consultas += firstArg<String>()
            com.avoqado.pos.giftcards.data.Respuesta.Ok(com.avoqado.pos.giftcards.data.CuentaDeTarjetas(
                secondArg(), "n", 500.0, "PENDING", "CONFIRMED", sobres = listOf(
                    com.avoqado.pos.giftcards.data.SobreDeLaCuenta("g", "1234", 500.0, 500.0, "ACTIVE", deliveryChannel = "PRINTED",
                        usada = false, puedeReenviar = false, puedeCambiarDestino = false, puedeRevelar = false)),
                cancel = com.avoqado.pos.giftcards.data.Cancelacion(true)))
        }
        val resolver = com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta(repo, store, storage, red)
        val app = createAppState(true, {}, {}, {}, onOutboxStart = {}, storageReal = storage, resolverReal = resolver)
        val vms = androidx.lifecycle.ViewModelStore().apply { put("r6", app) }
        try {
        org.junit.Assert.assertSame(resolver, app.solicitudesDeTarjeta)
        resolver.resolverAhora()
        assertEquals(emptyList<String>(), consultas)

        storage.userId = "ana"; storage.accessToken = "test-token"; storage.venueId = "a"
        app.onLoginSuccess() // Incluye notify + refreshTabs: un solo contexto, no dos pasadas.
        val a = kotlinx.coroutines.withTimeoutOrNull(1500) { resolver.ventasListas.first { it == listOf("k-a") } }
        assertEquals("El callback real de login debe despertar sin cambiar la red", listOf("k-a"), a)
        storage.venueId = "b"
        app.refreshTabs()
        val b = kotlinx.coroutines.withTimeoutOrNull(1500) { resolver.ventasListas.first { it == listOf("k-b") } }
        assertEquals(listOf("k-b"), b)
        assertEquals(listOf("a", "b"), consultas.toList())
        app.onLogout()
        assertEquals(emptyList<String>(), resolver.ventasListas.value)
        assertEquals(listOf("a", "b"), consultas.toList())
        } finally { vms.clear() }
    }

    @Test fun `R6 invalidar sesion limpia ventas listas aunque las preferencias aun tengan identidad`() = runBlocking {
        val prefs = com.avoqado.pos.giftcards.SolicitudesDeTarjetaTest.Preferencias().apply {
            values["venueId"] = "a"; values["accessToken"] = "fixture-con-sesion"
        }
        val storage = prefs.almacen()
        val store = com.avoqado.pos.giftcards.data.SolicitudesDeTarjetaStore(storage)
        org.junit.Assert.assertTrue(store.guardar(com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta(
            tipo = "GIFT_CARD_SALE", llave = "k", venueId = "a", creadaEn = 1, orderId = "o", cuerpo = "{}")))
        val repo = mockk<com.avoqado.pos.giftcards.data.GiftCardsRepository>()
        io.mockk.coEvery { repo.cuenta(any(), any()) } returns com.avoqado.pos.giftcards.data.Respuesta.Ok(
            com.avoqado.pos.giftcards.data.CuentaDeTarjetas("o", "n", 500.0, "PENDING", "CONFIRMED", sobres = listOf(
                com.avoqado.pos.giftcards.data.SobreDeLaCuenta("g", "1234", 500.0, 500.0, "ACTIVE", deliveryChannel = "PRINTED",
                    usada = false, puedeReenviar = false, puedeCambiarDestino = false, puedeRevelar = false)), cancel = com.avoqado.pos.giftcards.data.Cancelacion(true)))
        val red = mockk<ConnectivityMonitor> {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
        }
        val resolver = com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta(repo, store, storage, red)
        resolver.resolverAhora()
        assertEquals(listOf("k"), resolver.ventasListas.value)
        resolver.onSessionChanged(false)
        assertEquals("No conservar una lista accionable tras invalidar", emptyList<String>(), resolver.ventasListas.value)
    }
}
