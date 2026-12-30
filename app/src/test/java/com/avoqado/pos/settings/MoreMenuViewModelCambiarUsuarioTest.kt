package com.avoqado.pos.settings

import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.auth.data.model.UserData
import android.content.Context
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.auth.data.AuthRepository
import com.avoqado.pos.auth.data.SwitchUserResult
import com.avoqado.pos.cashdrawer.AlmacenDelCierre
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.LlamadaCapturada
import com.avoqado.pos.cashdrawer.cashDrawerClient
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cobroEncolado
import com.avoqado.pos.cashdrawer.colaDeCobros
import com.avoqado.pos.cashdrawer.conectividadDePrueba
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.sesionJson
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DedoDePrueba
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.payment.Q16PrecioCapturadoTest
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    // MARK: - Quien sale conserva su sesión (hz:45c542ef:D4)

    private fun memoriaCon(vararg quienes: String) = MemoriaDelChecador(AlmacenEnMemoria()).apply {
        quienes.forEach { recordarAcceso(venue, "pin-$it", UserData(id = it, email = "$it@x.com"), "sv-$it:1", "credencial", epoca()) }
    }

    @Test
    fun `con algo sin enviar se cambia igual, y quien sale conserva su sesion`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            construir(cola(pendientes = 3), f.service, memoria = memoriaCon("ana")).switchUser("1234")
            coVerify(exactly = 1) { auth.switchUser("1234", null, conservar = true) }
        }
    }

    @Test
    fun `sin nada por enviar no se conserva ninguna sesion`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            construir(cola(rechazadas = 1), f.service, memoria = memoriaCon("ana")).switchUser("1234")
            coVerify(exactly = 1) { auth.switchUser("1234", null, conservar = false) }
        }
    }

    @Test
    fun `P1 lo que va en camino ahora mismo frena aunque se pueda conservar`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val r = construir(cola(pendientes = 3, retenidas = 1), f.service, memoria = memoriaCon("ana")).switchUser("1234")
            coVerify(exactly = 0) { auth.switchUser(any(), any(), any(), any()) }
            assertEquals(
                "Hay 1 operación sin enviar. Espera a que se sincronice antes de cambiar de usuario.", (r as? SwitchUserResult.Error)?.message,
            )
        }
    }

    @Test
    fun `P1 con un SERVIDOR anterior o recien cambiada la sucursal lo sin enviar frena como antes`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            construir(cola(pendientes = 1), f.service, memoria = memoriaCon()).switchUser("1234")
            every { storage.sucursalPorLigar() } returns true
            construir(cola(pendientes = 1), f.service, memoria = memoriaCon("ana")).switchUser("1234")
            coVerify(exactly = 0) { auth.switchUser(any(), any(), any(), any()) }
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
                    "resuelve lo rechazado en Ventas › Pendientes › «Otras operaciones y revisiones anteriores» antes de cambiar de sucursal.",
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

    /** hz:5e806e4b:D10: por una cuenta de «Pagar después» se conserva la sesión de quien sale; nunca impide salir. */
    @Test
    fun `P1 una cuenta de Pagar despues sin subir conserva la sesion de quien sale y nunca impide salir`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            every { storage.userId } returns "staff-ana"
            coEvery { auth.switchUser(any(), any(), any(), any()) } returns SwitchUserResult.Error("PIN incorrecto")
            coEvery { auth.switchVenue(any()) } returns true
            val cuentas = mockk<com.avoqado.pos.payment.data.PayLaterQueue>(relaxed = true) { every { faltaSubirDe("staff-ana") } returns true }
            construir(cola(), f.service, memoria = memoriaCon("beto"), pagarDespues = cuentas).switchUser("1234")
            coVerify(exactly = 1) { auth.switchUser("1234", null, conservar = true) }
            // hz:7f6c365e:D1: igual por una cancelación de cobro que no ha terminado
            val cancelaciones = mockk<com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator>(relaxed = true) { every { faltaSubirDe("staff-ana") } returns true }
            construir(cola(), f.service, memoria = memoriaCon("beto"), cancelaciones = cancelaciones).switchUser("1234")
            coVerify(exactly = 2) { auth.switchUser("1234", null, conservar = true) }

            // Nadie ha entrado aquí con PIN: no hay cómo conservarla
            construir(cola(), f.service, memoria = memoriaCon(), pagarDespues = cuentas).switchUser("1234")
            coVerify(exactly = 1) { auth.switchUser("1234", null, conservar = false) }

            val vm = construir(cola(), f.service, pagarDespues = cuentas)
            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro"))
            coVerify(exactly = 1) { auth.switchVenue(any()) }
            assertEquals(null, vm.sessionGuardMessage.value)
        }
    }

    /** hz:b258abec:D1: el aparato no guardó el cambio (el aviso lo da WINDOWS): la pantalla no se repinta como si hubiera cambiado. */
    @Test
    fun `P1 un cambio de sucursal que no se guardo deja la pantalla en la anterior`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { auth.switchVenue(any()) } returns false
            val vm = construir(cola(), f.service)
            val nombre = vm.venueName.value
            var repintadas = 0

            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro")) { repintadas++ }
            assertEquals(nombre, vm.venueName.value)
            assertEquals(0, repintadas)
            assertEquals("se quedó el «Cambiando a…»", false, vm.isSwitching.value)

            coEvery { auth.switchVenue(any()) } returns true
            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro")) { repintadas++ }
            assertEquals("Sucursal Centro", vm.venueName.value)
            assertEquals(1, repintadas)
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

    /** hz:2d212ea6:D3: «Más» dice el puesto como lo llama el negocio, también si quien entra tiene la misma clave en otra sucursal. */
    @Test
    fun `D3 el puesto de Mas es el del negocio y cambia con la persona y la sucursal`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            every { storage.userRole } returns "CASHIER"
            every { storage.nombreDelPuesto } returns "Recepcionista"
            val vm = construir(cola(), f.service)
            assertEquals("Recepcionista", vm.roleLabel.value)

            coEvery { auth.switchVenue(any()) } answers { every { storage.nombreDelPuesto } returns "Taquillero"; true }
            vm.switchVenue(StoredVenue(id = "otra-sucursal", name = "Sucursal Centro", role = "CASHIER"))
            assertEquals("Taquillero", vm.roleLabel.value)

            // Un SERVIDOR viejo no manda el nombre: la lista de siempre.
            coEvery { auth.switchUser("1234") } answers {
                every { storage.userRole } returns "WAITER"
                every { storage.nombreDelPuesto } returns null
                SwitchUserResult.Success("mesero-b", "B", "WAITER")
            }
            vm.switchUser("1234")
            assertEquals("Mesero", vm.roleLabel.value)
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
                "Hay 1 operación sin enviar. Espera a que se sincronice antes de cambiar de sucursal.",
                vm.sessionGuardMessage.value,
            )
        }
    }

    // MARK: - hz:310453f8:D7: el cierre de caja no espera a un cobro que sólo resuelve una persona

    /** La caja de verdad con su cierre en la cola y [cobro], de esa misma caja. */
    private fun cajonQueCierraCon(cobro: PendingPaymentEntity, llamadas: MutableList<LlamadaCapturada>): CashDrawerRepository {
        val almacen = AlmacenDelCierre().apply {
            cola = """[{"kind":"CLOSE","sessionId":"srv-1","amountCents":25000,"localId":"cerrar-1","at":2}]"""
        }
        return cashDrawerRepo(
            dao = FakeCashDrawerDao(),
            client = cashDrawerClient("/cash-drawer/close" to sesionJson("srv-1"), capturadas = llamadas),
            pendingCashSales = colaDeCobros(
                cobros = listOf(cobro.copy(cashDrawerSessionId = "srv-1")),
                repositorio = CashPaymentRepository(almacen.st, mockk(relaxed = true)),
            ),
            conectividad = conectividadDePrueba(hayRed = true),
            secureStorage = almacen.st,
        )
    }

    /**
     * **CAJERA** cobra con «Ya pagó de otra forma», el SERVIDOR lo rechaza → cierra la caja → **GERENTE** toca «Cambiar usuario» y pone su
     * PIN. Antes: «Hay 1 operación sin enviar. Espera a que se sincronice antes de cambiar de usuario.» durante 60 min (el cierre esperaba a
     * ese cobro, y ese cobro sólo lo resuelve el gerente).
     */
    @Test
    fun `P1 D7 el gerente entra aunque la caja recien cerrada tenga un cobro que solo el resuelve`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            coEvery { f.dao.enVueloCount() } returns 1
            coEvery { f.cash.enVueloQueSeResuelveSolo() } returns 0 // D53: espera a una persona
            val llamadas = mutableListOf<LlamadaCapturada>()
            val cajon = cajonQueCierraCon(cobroEncolado("transferencia-1", 10_000, method = "BANK_TRANSFER", syncStatus = "EN_VUELO"), llamadas)

            cajon.reproducirPendientes() // la cajera toca «Cerrar caja»: la caja lo intenta en el acto
            assertEquals("el cierre sale con la sesión de quien cerró", 1, llamadas.count { it.path.endsWith("/close") })

            construir(cola(), f.service, cajon = cajon).switchUser("1234") // el PIN del gerente
            coVerify(exactly = 1) { auth.switchUser("1234") }
        }
    }

    /** Lo que NO se afloja: una venta que sí sube sola detiene su cierre, y ese cierre sin subir no puede salir a nombre de quien entra. */
    @Test
    fun `P1 D7 con una venta que sube sola el cierre la espera y sigue frenando`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val llamadas = mutableListOf<LlamadaCapturada>()
            val cajon = cajonQueCierraCon(cobroEncolado("efectivo-1", 10_000), llamadas)

            cajon.reproducirPendientes()
            assertEquals("el cierre salió antes que su venta", 0, llamadas.count { it.path.endsWith("/close") })

            val resultado = construir(cola(), f.service, cajon = cajon).switchUser("1234")
            coVerify(exactly = 0) { auth.switchUser(any()) }
            assertEquals(
                "Hay 1 operación sin enviar. Espera a que se sincronice antes de cambiar de usuario.",
                (resultado as? SwitchUserResult.Error)?.message,
            )
        }
    }

    private fun construir(
        syncOutbox: SyncOutbox,
        pagos: PaymentSyncService,
        puedeResolver: Boolean = false,
        avisos: com.avoqado.pos.payment.presentation.AvisosDeCambioDeMesa? = null,
        dedoAPin: DedoAPin? = null,
        cajon: CashDrawerRepository? = null,
        memoria: MemoriaDelChecador? = null,
        pagarDespues: com.avoqado.pos.payment.data.PayLaterQueue? = null,
        cancelaciones: com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator? = null,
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
            cashDrawerRepository = cajon,
            avisosDeCambioDeMesa = avisos,
            dedoAPin = dedoAPin,
            memoria = memoria,
            payLaterQueue = pagarDespues,
            cancelacionDeCobro = cancelaciones,
        )
    }

    // MARK: - El dedo en «Cambiar usuario» (hz:45c542ef:D1)

    private val dedo = DedoDePrueba(venue)
    private val suMensaje = "No pude usar tu huella: escribe tu PIN"

    /** Cambia de usuario con [d] y la cola vacía. */
    private suspend fun cambiarCon(pin: String, d: DelDedo, cola: SyncOutbox = cola()): SwitchUserResult =
        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            construir(cola, f.service, dedoAPin = dedo.dedoAPin).switchUser(pin, d)
        }

    @Test
    fun `PrimeraVez con el PIN de otra persona entra esa persona y no guarda`() = runTest {
        val primera = dedo.primeraVez()
        coEvery { auth.switchUser("5555", any()) } returns SwitchUserResult.Success("st-otra", "Otra", "WAITER")

        val r = cambiarCon("5555", primera)

        assertTrue(r is SwitchUserResult.Success)
        coVerify { auth.switchUser("5555", null) }   // lo tecleado va sin huella: entra quien diga el PIN
        assertNull(dedo.guardado())
    }

    @Test
    fun `PrimeraVez con su PIN guarda`() = runTest {
        val primera = dedo.primeraVez()
        coEvery { auth.switchUser("1234", any()) } returns SwitchUserResult.Success("st-1", "Persona", "MANAGER")

        cambiarCon("1234", primera)

        coVerify { auth.switchUser("1234", null) }
        assertEquals("1234", dedo.guardado())
    }

    /** Review Focus 4: el relevo instala otra sesión (`saveLogin` sube la generación); el PIN se guarda con la época del aparato. */
    @Test
    fun `PrimeraVez en Cambiar usuario guarda aunque saveLogin subió la generación`() = runTest {
        var generacion = 7L
        every { storage.generacion } answers { generacion }
        val primera = dedo.primeraVez()
        coEvery { auth.switchUser("1234", any()) } answers {
            generacion++   // lo que hace saveLogin al instalar a quien entra
            SwitchUserResult.Success("st-1", "Persona", "MANAGER")
        }

        cambiarCon("1234", primera)

        assertEquals(8L, generacion)
        assertEquals("1234", dedo.guardado())
    }

    /** La época es la de cuando puso el dedo: si mientras tecleaba se vació el almacén (otra sucursal, fin de sesión), no se guarda. */
    @Test
    fun `PrimeraVez no guarda si el almacén se vació entre el dedo y el PIN`() = runTest {
        val primera = dedo.primeraVez()
        dedo.almacen.vaciar()
        coEvery { auth.switchUser("1234", any()) } returns SwitchUserResult.Success("st-1", "Persona", "MANAGER")

        cambiarCon("1234", primera)

        assertNull(dedo.guardado())
    }

    @Test
    fun `MandarPin manda la huella con su revisión`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        coEvery { auth.switchUser("4321", any(), any(), any()) } returns SwitchUserResult.Success("st-1", "Persona", "MANAGER")

        cambiarCon(mandar.pin, mandar)

        coVerify { auth.switchUser("4321", dedo.suHuella, any(), any()) }
        assertEquals("4321", dedo.guardado())
    }

    /** El aviso sale sin esperar la lista de la sucursal (que aquí no contesta hasta el final). */
    @Test
    fun `MandarPin con HUELLA_PIN_VIEJO quita de la cajita y avisa`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        coEvery { auth.switchUser("4321", dedo.suHuella, any(), any()) } returns SwitchUserResult.Error(suMensaje, DedoAPin.HUELLA_PIN_VIEJO)

        Q16PrecioCapturadoTest.Fixture().use { f ->
            cobrosSinNada(f)
            val vm = construir(cola(), f.service, dedoAPin = dedo.dedoAPin)
            val trabajos = vm.viewModelScope.coroutineContext.job
            val siempre = trabajos.children.count()

            val r = vm.switchUser(mandar.pin, mandar)

            assertEquals(suMensaje, (r as SwitchUserResult.Error).message)
            dedo.esperarQueSeQuite()
            coVerify(timeout = 5_000) { dedo.sinc.pedirAhora(venue, true) }
            // Ola E: la lista contesta cuando ya no hay hilo de pantalla, como tras el `resetMain` del final de cada prueba. Lo que
            // sigue del olvido no vuelve a él: antes volvía y, si caía entre dos pruebas, tumbaba a la siguiente
            // (UncaughtExceptionsBeforeTest).
            Dispatchers.resetMain()
            dedo.soltarLaLista()
            val limite = System.currentTimeMillis() + 5_000
            while (trabajos.children.count() > siempre && System.currentTimeMillis() < limite) Thread.sleep(5)
            assertEquals("el olvido terminó sin el hilo de pantalla", siempre, trabajos.children.count())
        }
    }

    @Test
    fun `401, 403, 429 y sin red no tocan la cajita`() = runTest {
        val mandar = dedo.conPinGuardado("4321")
        for (texto in listOf(
            "PIN incorrecto",
            "No puedes cambiar de usuario en este aparato.",
            "Demasiados intentos. Espera unos minutos o inicia sesión con tu contraseña.",
            "Sin conexión. Para cambiar de usuario necesitas internet.",
        )) {
            coEvery { auth.switchUser("4321", any(), any(), any()) } returns SwitchUserResult.Error(texto)

            assertEquals(texto, (cambiarCon(mandar.pin, mandar) as SwitchUserResult.Error).message)
        }

        assertEquals("4321", dedo.guardado())
        coVerify(exactly = 0) { dedo.sinc.pedirAhora(any(), any()) }
    }

    /** El mismo freno que con PIN: con algo sin enviar no se llama al SERVIDOR y la cajita no se toca. */
    @Test
    fun `MandarPin con operaciones sin enviar frena igual y no toca la cajita`() = runTest {
        val mandar = dedo.conPinGuardado("4321")

        val r = cambiarCon(mandar.pin, mandar, cola(pendientes = 1))

        assertEquals(
            "Hay 1 operación sin enviar. Espera a que se sincronice antes de cambiar de usuario.",
            (r as SwitchUserResult.Error).message,
        )
        coVerify(exactly = 0) { auth.switchUser(any(), any()) }
        assertEquals("4321", dedo.guardado())
    }
}
