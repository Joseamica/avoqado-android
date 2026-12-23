package com.avoqado.pos.core.domain

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:5fad4f26:D3 (1-dic-2026): el dueño le quitó a «Gerente» crear, editar y eliminar productos en
 * «Roles y permisos» del panel, y en el POS la gerente seguía viendo «Artículos» y «Crear producto», porque los dos
 * candados decidían por PUESTO. El SERVIDOR sí juzgaba bien (`mobile.routes.ts`: crear = `tpv-products:write`,
 * editar = `menu:update`, borrar = `menu:delete`, categorías = `menu:create|update|delete`).
 *
 * Ahora deciden por el permiso en la lista que el servidor manda para ese negocio. Hasta hz:a3cf9914:D28 (4c) además
 * pedían el piso gerencial; 4c lo quita: lo que el dueño marca en «Roles y permisos» es lo que el POS hace (medido el 15-dic:
 * ninguna lista debajo de gerente trae un permiso de Artículos, y de fábrica ningún puesto de piso lo tiene). Sin lista
 * (sesión anterior al campo) se sigue decidiendo por puesto. Con la lista de fábrica no cambia nada para ningún puesto: la
 * tabla de abajo lo fija con `PermisosRealesDelServer`.
 */
class ArticulosPorPermisoTest {

    private val secureStorage = mockk<SecureStorage>()
    private val roleManager = RoleManager(secureStorage)

    /** [conSecciones]: la lista ya viene del SERVIDOR de 4c (Artículos decide por permiso); en false, la de antes (piso de gerente). */
    private fun sesion(rol: String, permisos: List<String>, vigente: Boolean = permisos.isNotEmpty(), conSecciones: Boolean = true) {
        every { secureStorage.listaConSecciones } returns conSecciones
        every { secureStorage.userRole } returns rol
        every { secureStorage.venuePermissions } returns permisos
        every { secureStorage.listaDePermisosVigente } returns vigente
    }

    private val permisosDelCatalogo = setOf("menu:create", "menu:update", "menu:delete", "tpv-products:write")

    /** Todo lo que deja escribir algo dentro de «Artículos», con sus comodines de fábrica. */
    private val todoLoDeArticulos = setOf(
        "tpv-products:write", "menu:create", "menu:update", "menu:delete", "menu:*",
        "discounts:create", "discounts:update", "discounts:delete", "discounts:*",
        "coupons:create", "coupons:update", "coupons:delete", "coupons:*",
        "creditPacks:create", "creditPacks:update", "creditPacks:delete", "creditPacks:*",
    )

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
    fun `4c - un cajero al que el dueno le dio crear productos en TPV ve Crear producto y Articulos`() {
        sesion("CASHIER", PermisosRealesDelServer.CASHIER + "tpv-products:write")
        assertTrue(roleManager.canCreateProducts)
        assertTrue(roleManager.canAccessArticles)
        assertTrue(roleManager.puedeEnArticulos("tpv-products:write"))
        assertFalse("editar sigue pidiendo su permiso", roleManager.puedeEnArticulos("menu:update"))
    }

    @Test
    fun `4c - un cajero con solo cambiar descuentos ve Articulos y nada mas que descuentos`() {
        sesion("CASHIER", PermisosRealesDelServer.CASHIER + "discounts:update" + "discounts:read")
        assertTrue(roleManager.canAccessArticles)
        assertTrue(roleManager.puedeEnArticulos("discounts:update"))
        assertFalse(roleManager.puedeEnArticulos("menu:create"))
        assertFalse(roleManager.canCreateProducts)
    }

    // ── La fila «Artículos» de «Más»: sale si puede cambiar ALGO del catálogo ───────────────────

    @Test
    fun `gerente sin ningun permiso para cambiar algo de Articulos ya no ve la fila`() {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - todoLoDeArticulos)
        assertFalse(roleManager.canAccessArticles)
    }

    @Test
    fun `gerente sin catalogo pero que administra descuentos, cupones o paquetes sigue viendo Articulos`() {
        for (unico in listOf("discounts:update", "coupons:create", "creditPacks:delete")) {
            sesion("MANAGER", PermisosRealesDelServer.MANAGER - todoLoDeArticulos + unico)
            assertTrue("con sólo $unico", roleManager.canAccessArticles)
        }
    }

    @Test
    fun `gerente sin editar pero con crear en TPV todavia ve Articulos`() {
        // El caso que lo destapó: negados menu:create/update/delete, concedido tpv-products:write.
        sesion("MANAGER", gerenteSin("menu:create", "menu:update", "menu:delete"))
        assertTrue(roleManager.canAccessArticles)
    }

    @Test
    fun `con uno solo de los permisos de catalogo basta para ver Articulos`() {
        for (unico in permisosDelCatalogo) {
            sesion("MANAGER", PermisosRealesDelServer.MANAGER - todoLoDeArticulos + unico)
            assertTrue("con sólo $unico", roleManager.canAccessArticles)
        }
    }

    @Test
    fun `leer el menu no basta para ver Articulos`() {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - todoLoDeArticulos)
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

    @Test
    fun `una lista vigente y vacia es un no - el rol quedo sin permisos`() {
        sesion("MANAGER", emptyList(), vigente = true)
        assertFalse(roleManager.canAccessArticles)
        assertFalse(roleManager.canCreateProducts)
    }

    // ── Los atajos al panel web «sólo para quien administra» NO cambian: siguen por puesto ──────

    @Test
    fun `los atajos al panel web siguen por puesto aunque le apaguen el catalogo`() {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - todoLoDeArticulos)
        assertTrue(roleManager.seesAdminPanelLinks)
        sesion("CASHIER", PermisosRealesDelServer.CASHIER + "tpv-products:write")
        assertFalse(roleManager.seesAdminPanelLinks)
    }
}
