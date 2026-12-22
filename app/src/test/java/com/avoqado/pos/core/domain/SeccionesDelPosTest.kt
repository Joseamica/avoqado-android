package com.avoqado.pos.core.domain

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:a3cf9914:D28 (bloque 4c): Inventario, Ventas y Caja del POS se abren por las casillas «Entrar a … en el punto de
 * venta» (`inventory:pos-section`, `payments:pos-section`, `cash-drawer:pos-section`), no por puesto. De fábrica las traen los
 * mismos puestos que hoy entran, así que con la lista de fábrica nada cambia; lo que cambia es que el dueño puede quitarlas o
 * darlas en «Roles y permisos» y el POS le hace caso.
 *
 * Una lista guardada ANTES de actualizar la app no trae las casillas: sin la marca «con secciones» se decide por puesto, como
 * antes, para no quitarle la Caja al cajero que arranca sin red (Codex r1 #4).
 */
class SeccionesDelPosTest {

    private val secureStorage = mockk<SecureStorage>()
    private val roleManager = RoleManager(secureStorage)

    private fun sesion(rol: String, permisos: List<String>, conSecciones: Boolean = true) {
        every { secureStorage.userRole } returns rol
        every { secureStorage.venuePermissions } returns permisos
        every { secureStorage.listaDePermisosVigente } returns true
        every { secureStorage.listaConSecciones } returns conSecciones
    }

    private val porRol = PermisosRealesDelServer.PorRol
    private val SECCIONES = listOf("inventory:pos-section", "payments:pos-section", "cash-drawer:pos-section")

    private data class Entradas(val inventario: Boolean, val transacciones: Boolean, val caja: Boolean)

    private fun entradas() = Entradas(roleManager.canAccessInventory, roleManager.canAccessTransactions, roleManager.puedeOperarCajon)

    @Test
    fun `con la lista de fabrica entra cada puesto a lo mismo que antes`() {
        val esperado = mapOf(
            "VIEWER" to Entradas(false, false, false),
            "HOST" to Entradas(false, false, false),
            "KITCHEN" to Entradas(false, false, false),
            "WAITER" to Entradas(false, false, false),
            "CASHIER" to Entradas(false, true, true),
            "MANAGER" to Entradas(true, true, true),
            "ADMIN" to Entradas(true, true, true),
            "OWNER" to Entradas(true, true, true),
            "SUPERADMIN" to Entradas(true, true, true),
        )
        for ((rol, entra) in esperado) {
            sesion(rol, porRol.getValue(rol))
            assertEquals(rol, entra, entradas())
        }
    }

    @Test
    fun `el dueno le quita Caja al cajero - no ve Caja ni Cierre del dia ni puede abrir caja desde el cobro`() {
        sesion("CASHIER", porRol.getValue("CASHIER") - "cash-drawer:pos-section")
        assertFalse(roleManager.puedeOperarCajon)
        assertFalse(roleManager.canManageCashDrawer)
        assertTrue("Ventas no cambia", roleManager.canAccessTransactions)
    }

    @Test
    fun `el dueno le quita Ventas al cajero`() {
        sesion("CASHIER", porRol.getValue("CASHIER") - "payments:pos-section")
        assertFalse(roleManager.canAccessTransactions)
        assertTrue("Caja no cambia", roleManager.puedeOperarCajon)
    }

    @Test
    fun `el dueno le quita Inventario a la gerente`() {
        sesion("MANAGER", porRol.getValue("MANAGER") - "inventory:pos-section")
        assertFalse(roleManager.canAccessInventory)
        assertTrue(roleManager.canAccessTransactions)
        assertTrue(roleManager.puedeOperarCajon)
    }

    @Test
    fun `el dueno le da Inventario y Caja al mesero`() {
        sesion("WAITER", porRol.getValue("WAITER") + "inventory:pos-section" + "cash-drawer:pos-section")
        assertTrue(roleManager.canAccessInventory)
        assertTrue(roleManager.puedeOperarCajon)
        assertFalse(roleManager.canAccessTransactions)
    }

    @Test
    fun `la casilla sin lo que la seccion usa no abre la seccion (Codex r2 #1 y #8)`() {
        // Un conjunto de permisos no obliga dependencias: recepción con «Entrar a Inventario» pero sin leer inventario.
        sesion("HOST", porRol.getValue("HOST") + "inventory:pos-section")
        assertFalse("Inventario sin inventory:read", roleManager.canAccessInventory)
        sesion("HOST", porRol.getValue("HOST") + "inventory:pos-section" + "inventory:read")
        assertTrue(roleManager.canAccessInventory)

        // Consulta con «Usar Caja» pero sin «Procesar pagos»: abrir la caja en el aparato la rechazaría el SERVIDOR al sincronizar.
        sesion("VIEWER", porRol.getValue("VIEWER") + "cash-drawer:pos-section")
        assertFalse("Caja sin payments:create", roleManager.puedeOperarCajon)
        assertFalse(roleManager.canManageCashDrawer)
        sesion("VIEWER", porRol.getValue("VIEWER") + "cash-drawer:pos-section" + "payments:create")
        assertTrue(roleManager.puedeOperarCajon)
    }

    @Test
    fun `el cajero sin Procesar pagos pierde Caja y conserva Ventas`() {
        sesion("CASHIER", porRol.getValue("CASHIER") - "payments:create")
        assertFalse(roleManager.puedeOperarCajon)
        assertTrue(roleManager.canAccessTransactions)
    }

    @Test
    fun `una lista vigente vacia no abre ninguna seccion, ni a la duena`() {
        sesion("OWNER", emptyList())
        assertEquals(Entradas(false, false, false), entradas())
    }

    @Test
    fun `lista guardada antes de actualizar la app - decide por puesto como antes`() {
        // La lista de fábrica de antes de 4c: sin ninguna de las tres casillas.
        for ((rol, entra) in mapOf(
            "WAITER" to Entradas(false, false, false),
            "CASHIER" to Entradas(false, true, true),
            "MANAGER" to Entradas(true, true, true),
        )) {
            sesion(rol, porRol.getValue(rol) - SECCIONES.toSet(), conSecciones = false)
            assertEquals("$rol con lista vieja", entra, entradas())
        }
    }

    @Test
    fun `lista guardada antes de actualizar la app - un mesero con la casilla no la gana por la lista vieja`() {
        // Sin la marca la casilla no se lee: manda el puesto, igual que antes de 4c.
        sesion("WAITER", porRol.getValue("WAITER") + "cash-drawer:pos-section", conSecciones = false)
        assertFalse(roleManager.puedeOperarCajon)
    }
}
