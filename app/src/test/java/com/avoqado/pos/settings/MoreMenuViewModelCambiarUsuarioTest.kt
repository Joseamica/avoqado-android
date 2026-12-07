package com.avoqado.pos.settings

import android.content.Context
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.auth.data.SwitchUserResult
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.payment.Q16PrecioCapturadoTest
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * D28 (recorrido B3, 12-nov): el cambio de usuario por PIN decía «Hay 1 operación sin enviar. Espera a que se sincronice…» con
 * una operación que el SERVIDOR ya había rechazado. Lo rechazado no sale solo y sólo un gerente lo resuelve EN LA SESIÓN
 * abierta, así que el mesero quedaba trabado sin poder dejar entrar al gerente.
 *
 * El freno cuenta sólo lo que de verdad falta enviar (sin enviar, en vuelo, retenido). Lo rechazado se queda en «Operaciones
 * por revisar» a nombre de quien lo hizo: no vuelve a salir solo, y el reintento del gerente lleva al autor original.
 * Cerrar sesión y cambiar de sucursal siguen contándolo (sin cambio).
 */
class MoreMenuViewModelCambiarUsuarioTest {

    @get:Rule
    val mainRule = MainDispatcherRule()

    private val venue = Q16PrecioCapturadoTest.VENUE
    private val storage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns venue }
    private val auth = mockk<AuthRepository>(relaxed = true) {
        coEvery { switchUser(any()) } returns SwitchUserResult.Error("PIN incorrecto")
    }
    private val dao = mockk<SyncIntentDao>(relaxed = true)

    /** La cola de mesas de verdad, sobre un DAO que sólo contesta los conteos. */
    private fun cola(pendientes: Int = 0, retenidas: Int = 0, rechazadas: Int = 0): SyncOutbox {
        coEvery { dao.pendingCount(venue) } returns pendientes
        coEvery { dao.heldCount(venue) } returns retenidas
        coEvery { dao.rejectedCount(venue) } returns rechazadas
        return SyncOutbox(dao, mockk(relaxed = true), mockk(relaxed = true), storage, mockk(relaxed = true),
            mockk<Context>(relaxed = true), mockk(relaxed = true))
    }

    private fun cobrosSinNada(f: Q16PrecioCapturadoTest.Fixture) {
        coEvery { f.dao.getUnsyncedPayments() } returns emptyList()
        coEvery { f.dao.getFailedPayments() } returns emptyList()
        coEvery { f.dao.enVueloCount() } returns 0
    }

    private fun cobroFallido() = PendingPaymentEntity(
        "cobro-rechazado", venue, "mesero-que-cobro", 2_500, 0, "CASH", "FAST", syncStatus = "FAILED", lastError = "Error 400",
    )

    @Test
    fun `P1 con solo una operacion de mesa rechazada si se cambia de usuario`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val vm = construir(cola(rechazadas = 1), f.service)

            vm.switchUser("1234")

            coVerify(exactly = 1) { auth.switchUser("1234") }
        }
    }

    @Test
    fun `P1 con solo un cobro rechazado por revisar si se cambia de usuario`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { f.dao.getFailedPayments() } returns listOf(cobroFallido())
            val vm = construir(cola(), f.service)

            vm.switchUser("1234")

            coVerify(exactly = 1) { auth.switchUser("1234") }
        }
    }

    @Test
    fun `P1 una ronda sin enviar sigue frenando el cambio con el aviso de siempre`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val vm = construir(cola(pendientes = 1, rechazadas = 1), f.service)

            val resultado = vm.switchUser("1234")

            coVerify(exactly = 0) { auth.switchUser(any()) }
            assertEquals(
                "Hay 1 operación sin enviar. Espera a que se sincronice antes de cambiar de usuario.",
                (resultado as? SwitchUserResult.Error)?.message,
            )
        }
    }

    @Test
    fun `P1 una ronda en vuelo y un cobro en vuelo siguen frenando el cambio`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { f.dao.enVueloCount() } returns 1
            coEvery { f.cash.enVueloQueSeResuelveSolo() } returns 1 // D53: el de un flujo vivo (o que el barrido da por cobrado)
            coEvery { f.dao.getFailedPayments() } returns listOf(cobroFallido())
            val vm = construir(cola(retenidas = 1), f.service)

            val resultado = vm.switchUser("1234")

            coVerify(exactly = 0) { auth.switchUser(any()) }
            assertEquals(
                "Hay 2 operaciones sin enviar. Espera a que se sincronicen antes de cambiar de usuario.",
                (resultado as? SwitchUserResult.Error)?.message,
            )
        }
    }

    /**
     * D53: un «Ya pagó de otra forma» que quedó a medias (la app murió con el POST en vuelo) espera a una PERSONA: el barrido no lo da por
     * cobrado (podría ser una venta que la cajera ya cobró de otra forma). No sale solo, así que no frena el relevo: el gerente tiene que
     * poder entrar a resolverlo. Cerrar sesión sí lo sigue contando.
     */
    @Test
    fun `P1 D53 un cobro de otra forma a medias no frena el cambio de usuario`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { f.dao.enVueloCount() } returns 1
            coEvery { f.cash.enVueloQueSeResuelveSolo() } returns 0
            val vm = construir(cola(), f.service)

            vm.switchUser("1234")

            coVerify(exactly = 1) { auth.switchUser("1234") }
            assertEquals("cerrar sesión lo sigue contando", 1, f.service.blockingWorkCount())
        }
    }

    @Test
    fun `P1 cambiar de sucursal frena con un cambio de reserva guardado sin red`() = runTest {
        // hz:ea4f509b:D6 (Codex r1 #2 y r2): la fila no guarda su sucursal; cambiar la mandaba a la otra («No se encontró…»).
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val fila = com.avoqado.pos.reservations.data.PendingReservationActionEntity(
                rowId = 1, reservationId = "r1", action = "UPDATE", payloadJson = "{}",
            )
            val vm = construir(cola(), f.service, filasDeReservas = listOf(fila))

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))

            coVerify(exactly = 0) { auth.switchVenue(any()) }
            assertEquals(
                "Sin conexión: hay 1 cambio de reservas por subir. Se sube solo al volver el internet; toca «Reintentar» para subirlo y cambiar de establecimiento.",
                vm.sessionGuardMessage.value,
            )
            assertTrue(vm.puedeReintentarSalida.value)
        }
    }

    @Test
    fun `P1 cambiar de sucursal sube primero lo de reservas y cambia si ya subio`() = runTest {
        // hz:ea4f509b:D6 (founder, 7-dic: «Subir primero y luego salir»).
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            var filas = listOf(
                com.avoqado.pos.reservations.data.PendingReservationActionEntity(
                    rowId = 1, reservationId = "r1", action = "UPDATE", payloadJson = "{}",
                ),
            )
            val retrier = mockk<com.avoqado.pos.reservations.data.ReservationActionsRetrier> {
                coEvery { subirAntesDeSalir(any()) } answers { filas = emptyList(); com.avoqado.pos.reservations.data.ReservationActionsRetrier.Salida.TERMINO }
            }
            val vm = construir(cola(), f.service, leerFilas = { filas }, retrier = retrier)

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))

            coVerify(exactly = 1) { retrier.subirAntesDeSalir(any()) }
            coVerify(exactly = 1) { auth.switchVenue(any()) }
        }
    }

    @Test
    fun `P2 tocar dos veces cambiar de sucursal mientras sube lo de reservas sube una sola vez`() = runTest {
        // Codex r4 #9.
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            var filas = listOf(
                com.avoqado.pos.reservations.data.PendingReservationActionEntity(rowId = 1, reservationId = "r1", action = "CHECK_IN"),
            )
            val puerta = kotlinx.coroutines.CompletableDeferred<Unit>()
            val retrier = mockk<com.avoqado.pos.reservations.data.ReservationActionsRetrier> {
                coEvery { subirAntesDeSalir(any()) } coAnswers {
                    puerta.await(); filas = emptyList(); com.avoqado.pos.reservations.data.ReservationActionsRetrier.Salida.TERMINO
                }
            }
            val vm = construir(cola(), f.service, leerFilas = { filas }, retrier = retrier)

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))
            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))
            puerta.complete(Unit)

            coVerify(exactly = 1) { retrier.subirAntesDeSalir(any()) }
            coVerify(exactly = 1) { auth.switchVenue(any()) }
        }
    }

    @Test
    fun `P1 Reintentar vuelve a subir y cambia de sucursal cuando ya hay red`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            var filas = listOf(
                com.avoqado.pos.reservations.data.PendingReservationActionEntity(
                    rowId = 1, reservationId = "r1", action = "UPDATE", payloadJson = "{}",
                ),
            )
            var hayRed = false
            val retrier = mockk<com.avoqado.pos.reservations.data.ReservationActionsRetrier> {
                coEvery { subirAntesDeSalir(any()) } answers { if (hayRed) { filas = emptyList(); com.avoqado.pos.reservations.data.ReservationActionsRetrier.Salida.TERMINO } else com.avoqado.pos.reservations.data.ReservationActionsRetrier.Salida.SIN_RED }
            }
            val vm = construir(cola(), f.service, leerFilas = { filas }, retrier = retrier)

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))
            coVerify(exactly = 0) { auth.switchVenue(any()) }

            hayRed = true
            vm.reintentarSalida()

            coVerify(exactly = 2) { retrier.subirAntesDeSalir(any()) }
            coVerify(exactly = 1) { auth.switchVenue(any()) }
        }
    }

    /** Sin cambio: cambiar de sucursal (y cerrar sesión, misma cuenta) sigue esperando a que se resuelva lo rechazado. */
    @Test
    fun `cambiar de sucursal sigue frenando con una operacion rechazada`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val vm = construir(cola(rechazadas = 1), f.service)

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))

            coVerify(exactly = 0) { auth.switchVenue(any()) }
            // D34: el freno sigue; el texto ya no le pide «resuélvela» a quien no puede (un mesero, por default).
            assertEquals(
                "Hay 1 operación por revisar. Pídele a un gerente que la resuelva: Más › Cambiar usuario.",
                vm.sessionGuardMessage.value,
            )
        }
    }

    /** D34: lo rechazado se cuenta aparte de lo que sólo espera a la red, con la cola y los cobros de verdad. */
    @Test
    fun `P1 cambiar de sucursal con un cobro rechazado y una ronda sin enviar dice las dos cosas`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { f.dao.getFailedPayments() } returns listOf(cobroFallido())
            val vm = construir(cola(pendientes = 1), f.service, puedeResolver = true)

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))

            coVerify(exactly = 0) { auth.switchVenue(any()) }
            assertEquals(
                "Hay 2 operaciones pendientes: 1 operación por revisar y 1 más. Sincroniza o resuelve lo demás y " +
                    "resuelve lo rechazado en Ventas › Pendientes › «Otras operaciones y revisiones anteriores» antes de cambiar de establecimiento.",
                vm.sessionGuardMessage.value,
            )
        }
    }

    /**
     * D52: un cobro fallido de OTRA sucursal ya no impide cambiar de sucursal (la salida es justo ir a esa sucursal a resolverlo). El
     * freno de cambiar de sucursal sólo cuenta lo de la sucursal que se deja.
     */
    @Test
    fun `P1 D52 un cobro fallido de otra sucursal no impide cambiar a esa sucursal`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { f.dao.getFailedPayments() } returns listOf(cobroFallido().copy(venueId = "otra-sucursal"))
            val vm = construir(cola(), f.service)

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))

            coVerify(exactly = 1) { auth.switchVenue(any()) }
            assertEquals(null, vm.sessionGuardMessage.value)
        }
    }

    /** D52: lo de ESTA sucursal (y una fila vieja sin sucursal, que sale con la que esté abierta) sí frena cambiar de sucursal. */
    @Test
    fun `P1 D52 un cobro de esta sucursal o sin sucursal sigue frenando cambiar de sucursal`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { f.dao.getFailedPayments() } returns listOf(cobroFallido(), cobroFallido().copy(id = "sin-sucursal", venueId = ""))
            val vm = construir(cola(), f.service)

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))

            coVerify(exactly = 0) { auth.switchVenue(any()) }
            // La fila sin sucursal frena, pero la hoja no la enseña: queda en «lo demás».
            assertEquals(
                "Hay 2 operaciones pendientes: 1 operación por revisar y 1 más. Sincroniza o resuelve lo demás y " +
                    "pídele a un gerente que resuelva lo rechazado: Más › Cambiar usuario.",
                vm.sessionGuardMessage.value,
            )
        }
    }

    /**
     * Codex D52 r1 #1: un cobro por enviar de OTRA sucursal SÍ sigue frenando el relevo: la cola lo manda con la sesión vigente y, si quien
     * entra no tiene esa sucursal, el servidor contesta 403 y el cobro queda FAILED.
     */
    @Test
    fun `P1 D52 un cobro por enviar de otra sucursal sigue frenando cambiar de usuario`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { f.dao.getUnsyncedPayments() } returns listOf(cobroFallido().copy(id = "por-enviar", venueId = "otra-sucursal", syncStatus = "PENDING"))
            val vm = construir(cola(), f.service)

            vm.switchUser("1234")

            coVerify(exactly = 0) { auth.switchUser(any()) }
        }
    }

    /**
     * hz:52819893:D4 (Codex d3-d4 #7): A entrega el cambio, vuelve al plano sin tocar «Listo» y cambia de usuario. B no debe recibir
     * la instrucción de entregarlo otra vez: el relevo por PIN olvida los avisos como cerrar sesión. Con el PIN mal, A sigue y su aviso también.
     */
    @Test
    fun `D4 el relevo por PIN olvida los cambios por entregar de las mesas`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val avisos = com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa().apply {
                anotar(venue, "orden-1", com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa("p-1", 1_000, 4_000, 5_000))
            }
            val vm = construir(cola(), f.service, avisos = avisos)

            vm.switchUser("0000")
            assertEquals(1, avisos.leer(venue, "orden-1").size)

            coEvery { auth.switchUser("1234") } returns SwitchUserResult.Success("mesero-b", "B", "WAITER")
            vm.switchUser("1234")
            assertTrue(avisos.leer(venue, "orden-1").isEmpty())
        }
    }

    /** Sin nada rechazado, el texto de siempre. */
    @Test
    fun `cambiar de sucursal con solo una ronda sin enviar conserva su aviso`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val vm = construir(cola(pendientes = 1), f.service)

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))

            assertEquals(
                "Hay 1 operación offline pendiente o en conciliación. Resuélvela antes de cambiar de establecimiento.",
                vm.sessionGuardMessage.value,
            )
        }
    }

    private fun construir(
        syncOutbox: SyncOutbox,
        pagos: PaymentSyncService,
        puedeResolver: Boolean = false,
        avisos: com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa? = null,
        filasDeReservas: List<com.avoqado.pos.reservations.data.PendingReservationActionEntity> = emptyList(),
        /** hz:ea4f509b:D6 (P): si viene, lee las filas en cada consulta (cambian al subirse). */
        leerFilas: (() -> List<com.avoqado.pos.reservations.data.PendingReservationActionEntity>)? = null,
        retrier: com.avoqado.pos.reservations.data.ReservationActionsRetrier? = null,
    ): MoreMenuViewModel {
        val tpv = mockk<TpvSettingsRepository>(relaxed = true) {
            every { terminalNavigation } returns MutableStateFlow(TerminalNavigationSettings.DEFAULT)
        }
        return MoreMenuViewModel(
            secureStorage = storage,
            authRepository = auth,
            timeEntryRepository = mockk(relaxed = true),
            printerService = mockk(relaxed = true),
            printConfigRepository = mockk(relaxed = true),
            roleManager = mockk(relaxed = true) { every { canResolveQuarantine } returns puedeResolver },
            planManager = mockk(relaxed = true),
            posModeManager = mockk(relaxed = true),
            addonsManager = mockk(relaxed = true),
            activeCartState = mockk(relaxed = true),
            screenPinningManager = mockk(relaxed = true),
            customerDisplayPrefs = mockk(relaxed = true),
            customerDisplayState = mockk(relaxed = true),
            displayModePrefs = mockk(relaxed = true),
            kioskPrefs = mockk(relaxed = true),
            cashierDisplayGuard = mockk(relaxed = true),
            venueSwitchState = mockk(relaxed = true),
            paymentSyncService = pagos,
            syncOutbox = syncOutbox,
            wasteSyncCoordinator = mockk(relaxed = true),
            bloqueoDeMerma = mockk(relaxed = true),
            pendingWasteDao = mockk(relaxed = true),
            tpvSettingsRepository = tpv,
            vigilanteDePedidos = mockk(relaxed = true),
            pedidosEnLineaRepository = mockk(relaxed = true) { coEvery { porCobrarGuardado() } returns null },
            pendingReservationDao = mockk { coEvery { all() } answers { leerFilas?.invoke() ?: filasDeReservas } },
            cashDrawerRepository = null,
            avisosDeCambioDeMesa = avisos,
            reservationActionsRetrier = retrier,
        )
    }
}
