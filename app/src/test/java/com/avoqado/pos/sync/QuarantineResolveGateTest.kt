package com.avoqado.pos.sync

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.PermisosRealesDelServer
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.sync.presentation.QuarantineViewModel
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 🔴 LA CUARENTENA NO ES UN REEMBOLSO, Y NO PUEDE COLGAR DE SU PERMISO.
 *
 * La pantalla de cuarentena tiene CUATRO acciones —descartar una operación
 * rechazada, reintentar un cobro fallido, descartar un cobro fallido y descartar
 * una acción de reserva— y las cuatro terminan en un `DELETE` de la base LOCAL
 * (`dao.dismiss`, `dao.deleteFailed`, `pendingDao.delete`). **No hay endpoint, y
 * por lo tanto no hay permiso del server que las juzgue: el gate del cliente es
 * el ÚNICO gate que existe.**
 *
 * Colgarlas de `canIssueRefund` funcionó mientras ese gate era una lista de
 * roles (MANAGER+). Al espejarlo de `payments:refund` —arreglo correcto y medido
 * en hardware para el reembolso— el CAJERO se llevó de regalo la cuarentena, que
 * es donde se BORRA PARA SIEMPRE del aparato el registro de un cobro que no
 * cuadró. Es la misma enfermedad que ese arreglo vino a curar (el cliente
 * inventando una regla) pero en la dirección que ABRE en vez de cerrar.
 *
 * Estos tests fijan que los dos gates son INDEPENDIENTES.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QuarantineResolveGateTest {

    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val syncOutbox: SyncOutbox = mockk(relaxed = true)
    private val secureStorage: SecureStorage = mockk(relaxed = true)
    private val paymentSyncService: PaymentSyncService = mockk(relaxed = true)
    private val reservationRepository: ReservationRepository = mockk(relaxed = true)
    private val cashPaymentRepository: com.avoqado.pos.payment.data.CashPaymentRepository = mockk(relaxed = true)

    private fun buildViewModel(rol: String, permisos: List<String>): QuarantineViewModel {
        every { syncOutbox.rejectedCount } returns MutableStateFlow(0)
        every { secureStorage.userRole } returns rol
        every { secureStorage.venuePermissions } returns permisos
        every { secureStorage.venueId } returns "venue-1"
        return QuarantineViewModel(
            syncOutbox = syncOutbox,
            secureStorage = secureStorage,
            paymentSyncService = paymentSyncService,
            reservationRepository = reservationRepository,
            roleManager = RoleManager(secureStorage),
            cashPaymentRepository = cashPaymentRepository,
        )
    }

    /**
     * 🔴 El caso medido: el server SÍ le da `payments:refund` al CASHIER. Eso lo
     * habilita para REEMBOLSAR, no para borrar del aparato el rastro de un cobro
     * que no cuadró.
     */
    @Test
    fun `el CAJERO no resuelve la cuarentena aunque el server le de payments refund`() = runTest(scheduler) {
        val vm = buildViewModel("CASHIER", PermisosRealesDelServer.CASHIER)

        assertTrue(
            "premisa del test: el server sí le da payments:refund al cajero",
            PermisosRealesDelServer.CASHIER.contains("payments:refund"),
        )
        assertFalse("la cuarentena no puede abrirse por el permiso de reembolso", vm.canResolve)
    }

    /**
     * Y no basta con esconder el botón: `dismissPayment` borra la fila con
     * `dao.deleteFailed(id)`. Si el guard no está en el ViewModel, cualquier
     * camino que llegue a llamarlo (un tap en una recomposición vieja, un test de
     * UI, un deep link futuro) borra el registro igual.
     */
    @Test
    fun `y descartar un cobro fallido no borra nada`() = runTest(scheduler) {
        val vm = buildViewModel("CASHIER", PermisosRealesDelServer.CASHIER)

        vm.dismissPayment("pago-1")

        coVerify(exactly = 0) { paymentSyncService.dismissFailedPayment(any()) }
    }

    /** Un cobro interrumpido tampoco lo decide el cajero: «no se cobró» borra el registro. */
    @Test
    fun `ni confirmar ni descartar un cobro interrumpido`() = runTest(scheduler) {
        val vm = buildViewModel("CASHIER", PermisosRealesDelServer.CASHIER)

        vm.confirmarCobroInterrumpido("llave-A")
        vm.descartarCobroInterrumpido("llave-A")
        advanceUntilIdle()

        coVerify(exactly = 0) { cashPaymentRepository.confirmarQueSeCobro(any()) }
        coVerify(exactly = 0) { cashPaymentRepository.descartarPorqueNoSeCobro(any()) }
    }

    @Test
    fun `el GERENTE si decide un cobro interrumpido`() = runTest(scheduler) {
        val vm = buildViewModel("MANAGER", PermisosRealesDelServer.MANAGER)

        vm.confirmarCobroInterrumpido("llave-A")
        advanceUntilIdle()

        coVerify(exactly = 1) { cashPaymentRepository.confirmarQueSeCobro("llave-A") }
    }

    /** Las otras tres acciones locales, por el mismo gate. */
    @Test
    fun `ni descartar un rechazo ni una accion de reserva ni reintentar`() = runTest(scheduler) {
        val vm = buildViewModel("CASHIER", PermisosRealesDelServer.CASHIER)

        vm.dismiss("intent-1")
        vm.dismissReservationAction(7L)
        vm.retryPayment("pago-1")

        coVerify(exactly = 0) { syncOutbox.dismissRejected(any(), any()) }
        coVerify(exactly = 0) { reservationRepository.dismissQuarantined(any()) }
        coVerify(exactly = 0) { paymentSyncService.retryFailedPayment(any()) }
    }

    /**
     * 🔴 El test que separa de verdad los dos gates: un Permission Set puede
     * darle `payments:refund` a CUALQUIER rol. Eso mueve el reembolso — y NADA
     * más. Si este test se pone verde por accidente, es que alguien volvió a
     * colgar la cuarentena del permiso equivocado.
     */
    @Test
    fun `un MESERO con payments refund concedido a mano reembolsa pero no resuelve`() = runTest(scheduler) {
        val permisos = PermisosRealesDelServer.WAITER + "payments:refund"
        val vm = buildViewModel("WAITER", permisos)

        assertTrue("el permiso concedido sí debe habilitar el reembolso", RoleManager(secureStorage).canIssueRefund)
        assertFalse("pero no la cuarentena", vm.canResolve)
    }

    /** El gerente sigue resolviendo, con la lista poblada… */
    @Test
    fun `el GERENTE resuelve con la lista de permisos poblada`() = runTest(scheduler) {
        val vm = buildViewModel("MANAGER", PermisosRealesDelServer.CASHIER)

        assertTrue(vm.canResolve)
    }

    /** …y también con la cache vacía, que es una sesión vieja o un server que no la manda. */
    @Test
    fun `con la cache de permisos vacia sigue siendo de gerente para arriba`() = runTest(scheduler) {
        assertTrue(buildViewModel("OWNER", emptyList()).canResolve)
        assertFalse(buildViewModel("CASHIER", emptyList()).canResolve)
        assertFalse(buildViewModel("WAITER", emptyList()).canResolve)
    }

    /** Ola 4: Anular / Unir de la cola rechazados porque la cuenta ya no estaba donde se eligió. */
    @Test
    fun `ola4 anular o unir rechazados con ORDER_MOVED dicen que la cuenta cambio de lugar`() = runTest(scheduler) {
        val vm = buildViewModel("MANAGER", PermisosRealesDelServer.MANAGER)
        assertEquals("Esa cuenta cambió de lugar; vuelve a elegirla.", vm.resolutionHint("ORDER_MOVED", "CANCEL_ORDER"))
        assertEquals("Esa cuenta cambió de lugar; vuelve a elegirla.", vm.resolutionHint("ORDER_MOVED", "MERGE_ORDERS"))
    }

    /** D5 · B3 (C3): «Liberar mesa» que el servidor rechaza porque la cuenta debe (código genérico, texto en inglés): en español. */
    @Test
    fun `liberar mesa rechazada porque la cuenta debe se lee en espanol, lo demas igual`() = runTest(scheduler) {
        val vm = buildViewModel("MANAGER", PermisosRealesDelServer.MANAGER)
        val texto = "Cannot clear table with unpaid order ORD-1794489899628"
        assertEquals("La mesa sigue ocupada: la cuenta ORD-1794489899628 todavía debe.", vm.describeMessage("CLEAR_TABLE", texto))
        assertEquals("Si ya se cobró, la mesa se libera sola al subir el cobro. Si sigue ocupada en el plano, cobra lo que falta y libérala.",
            vm.resolutionHint("BUSINESS_RULE", "CLEAR_TABLE", texto))
        assertEquals("Producto agotado", vm.describeMessage("ADD_ITEMS", "Producto agotado"))
        assertEquals("Unir cuentas", vm.describeType("MERGE_ORDERS")) // hz:b7db38c8:D1: el gerente leía «MERGE_ORDERS»
        assertEquals("Avance de cocina", vm.describeType("KDS_ITEM_PROGRESS")) // hz:f9598584:D1: un «Liberar» rechazado se lee aquí
        assertEquals(texto, vm.describeMessage("ADD_ITEMS", texto))
        assertEquals(vm.resolutionHint("BUSINESS_RULE", "CLEAR_TABLE"), vm.resolutionHint("BUSINESS_RULE", "CLEAR_TABLE", "Table not found"))
    }

    /**
     * D7 (hz:033d44ca:D7): la ronda que llegó cuando otra caja ya había cobrado la cuenta. El SERVIDOR nuevo la pone en una cuenta
     * aparte; uno viejo (o una venta sin mesa) todavía la rechaza en inglés. Se lee en español, como ronda (no como pago), y dice qué hacer.
     */
    @Test
    fun `ronda rechazada porque otra caja ya cobro la cuenta se lee en espanol y como ronda`() = runTest(scheduler) {
        val vm = buildViewModel("WAITER", emptyList())
        val texto = "Cannot add items to a paid order"
        assertEquals("Otra caja ya cobró esta cuenta antes de que llegara esta ronda: la ronda no entró a la cuenta.", vm.describeMessage("ADD_ITEMS", texto))
        assertEquals("Lo de esta ronda no se cobró. Avisa a la caja para cobrarlo en una cuenta nueva de la mesa.",
            vm.resolutionHint("BUSINESS_RULE", "ADD_ITEMS", texto))
        // Sólo la ronda: el mismo texto en otra operación pasa igual.
        assertEquals(texto, vm.describeMessage("APPLY_DISCOUNT", texto))
        assertEquals("Producto agotado", vm.describeMessage("ADD_ITEMS", "Producto agotado"))
    }
}
