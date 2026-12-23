package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.domain.RoleManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * Redondeo de efectivo (Task 10, Codex r8 #6): la caja ABIERTA separa «Ventas» (la venta exacta) del «Redondeo de efectivo», con el
 * mismo candado de ver el esperado que ya tienen las ventas (conteo ciego).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CajaAbiertaConRedondeoTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private val caja = CashDrawerSessionEntity(
        id = "s1", venueId = "venue-1", deviceName = "Caja 1", openedByStaffId = "st1", openedByName = "Ana Ruiz",
        openedAt = 1_785_000_000_000L, startingAmountCents = 10_000,
    )
    private val venta = CashDrawerEventEntity(
        id = "e1", sessionId = "s1", venueId = "venue-1", type = "CASH_SALE", amountCents = 4_000, note = null, staffId = "st1",
        staffName = "Ana Ruiz", createdAt = 1_785_000_100_000L, roundingCents = 8,
    )

    private fun pantalla(conPermiso: Boolean): CashDrawerViewModel {
        val repo = mockk<CashDrawerRepository>(relaxed = true)
        coEvery { repo.getOpenSession() } returns caja
        coEvery { repo.getEvents("s1") } returns listOf(venta)
        val roles = mockk<RoleManager>(relaxed = true)
        every { roles.hasVenuePermission(PERMISO_VER_ESPERADO, ROLES_VER_ESPERADO) } returns conPermiso
        return CashDrawerViewModel(
            repository = repo, printerService = mockk(relaxed = true), roleManager = roles, tpvSettingsRepository = mockk(relaxed = true),
            conectividad = mockk(relaxed = true), permissionOverrideRepository = mockk(relaxed = true), comprobantes = mockk(relaxed = true),
            secureStorage = mockk(relaxed = true),
        ).also { it.loadCurrentSession() }
    }

    @Test fun `con permiso - Ventas 39_92 y Redondeo de efectivo 0_08`() {
        val vm = pantalla(conPermiso = true)
        assertEquals(3_992, vm.cashSalesTotal())
        assertEquals(8, vm.redondeoALaVista())
    }

    @Test fun `sin permiso el redondeo no se ensena, como las ventas`() {
        assertNull(pantalla(conPermiso = false).redondeoALaVista())
    }
}
