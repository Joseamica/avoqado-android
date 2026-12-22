package com.avoqado.pos.core.domain

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:1c2e2347:D2: «Vender paquete» y «Usar» de la ficha del cliente siguen el permiso que el SERVIDOR pide en esa llamada
 * (`creditPacks:sell` y `creditPacks:redeem`, mobile.routes.ts). De fábrica los traen mesero y cajero desde el 16-ago (founder:
 * «el mostrador vende y canjea paquetes»); antes la app se los escondía y se los dejaba a un gerente al que el dueño se los quitó.
 */
class MembresiasPorPermisoTest {

    private val secureStorage = mockk<SecureStorage>()
    private val roleManager = RoleManager(secureStorage)
    private val porRol = PermisosRealesDelServer.PorRol

    private fun sesion(rol: String, permisos: List<String>, vigente: Boolean = true) {
        every { secureStorage.userRole } returns rol
        every { secureStorage.venuePermissions } returns permisos
        every { secureStorage.listaDePermisosVigente } returns vigente
        every { secureStorage.listaConSecciones } returns true
    }

    @Test
    fun `con la lista de fabrica venden y usan paquetes quienes tienen el permiso`() {
        val esperado = mapOf(
            "VIEWER" to false, "HOST" to false, "KITCHEN" to false,
            "WAITER" to true, "CASHIER" to true,
            "MANAGER" to true, "ADMIN" to true, "OWNER" to true, "SUPERADMIN" to true,
        )
        for ((rol, puede) in esperado) {
            sesion(rol, porRol.getValue(rol))
            assertEquals("$rol vende", puede, roleManager.canVenderPaquetes)
            assertEquals("$rol usa", puede, roleManager.canUsarPaquetes)
        }
    }

    @Test
    fun `el dueno le da Vender paquetes a la cajera pero no Usar`() {
        sesion("CASHIER", porRol.getValue("CASHIER") - "creditPacks:redeem")
        assertTrue(roleManager.canVenderPaquetes)
        assertFalse(roleManager.canUsarPaquetes)
    }

    @Test
    fun `el dueno le quita los paquetes a la gerente`() {
        sesion("MANAGER", porRol.getValue("MANAGER") - "creditPacks:*")
        assertFalse(roleManager.canVenderPaquetes)
        assertFalse(roleManager.canUsarPaquetes)
    }

    @Test
    fun `sin lista (sesion anterior al campo) decide el puesto como antes`() {
        sesion("CASHIER", emptyList(), vigente = false)
        assertFalse(roleManager.canVenderPaquetes)
        assertFalse(roleManager.canUsarPaquetes)
        sesion("MANAGER", emptyList(), vigente = false)
        assertTrue(roleManager.canVenderPaquetes)
        assertTrue(roleManager.canUsarPaquetes)
    }

    @Test
    fun `una lista vigente y vacia no vende ni usa`() {
        sesion("OWNER", emptyList(), vigente = true)
        assertFalse(roleManager.canVenderPaquetes)
        assertFalse(roleManager.canUsarPaquetes)
    }
}
