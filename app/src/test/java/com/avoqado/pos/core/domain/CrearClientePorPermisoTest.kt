package com.avoqado.pos.core.domain

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:a3cf9914:D28 (4c, founder 15-dic «A»): «Crear cliente» en «Clientes» y en el cobro sigue `customers:create`, el permiso
 * que el SERVIDOR pide en `POST /mobile/venues/:venueId/customers`. Vender o usar membresías se queda por puesto.
 */
class CrearClientePorPermisoTest {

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
    fun `con la lista de fabrica crea clientes quien tiene customers-create`() {
        val esperado = mapOf(
            "VIEWER" to false, "KITCHEN" to false,
            "HOST" to true, "WAITER" to true, "CASHIER" to true,
            "MANAGER" to true, "ADMIN" to true, "OWNER" to true, "SUPERADMIN" to true,
        )
        for ((rol, crea) in esperado) {
            sesion(rol, porRol.getValue(rol))
            assertEquals(rol, crea, roleManager.canManageCustomers)
        }
    }

    @Test
    fun `el dueno le quita Crear clientes a la gerente`() {
        sesion("MANAGER", porRol.getValue("MANAGER") - "customers:create" - "customers:*")
        assertFalse(roleManager.canManageCustomers)
    }

    @Test
    fun `sin lista (sesion anterior al campo) decide el puesto como antes`() {
        sesion("WAITER", emptyList(), vigente = false)
        assertFalse(roleManager.canManageCustomers)
        sesion("MANAGER", emptyList(), vigente = false)
        assertTrue(roleManager.canManageCustomers)
    }

    @Test
    fun `las membresias no cambian - siguen por puesto aunque el mesero cree clientes`() {
        sesion("WAITER", porRol.getValue("WAITER"))
        assertTrue(roleManager.canManageCustomers)
        assertFalse(roleManager.canMoverMembresias)
        sesion("MANAGER", porRol.getValue("MANAGER"))
        assertTrue(roleManager.canMoverMembresias)
    }
}
