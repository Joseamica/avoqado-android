package com.avoqado.pos.settings

import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorage
import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.cashdrawer.domain.DecisionDeCaja
import com.avoqado.pos.cashdrawer.domain.PuertaDeLaCaja
import com.avoqado.pos.cashdrawer.haceMinutos
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.RoleManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Varias cajas (hz:de3ca3e4:D1, Task 17): «Más» en «Ninguna» no enseña «Caja» pero sí «Cierre del día»; en la principal, las dos por
 * separado. Si el aparato pasó a «Ninguna» con su caja todavía abierta, «Caja» sigue para poder cerrarla.
 */
class MoreMenuCajaTest {

    private fun sesion(rol: String): SecureStorage = mockk(relaxed = true) {
        every { userRole } returns rol
        every { venuePermissions } returns emptyList()
    }

    // MARK: - Las entradas de «Más»

    @Test
    fun `en Ninguna no hay Caja y si Cierre del dia`() {
        assertEquals(
            EntradasDeCaja(caja = false, cierreDelDia = true),
            EntradasDeCaja.de(puedeOperarCajon = true, enNinguna = true, cajaQueQuedoAbierta = false),
        )
    }

    @Test
    fun `en la principal estan las dos por separado`() {
        assertEquals(
            EntradasDeCaja(caja = true, cierreDelDia = true),
            EntradasDeCaja.de(puedeOperarCajon = true, enNinguna = false, cajaQueQuedoAbierta = false),
        )
    }

    @Test
    fun `en Ninguna con la caja de antes abierta, Caja sigue para cerrarla`() {
        assertEquals(
            EntradasDeCaja(caja = true, cierreDelDia = true),
            EntradasDeCaja.de(puedeOperarCajon = true, enNinguna = true, cajaQueQuedoAbierta = true),
        )
    }

    @Test
    fun `un MESERO no ve ninguna de las dos, como hoy`() {
        val nada = EntradasDeCaja(caja = false, cierreDelDia = false)
        assertEquals(nada, EntradasDeCaja.de(puedeOperarCajon = false, enNinguna = false, cajaQueQuedoAbierta = false))
        assertEquals(nada, EntradasDeCaja.de(puedeOperarCajon = false, enNinguna = true, cajaQueQuedoAbierta = true))
    }

    // MARK: - RoleManager.canManageCashDrawer

    @Test
    fun `P1 la CAJERA en Ninguna no maneja caja, en la principal si`() {
        val enNinguna = RoleManager(sesion("CASHIER")) { true }
        assertFalse(enNinguna.canManageCashDrawer)
        assertTrue("el puesto sigue siendo de caja", enNinguna.puedeOperarCajon)
        assertTrue(enNinguna.aparatoEnNinguna)

        val enLaPrincipal = RoleManager(sesion("CASHIER")) { false }
        assertTrue(enLaPrincipal.canManageCashDrawer)
        assertFalse(enLaPrincipal.aparatoEnNinguna)
    }

    @Test
    fun `sin caja del aparato (pruebas viejas, SERVIDOR viejo) todo sigue como hoy`() {
        assertTrue(RoleManager(sesion("MANAGER")).canManageCashDrawer)
        assertFalse(RoleManager(sesion("WAITER")).canManageCashDrawer)
        // Si la caja no se puede leer, no está en «Ninguna».
        assertTrue(RoleManager(sesion("CASHIER")) { error("disco ilegible") }.canManageCashDrawer)
    }

    @Test
    fun `la puerta del cobro en Ninguna deja pasar aunque canManageCashDrawer sea false`() {
        val ninguna = CajaDelAparato(nombre = "Ninguna", ninguna = true)
        assertEquals(DecisionDeCaja.Pasa, PuertaDeLaCaja.decidir(ninguna, abierta = false, puedeAbrir = false))
    }

    // MARK: - La caja que quedó abierta (Room, sin red)

    @Test
    fun `P1 en Ninguna la caja abierta de antes se ve para cerrarla pero no captura cobros`() = runTest {
        val dao = FakeCashDrawerDao().apply { sessions["srv-P"] = sesionLocal("srv-P", openedAt = haceMinutos(90)) }
        val repo = cashDrawerRepo(dao, mockk<OkHttpClient>(), secureStorage = cashDrawerSecureStorage())
            .apply { cajaDelAparato = { CajaDelAparato(nombre = "Ninguna", ninguna = true) } }

        assertEquals("srv-P", repo.sesionQueQuedoAbierta()?.id)
        assertNull("un cobro en Ninguna no toma gaveta", repo.getOpenSession())
    }

    @Test
    fun `fuera de Ninguna no hay caja que quedo abierta (manda la de siempre)`() = runTest {
        val dao = FakeCashDrawerDao().apply { sessions["srv-P"] = sesionLocal("srv-P", openedAt = haceMinutos(90)) }
        val repo = cashDrawerRepo(dao, mockk<OkHttpClient>(), secureStorage = cashDrawerSecureStorage())
            .apply { cajaDelAparato = { CajaDelAparato(nombre = "Caja principal") } }

        assertNull(repo.sesionQueQuedoAbierta())
        assertEquals("srv-P", repo.getOpenSession()?.id)
    }

    @Test
    fun `en Ninguna sin caja abierta, Caja no aparece`() = runTest {
        val repo = cashDrawerRepo(FakeCashDrawerDao(), mockk<OkHttpClient>(), secureStorage = cashDrawerSecureStorage())
            .apply { cajaDelAparato = { CajaDelAparato(nombre = "Ninguna", ninguna = true) } }

        assertNull(repo.sesionQueQuedoAbierta())
    }
}
