package com.avoqado.pos.auth.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.core.data.lan.RachaSinAcuse
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.EnCamino
import com.avoqado.pos.navigation.PestanasAbiertas
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.InventoryCountSyncCoordinator
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.settings.domain.VenueSwitchState
import com.avoqado.pos.tables.data.TableSyncCoordinator
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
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
import org.junit.Rule
import org.junit.Test


import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.tables.data.TableServiceRepository
import org.junit.Assert.*
@OptIn(ExperimentalCoroutinesApi::class)
class TableSessionAuthBoundaryTest {
    @get:Rule val mainDispatcherRule = MainDispatcherRule()
    private val invalidated = MutableSharedFlow<Long>(extraBufferCapacity = 1)
    private var user = "staff-a"
    private var venue = "venue-atole"
    private val storage = mockk<SecureStorage>(relaxed = true).also { m ->
        val it = m
        every { it.userId } answers { user }
        every { it.venueId } answers { venue }
        every { it.isLoggedIn } returns true
        every { it.reservationsEnabled } returns false
        every { it.sessionInvalidated } returns invalidated
        every { it.generacionDeSesion } returns MutableStateFlow(0L)
        every { it.siSigueLaGeneracion(any(), any()) } answers { secondArg<() -> Unit>().invoke(); true }
        every { it.clearSessionSiSigueLaGeneracion(any()) } answers { m.clearSession(); true }
    }
    private val session = TableSession()
    private val tableCoordinator = io.mockk.spyk(TableSyncCoordinator(mockk<SyncOutbox>(relaxed = true), session,
        mockk<TableServiceRepository>(relaxed = true), storage, mockk<SyncIntentDao>(relaxed = true))).also {
        val ownedCoordinator = it
        every { ownedCoordinator.start() } answers { ownedCoordinator.onSessionChanged() }
    }
    private fun parked() {
        session.start(TableSession.Active("t", "5", null, "o", "LOCAL", 1, 0, TableSession.Mode.ORDERING,
            isProvisional = true, valorRondasSinRedCents = 11000), venue)
        assertTrue(session.estacionar(venue, session.current()!!))
    }
    private fun restore() = requireNotNull(session.abrirDesdePiso(venue, TableSession.Active("t", "5", null, "o", "LOCAL", 1, 0,
        TableSession.Mode.ORDERING, isProvisional = true, saldoSinRedConocido = false)))
    @Test fun `refreshTabs real conserva memoria si identidad no cambio y elimina al cambiar venue usuario`() = runTest {
        val app = createAppState(storage, tableCoordinator, true, {}, {}, {}, onOutboxStart = {})
        try {
            advanceUntilIdle(); parked(); app.refreshTabs(); advanceUntilIdle()
            assertEquals(11000, restore().valorRondasSinRedCents)
            parked(); venue = "venue-other"; app.refreshTabs(); advanceUntilIdle()
            assertFalse(restore().saldoSinRedConocido)
            parked(); user = "staff-b"; app.refreshTabs(); advanceUntilIdle()
            assertFalse(restore().saldoSinRedConocido)
        } finally { app.viewModelScope.cancel() }
    }
    /** hz:dcc82294:D4: sin SERVIDOR, renovar el token tarda; la mesa abierta en ese rato se cerraba y su envío no se guardaba. */
    @Test fun `la mesa abierta mientras se renueva el token al abrir la app sigue abierta y es de la misma persona`() = runTest {
        var alTocar = -1L
        val app = createAppState(storage, tableCoordinator, true, onRepair = {
            session.start(TableSession.Active("t", "5", null, "o", "ORD-1", 1, 0, TableSession.Mode.ORDERING), venue)
            alTocar = session.contextoActual()
        }, onPaymentStart = {}, onInventoryStart = {}, onOutboxStart = {})
        try {
            advanceUntilIdle()
            assertEquals("o", session.current()?.orderId)
            assertEquals(alTocar, session.contextoActual())
        } finally { app.viewModelScope.cancel() }
    }
    @Test fun `logout real y invalidacion reactiva limpian parking aun con preferencias viejas`() = runTest {
        val app = createAppState(storage, tableCoordinator, true, {}, {}, {}, onOutboxStart = {})
        try {
            advanceUntilIdle(); parked(); app.onLogout(); advanceUntilIdle()
            assertFalse(restore().saldoSinRedConocido)
            parked(); invalidated.emit(1L); runCurrent()
            // El flow puede emitirse ANTES de clearSession; no dependemos de que getter ya sea nil.
            assertFalse(restore().saldoSinRedConocido)
        } finally { app.viewModelScope.cancel() }
    }
    /** hz:7f6c365e:D4: el registro del aparato sale en cuanto entra otra persona; contarlo dejaba viva un minuto más la pantalla de quien se fue. */
    @Test fun `lo que manda la sesion nueva no cuenta como algo a medias de quien se fue y lo que ya iba en camino si`() = runTest {
        val app = createAppState(storage, tableCoordinator, true, {}, {}, {}, onOutboxStart = {})
        try {
            advanceUntilIdle()
            app.refreshTabs()
            EnCamino.contar { assertEquals(PestanasAbiertas.Habia.NADA, app.loQueHabia()) }

            EnCamino.contar { app.refreshTabs() }
            assertEquals(PestanasAbiertas.Habia.ALGO_EN_CAMINO, app.loQueHabia())
            // La nota se usa una vez: si la pantalla se rehace por otra cosa (el modo, la terminal), se mira en ese momento.
            assertEquals(PestanasAbiertas.Habia.NADA, app.loQueHabia())
        } finally { app.viewModelScope.cancel() }
    }
    @Test fun `al cerrarse la sesión del aparato se vacían lista y cajita y el secreto se queda`() = runTest {
        // hz:45c542ef:D1: la lista y los PINs no sobreviven a la sesión del aparato; la activación de la caja sí.
        val almacen = com.avoqado.pos.dactilar.AlmacenEnMemoria().apply {
            escribir(com.avoqado.pos.dactilar.LlavesDactilares.lista(venue), "lista")
            escribir(com.avoqado.pos.dactilar.LlavesDactilares.pines(venue), "pines")
            escribir(com.avoqado.pos.dactilar.LlavesDactilares.caja(venue), "secreto")
        }
        val sincronizador = mockk<com.avoqado.pos.dactilar.SincronizadorDeHuellas>(relaxed = true)
        val app = createAppState(storage, tableCoordinator, true, {}, {}, {}, onOutboxStart = {},
            sincronizadorDeHuellas = sincronizador, almacenDactilar = almacen)
        try {
            advanceUntilIdle()
            io.mockk.verify { sincronizador.arrancar(venue) }

            invalidated.emit(1L); runCurrent()

            io.mockk.verify { sincronizador.detener() }
            // Hasta que la sesión se da por cerrada, no sólo la lista vacía: lo que sigue al vaciado vuelve al hilo de pantalla, y si la
            // prueba ya terminó (su `resetMain`) cae en la siguiente (ola E).
            esperar("se cierra la sesión") { !app.isLoggedIn.value }
            assertNull(almacen.leer(com.avoqado.pos.dactilar.LlavesDactilares.lista(venue)))
            assertNull(almacen.leer(com.avoqado.pos.dactilar.LlavesDactilares.pines(venue)))
            assertEquals("secreto", almacen.leer(com.avoqado.pos.dactilar.LlavesDactilares.caja(venue)))
            // Revisión final, menor 4: en ANDROID ese aviso llega en el hilo de pantalla, y vaciar el archivo cifrado tarda.
            assertNotSame("se vació en el hilo del aviso", Thread.currentThread(), almacen.hiloDelVaciado)
        } finally { app.viewModelScope.cancel() }
    }
    @Test fun `al arrancar sin sesión del aparato se vacían lista y cajita y el secreto se queda`() = runTest {
        // Codex windows r1 #5: «Cerrar sesión» guardó el cierre y el proceso murió antes de vaciar el almacén de huellas.
        every { storage.isLoggedIn } returns false
        val almacen = com.avoqado.pos.dactilar.AlmacenEnMemoria().apply {
            escribir(com.avoqado.pos.dactilar.LlavesDactilares.lista(venue), "lista")
            escribir(com.avoqado.pos.dactilar.LlavesDactilares.pines(venue), "pines")
            escribir(com.avoqado.pos.dactilar.LlavesDactilares.caja(venue), "secreto")
        }
        val app = createAppState(storage, tableCoordinator, true, {}, {}, {}, onOutboxStart = {}, almacenDactilar = almacen)
        try {
            esperar("se vacía al arrancar") { almacen.leer(com.avoqado.pos.dactilar.LlavesDactilares.lista(venue)) == null }
            assertNull(almacen.leer(com.avoqado.pos.dactilar.LlavesDactilares.pines(venue)))
            assertEquals("secreto", almacen.leer(com.avoqado.pos.dactilar.LlavesDactilares.caja(venue)))
            assertNotSame("no en el hilo de pantalla", Thread.currentThread(), almacen.hiloDelVaciado)
        } finally { app.viewModelScope.cancel() }
    }
    @Test fun `un cierre cuyo vaciado de huellas tarda no saca a quien entró mientras tanto`() = runTest {
        // Codex windows r2 #5: la cajera cierra sesión, el gerente entra mientras el vaciado anterior sigue esperando el archivo, y al
        // terminar el vaciado la pantalla de entrada volvía a salir aunque el SERVIDOR ya aceptó al gerente.
        var generacion = 1L
        every { storage.siSigueLaGeneracion(any(), any()) } answers {
            if (firstArg<Long>() != generacion) false else { secondArg<() -> Unit>().invoke(); true }
        }
        val soltar = java.util.concurrent.CountDownLatch(1)
        val vaciado = java.util.concurrent.CountDownLatch(1)
        val base = com.avoqado.pos.dactilar.AlmacenEnMemoria()
        val lento = object : com.avoqado.pos.dactilar.AlmacenDactilar by base {
            override fun vaciar() {
                soltar.await(5, java.util.concurrent.TimeUnit.SECONDS)   // el archivo, ocupado
                base.vaciar()
                vaciado.countDown()
            }
        }
        val app = createAppState(storage, tableCoordinator, true, {}, {}, {}, onOutboxStart = {}, almacenDactilar = lento)
        try {
            advanceUntilIdle()
            invalidated.emit(1L); runCurrent()   // el cierre de la cajera: el vaciado espera el archivo
            generacion = 2L                       // entra el gerente (instalar su sesión sube la generación)

            soltar.countDown()
            assertTrue(vaciado.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val limite = System.currentTimeMillis() + 1_000
            while (System.currentTimeMillis() < limite) { runCurrent(); Thread.sleep(5) }   // que el aviso termine en pantalla

            assertTrue("el gerente sigue dentro", app.isLoggedIn.value)
        } finally { app.viewModelScope.cancel() }
    }
    /** Lo del almacén de huellas corre fuera del hilo de pantalla: se espera con el reloj de verdad. */
    private fun esperar(que: String, condicion: () -> Boolean) {
        val limite = System.currentTimeMillis() + 5_000
        while (!condicion()) {
            if (System.currentTimeMillis() > limite) throw AssertionError("No pasó en 5 s: $que")
            Thread.sleep(5)
        }
    }
    private fun createAppState(
        ownedStorage: SecureStorage,
        tableCoordinator: TableSyncCoordinator,
        repairResult: Boolean,
        onRepair: () -> Unit,
        onPaymentStart: () -> Unit,
        onInventoryStart: () -> Unit,
        onInventoryStop: () -> Unit = {},
        onOutboxStart: () -> Unit,
        connected: MutableStateFlow<Boolean> = MutableStateFlow(true),
        onSettingsRefresh: () -> Unit = {},
        printConfigRepository: com.avoqado.pos.printing.routing.PrintConfigRepository =
            mockk<com.avoqado.pos.printing.routing.PrintConfigRepository>(relaxed = true) {
                every { config } returns MutableStateFlow(com.avoqado.pos.printing.routing.PrintConfig())
            },
        sincronizadorDeHuellas: com.avoqado.pos.dactilar.SincronizadorDeHuellas? = null,
        almacenDactilar: com.avoqado.pos.dactilar.AlmacenDactilar? = null,
    ): AppState {
        val secureStorage = ownedStorage
        val authRepository = mockk<AuthRepository>(relaxed = true) {
            coEvery { repairCurrentVenueBinding() } coAnswers {
                onRepair()
                repairResult
            }
        }
        val paymentSyncService = mockk<PaymentSyncService>(relaxed = true) {
            every { pendingCount } returns MutableStateFlow(0)
            every { failedCount } returns MutableStateFlow(0)
            every { start() } answers { onPaymentStart() }
        }
        val syncOutbox = mockk<SyncOutbox>(relaxed = true) {
            every { pendingCount } returns MutableStateFlow(0)
            every { rejectedCount } returns MutableStateFlow(0)
            every { start("venue-atole") } answers { onOutboxStart() }
        }
        val reservationRepository = mockk<ReservationRepository>(relaxed = true) {
            every { quarantinedCount } returns MutableStateFlow(0)
        }
        val posModeManager = mockk<PosModeManager>(relaxed = true) {
            every { currentMode } returns MutableStateFlow(PosMode.RETAIL)
        }
        val tpvSettingsRepository = mockk<TpvSettingsRepository>(relaxed = true) {
            every { terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings.DEFAULT)
            coEvery { refreshSettings() } coAnswers { onSettingsRefresh() }
        }
        val connectivityMonitor = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isConnected } returns connected
            every { isServerReachable } returns MutableStateFlow(true)
        }
        val inventorySync = mockk<InventoryCountSyncCoordinator>(relaxed = true) {
            every { start(any()) } answers { onInventoryStart() }
            every { stop() } answers { onInventoryStop() }
            every { blockingWorkCount() } returns 0
        }

