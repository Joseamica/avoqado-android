package com.avoqado.pos.core.domain

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:5fad4f26:D3 (La Galeterie, 1-dic-2026): el dueño le quitó a «Gerente» crear, editar y eliminar productos en
 * «Roles y permisos» del panel, y en el POS la gerente seguía viendo «Artículos» y «Crear producto», porque los dos
 * candados decidían por PUESTO. El SERVIDOR sí juzgaba bien (`mobile.routes.ts`: crear = `tpv-products:write`,
 * editar = `menu:update`, borrar = `menu:delete`, categorías = `menu:create|update|delete`).
 *
 * Ahora los dos leen la lista de permisos que el servidor manda para ese negocio. Con la lista de fábrica no cambia
 * nada para ningún puesto: la tabla de abajo lo fija con `PermisosRealesDelServer`.
 */
class ArticulosPorPermisoTest {

    private val secureStorage = mockk<SecureStorage>()
    private val roleManager = RoleManager(secureStorage)

    private fun sesion(rol: String, permisos: List<String>) {
        every { secureStorage.userRole } returns rol
        every { secureStorage.venuePermissions } returns permisos
    }

    private val permisosDelCatalogo = setOf("menu:create", "menu:update", "menu:delete", "tpv-products:write")

    /** La lista de fábrica de Gerente, sin lo que el dueño apagó. */
    private fun gerenteSin(vararg apagados: String) = PermisosRealesDelServer.MANAGER - apagados.toSet()

    // ── «Crear producto» del cobro: espejo exacto de `tpv-products:write` ───────────────────────

    @Test
    fun `gerente al que le apagaron crear productos en TPV ya no ve Crear producto`() {
        sesion("MANAGER", gerenteSin("tpv-products:write"))
        assertFalse(roleManager.canCreateProducts)
    }

    @Test
    fun `gerente que conserva crear productos en TPV sigue viendo Crear producto aunque no pueda editar`() {
        sesion("MANAGER", gerenteSin("menu:create", "menu:update", "menu:delete"))
        assertTrue(roleManager.canCreateProducts)
    }

    @Test
    fun `cajero al que el dueño le prendio crear productos en TPV ve Crear producto`() {
        sesion("CASHIER", PermisosRealesDelServer.CASHIER + "tpv-products:write")
        assertTrue(roleManager.canCreateProducts)
    }

    // ── La fila «Artículos» de «Más»: sale si puede cambiar ALGO del catálogo ───────────────────

    @Test
    fun `gerente sin ningun permiso de catalogo ya no ve Articulos`() {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - permisosDelCatalogo)
        assertFalse(roleManager.canAccessArticles)
    }

    @Test
    fun `gerente de La Galeterie - sin editar pero con crear en TPV - todavia ve Articulos`() {
        // Lo que quedó guardado el 1-dic: negados menu:create/update/delete, concedido tpv-products:write.
        sesion("MANAGER", gerenteSin("menu:create", "menu:update", "menu:delete"))
        assertTrue(roleManager.canAccessArticles)
    }

    @Test
    fun `con uno solo de los permisos de catalogo basta para ver Articulos`() {
        for (unico in permisosDelCatalogo) {
            sesion("MANAGER", PermisosRealesDelServer.MANAGER - permisosDelCatalogo + unico)
            assertTrue("con sólo $unico", roleManager.canAccessArticles)
        }
    }

    @Test
    fun `leer el menu no basta para ver Articulos`() {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - permisosDelCatalogo)
        assertTrue(roleManager.hasVenuePermission("menu:read"))
        assertFalse(roleManager.canAccessArticles)
    }

    // ── Con la lista de fábrica no cambia nada para ningún puesto ───────────────────────────────

    @Test
    fun `tabla de fabrica - Articulos y Crear producto solo para gerente, admin, dueño y superadmin`() {
        val esperado = mapOf(
            "VIEWER" to false, "HOST" to false, "KITCHEN" to false, "WAITER" to false, "CASHIER" to false,
            "MANAGER" to true, "ADMIN" to true, "OWNER" to true, "SUPERADMIN" to true,
        )
        for ((rol, ve) in esperado) {
            sesion(rol, PermisosRealesDelServer.PorRol.getValue(rol))
            assertEquals("Artículos · $rol", ve, roleManager.canAccessArticles)
            assertEquals("Crear producto · $rol", ve, roleManager.canCreateProducts)
        }
    }

    @Test
    fun `sin lista de permisos (respaldo por rol) queda como antes`() {
        for (rol in listOf("VIEWER", "HOST", "KITCHEN", "WAITER", "CASHIER")) {
            sesion(rol, emptyList())
            assertFalse("Artículos · $rol", roleManager.canAccessArticles)
            assertFalse("Crear producto · $rol", roleManager.canCreateProducts)
        }
        for (rol in listOf("MANAGER", "ADMIN", "OWNER", "SUPERADMIN")) {
            sesion(rol, emptyList())
            assertTrue("Artículos · $rol", roleManager.canAccessArticles)
            assertTrue("Crear producto · $rol", roleManager.canCreateProducts)
        }
    }

    // ── Los atajos al panel web «sólo para quien administra» NO cambian: siguen por puesto ──────

    @Test
    fun `los atajos al panel web siguen por puesto aunque le apaguen el catalogo`() {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - permisosDelCatalogo)
        assertTrue(roleManager.seesAdminPanelLinks)
        sesion("CASHIER", PermisosRealesDelServer.CASHIER + "tpv-products:write")
        assertFalse(roleManager.seesAdminPanelLinks)
    }
}
