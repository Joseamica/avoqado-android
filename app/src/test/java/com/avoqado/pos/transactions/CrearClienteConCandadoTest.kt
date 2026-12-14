package com.avoqado.pos.transactions

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.ActionVisibility
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.transactions.data.LecturaDeDetalle
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel
import com.avoqado.pos.transactions.presentation.TransactionsViewModel
import com.avoqado.pos.transactions.presentation.exchange.ExchangePaymentViewModel
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:a3cf9914:D28: cuándo «Crear cliente» del selector sale con candado (pide el PIN al tocar), en Transacciones, Devolución a
 * saldo y Cambio. Con candado, lo que se puede elegir y quién puede asignar no cambia.
 */
class CrearClienteConCandadoTest {
    @get:Rule val main = MainDispatcherRule()

    private val storage = mockk<SecureStorage>(relaxed = true)
    private val pin = MutableStateFlow(true)
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true) {
        every { managerPinOverrideEnabled } returns pin
        every { storeCreditOnly } returns MutableStateFlow(false)
        every { storeCreditAvailable } returns MutableStateFlow<Boolean?>(true)
    }

    private fun permisos(vararg p: String) {
        every { storage.venuePermissions } returns p.toList()
    }

    // MARK: - Transacciones (asignar cliente a una venta)

    private fun transacciones(): TransactionsViewModel {
        val repository = mockk<TransactionRepository>(relaxed = true)
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        val venta = Transaction("payment-a", amount = 100.0, canAssignCustomer = true)
        every { storage.userId } returns "actor-a"
        every { storage.venueId } returns "venue-a"
        every { storage.userRole } returns "MANAGER"
        every { connectivity.isOnline() } returns true
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.isServerReachable } returns MutableStateFlow(true)
        every { repository.transactions } returns MutableStateFlow(emptyList())
        every { repository.isLoading } returns MutableStateFlow(false)
        every { repository.isLoadingMore } returns MutableStateFlow(false)
        coEvery { repository.fetchTransactionDetail(any(), any(), any()) } returns venta
        coEvery { repository.leerDetalle(any(), any(), any()) } returns LecturaDeDetalle(venta)
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return TransactionsViewModel(
            repository = repository, refundRepository = mockk(relaxed = true),
            cashDrawerRepository = mockk(relaxed = true), terminalPaymentService = mockk(relaxed = true),
            roleManager = RoleManager(storage), tpvSettingsRepository = ajustes,
            managerOverrideCoordinator = mockk(relaxed = true), orderRepository = mockk(relaxed = true),
            printerService = mockk(relaxed = true), secureStorage = storage, refreshGateFactory = factory,
            connectivityMonitor = connectivity,
            exchangePendingStore = mockk(relaxed = true),
        ).apply { selectTransaction("payment-a") }
    }

    @Test fun `Transacciones - sin canAssignCustomer - HIDDEN`() {
        permisos("orders:attach-customer", "customers:create")
        val vm = transacciones()
        assertFalse(vm.canAssignCustomer)
        assertEquals(ActionVisibility.HIDDEN, vm.crearClienteParaAsignar)
    }

    @Test fun `Transacciones - con create - ALLOWED`() {
        permisos("orders:attach-customer", "customers:read", "customers:create")
        assertEquals(ActionVisibility.ALLOWED, transacciones().crearClienteParaAsignar)
    }

    @Test fun `Transacciones - sin create y PIN prendido - LOCKED`() {
        permisos("orders:attach-customer", "customers:read")
        val vm = transacciones()
        assertEquals(ActionVisibility.LOCKED, vm.crearClienteParaAsignar)
        // Con candado, quién asigna y lo que se puede elegir sigue igual.
        assertTrue(vm.canAssignCustomer)
        assertFalse(vm.canCreateCustomerForAssignment)
    }

    @Test fun `Transacciones - PIN apagado - HIDDEN`() {
        pin.value = false
        permisos("orders:attach-customer", "customers:read")
        val vm = transacciones()
        assertTrue(vm.canAssignCustomer)
        assertEquals(ActionVisibility.HIDDEN, vm.crearClienteParaAsignar)
    }

    // MARK: - Devolución a saldo y Cambio (escoger a quién se abona el saldo)

    private fun saldo() = SaldoAFavorDelReembolsoViewModel(mockk(relaxed = true), ajustes, RoleManager(storage), mockk(relaxed = true))

    private fun cambio() = ExchangePaymentViewModel(
        mockk(relaxed = true), mockk(relaxed = true), storage, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        RoleManager(storage), mockk(relaxed = true), mockk(relaxed = true), ajustes, mockk(relaxed = true), mockk(relaxed = true),
    )

    /** Las dos pantallas dicen lo mismo, y lo que ya existía (`puedeCrearCliente`, `canCreateCustomer`) no cambia. */
    private fun ambas(esperado: ActionVisibility, puedeCrear: Boolean) {
        val s = saldo()
        val c = cambio()
        assertEquals("Devolución a saldo", esperado, s.crearCliente)
        assertEquals("Cambio", esperado, c.crearCliente)
        assertEquals(puedeCrear, s.puedeCrearCliente)
        assertEquals(puedeCrear, c.canCreateCustomer)
    }

    @Test fun `Saldo y Cambio - con create - ALLOWED`() {
        permisos("customers:read", "customers:create")
        ambas(ActionVisibility.ALLOWED, puedeCrear = true)
    }

    @Test fun `Saldo y Cambio - con read, sin create y PIN prendido - LOCKED`() {
        permisos("customers:read")
        ambas(ActionVisibility.LOCKED, puedeCrear = false)
    }

    @Test fun `Saldo y Cambio - con read, sin create y PIN apagado - HIDDEN`() {
        pin.value = false
        permisos("customers:read")
        ambas(ActionVisibility.HIDDEN, puedeCrear = false)
    }

    @Test fun `Saldo y Cambio - sin read ni create y PIN prendido - HIDDEN`() {
        permisos("orders:read")
        ambas(ActionVisibility.HIDDEN, puedeCrear = false)
    }
}