        return AppState(
            secureStorage = secureStorage,
            authRepository = authRepository,
            timeEntryRepository = mockk<TimeEntryRepository>(relaxed = true),
            roleManager = mockk<RoleManager>(relaxed = true),
            planManager = mockk<PlanManager>(relaxed = true),
            tpvSettingsRepository = tpvSettingsRepository,
            paymentSyncService = paymentSyncService,
            comandasPendientesStore = mockk(relaxed = true),
            replayDeComandas = mockk(relaxed = true),
            syncOutbox = syncOutbox,
            reservationRepository = reservationRepository,
            tableSyncCoordinator = tableCoordinator,
            posModeManager = posModeManager,
            inventoryCountSyncCoordinator = inventorySync,
            cashDrawerRepository = mockk<com.avoqado.pos.cashdrawer.data.CashDrawerRepository>(relaxed = true) {
                every { estadoDeLosCobros } returns MutableStateFlow(
                    com.avoqado.pos.cashdrawer.data.EstadoDeLosCobros.LIBRES,
                )
                every { cierreEsperaVentas } returns MutableStateFlow(0)
                every { movimientosPorSubir } returns MutableStateFlow(0)
            },
            venueSwitchState = VenueSwitchState(),
            connectivityMonitor = connectivityMonitor,
            printConfigRepository = printConfigRepository,
            sincronizadorDeHuellas = sincronizadorDeHuellas,
            almacenDactilar = almacenDactilar,
        )
    }

}
