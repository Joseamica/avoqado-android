package com.avoqado.pos.articles

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.DiscountScope
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.discounts.alcanceElegible
import com.avoqado.pos.articles.presentation.discounts.avisoSinMenu
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.domain.PermisosRealesDelServer
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:5fad4f26:D7 (1-dic-2026): una gerente con permisos a la medida que SÍ crea descuentos (`discounts:create`) pero NO lee el
 * menú (`menu:read`) abría «Más → Artículos → Descuentos → +». La hoja pedía productos y categorías al abrirse, el SERVIDOR
 * contesta 403 a las dos (`mobile.routes.ts`) y el aviso GLOBAL de permisos salía encima de un alta que sí tiene permitida.
 *
 * Ahora esas listas se piden sólo si quien está adentro lee el menú, y de fondo (su 403 no abre el aviso global). Sin él, el
 * descuento nuevo es para toda la cuenta y uno que ya existe conserva sus artículos o categorías.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DescuentoSinLeerElMenuTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val secureStorage = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "venue-1" }

    private fun sesion(rol: String, permisos: List<String>, vigente: Boolean = permisos.isNotEmpty()) {
        every { secureStorage.userRole } returns rol
        every { secureStorage.venuePermissions } returns permisos
        every { secureStorage.listaDePermisosVigente } returns vigente
    }

    /** La gerente del caso: la lista de fábrica de Gerente con `menu:read` apagado. */
    private fun gerenteSinMenu() = sesion("MANAGER", PermisosRealesDelServer.MANAGER - "menu:read")

    // ── El candado: espejo EXACTO de `menu:read` ────────────────────────────────────────────────

    @Test
    fun `gerente que crea descuentos pero no lee el menu - el candado dice que no`() {
        gerenteSinMenu()
        val roleManager = RoleManager(secureStorage)
        assertTrue("sí puede crear el descuento", roleManager.hasVenuePermission("discounts:create"))
        assertFalse(roleManager.canReadMenu)
    }

    @Test
    fun `con la lista de fabrica los 9 puestos leen el menu`() {
        for ((rol, permisos) in PermisosRealesDelServer.PorRol) {
            sesion(rol, permisos)
            assertTrue(rol, RoleManager(secureStorage).canReadMenu)
        }
    }

    @Test
    fun `sesion vieja sin lista de permisos - decide el puesto y de fabrica todos leen el menu`() {
        for (rol in PermisosRealesDelServer.PorRol.keys) {
            sesion(rol, emptyList(), vigente = false)
            assertTrue(rol, RoleManager(secureStorage).canReadMenu)
        }
    }

    @Test
    fun `una lista vigente y vacia es un no`() {
        sesion("MANAGER", emptyList(), vigente = true)
        assertFalse(RoleManager(secureStorage).canReadMenu)
    }

    // ── El repositorio: el candado de quien está adentro y las lecturas de fondo ────────────────

    /** Lo que salió a la red; contesta 200 con una lista vacía. */
    private val enviadas = mutableListOf<Request>()
    private val cliente = mockk<OkHttpClient> {
        every { newCall(any()) } answers {
            val peticion = firstArg<Request>()
            enviadas += peticion
            mockk<Call> {
                every { execute() } returns Response.Builder()
                    .request(peticion).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("[]".toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }
    }

    private fun repositorio() = ArticlesRepository(secureStorage, cliente, mockk<PayloadCache>(relaxed = true))

    @Test
    fun `el repositorio sabe si quien esta adentro lee el menu`() {
        gerenteSinMenu()
        assertFalse(repositorio().quienEstaPuedeLeerElMenu())
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        assertTrue(repositorio().quienEstaPuedeLeerElMenu())
    }

    @Test
    fun `de fondo - productos y categorias salen marcados y su 403 no abre el aviso global`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val repo = repositorio()
        repo.fetchProducts(background = true)
        repo.fetchCategories(background = true)

        assertEquals(2, enviadas.size)
        assertTrue(enviadas[0].url.encodedPath.endsWith("/products"))
        assertTrue(enviadas[1].url.encodedPath.endsWith("/categories"))
        for (peticion in enviadas) assertNotNull(peticion.url.encodedPath, peticion.header(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test
    fun `sin pedirlo de fondo - la seccion Productos pide como siempre`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val repo = repositorio()
        repo.fetchProducts()
        repo.fetchCategories()
        assertEquals(2, enviadas.size)
        for (peticion in enviadas) assertNull(peticion.header(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    // ── El ViewModel: la hoja pide las listas sólo con el menú ──────────────────────────────────

    private val repository = mockk<ArticlesRepository>(relaxed = true) {
        every { products } returns MutableStateFlow(emptyList())
        every { categories } returns MutableStateFlow(emptyList())
        every { errorMessage } returns MutableStateFlow(null)
    }

    private fun viewModel(leeElMenu: Boolean): ArticlesViewModel {
        every { repository.quienEstaPuedeLeerElMenu() } returns leeElMenu
        val plan = mockk<SecureStorage> {
            every { planSnapshot } returns null
            every { planTier } returns null
            every { planExempt } returns false
        }
        val fabrica = mockk<RefreshGateFactory> { every { create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }) }
        return ArticlesViewModel(repository, PlanManager(plan), fabrica, mockk<RoleManager> { every { puedeEnArticulos(any()) } returns true })
    }

    @Test
    fun `sin leer el menu la hoja de descuento no pide productos ni categorias`() = runTest {
        val vm = viewModel(leeElMenu = false)
        assertFalse(vm.puedeLeerElMenu)

        vm.cargarListasDelDescuento()
        advanceUntilIdle()

        // Sin petición no hay 403, ni aviso global encima de la hoja.
        coVerify(exactly = 0) { repository.fetchProducts(any()) }
        coVerify(exactly = 0) { repository.fetchCategories(any()) }
    }

    @Test
    fun `con el menu la hoja pide productos y categorias de fondo`() = runTest {
        val vm = viewModel(leeElMenu = true)
        assertTrue(vm.puedeLeerElMenu)

        vm.cargarListasDelDescuento()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.fetchProducts(background = true) }
        coVerify(exactly = 1) { repository.fetchCategories(background = true) }
        coVerify(exactly = 0) { repository.fetchProducts(background = false) }
        coVerify(exactly = 0) { repository.fetchCategories(background = false) }
    }

    // ── La hoja: qué alcance se puede elegir y qué le dice a la gerente ─────────────────────────

    @Test
    fun `descuento nuevo sin leer el menu - solo para toda la cuenta`() {
        assertTrue(alcanceElegible(DiscountScope.ORDER, puedeLeerElMenu = false, alcanceGuardado = null))
        assertFalse(alcanceElegible(DiscountScope.ITEM, puedeLeerElMenu = false, alcanceGuardado = null))
        assertFalse(alcanceElegible(DiscountScope.CATEGORY, puedeLeerElMenu = false, alcanceGuardado = null))
        assertEquals(
            "Tu puesto no puede ver el menú: este descuento sólo puede ser para toda la cuenta.",
            avisoSinMenu(puedeLeerElMenu = false, alcanceGuardado = null),
        )
    }

    @Test
    fun `descuento de articulos que ya existe sin leer el menu - se abre y conserva su seleccion`() {
        assertTrue("puede seguir siendo de artículos", alcanceElegible(DiscountScope.ITEM, false, DiscountScope.ITEM))
        assertTrue("o pasar a toda la cuenta", alcanceElegible(DiscountScope.ORDER, false, DiscountScope.ITEM))
        assertFalse("pero no elegir categorías que no ve", alcanceElegible(DiscountScope.CATEGORY, false, DiscountScope.ITEM))
        assertEquals(
            "Tu puesto no puede ver el menú: este descuento conserva los artículos que ya tiene, pero no los puedes cambiar.",
            avisoSinMenu(puedeLeerElMenu = false, alcanceGuardado = DiscountScope.ITEM),
        )
        assertEquals(
            "Tu puesto no puede ver el menú: este descuento conserva las categorías que ya tiene, pero no las puedes cambiar.",
            avisoSinMenu(puedeLeerElMenu = false, alcanceGuardado = DiscountScope.CATEGORY),
        )
    }

    @Test
    fun `con el menu todo se puede elegir y no hay aviso`() {
        for (alcance in listOf(DiscountScope.ORDER, DiscountScope.ITEM, DiscountScope.CATEGORY)) {
            assertTrue(alcance.name, alcanceElegible(alcance, puedeLeerElMenu = true, alcanceGuardado = null))
        }
        assertNull(avisoSinMenu(puedeLeerElMenu = true, alcanceGuardado = null))
        assertNull(avisoSinMenu(puedeLeerElMenu = true, alcanceGuardado = DiscountScope.ITEM))
    }
}
