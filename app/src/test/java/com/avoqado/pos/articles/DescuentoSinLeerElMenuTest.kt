package com.avoqado.pos.articles

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.model.DiscountScope
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.avisoDeListaNegada
import com.avoqado.pos.articles.presentation.coupons.avisoCuponSinDescuentos
import com.avoqado.pos.articles.presentation.creditpacks.AVISO_PAQUETE_SIN_MENU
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
 * Lo mismo pasaba al abrir una SECCIÓN: «Cupones» pide los descuentos para su selector (`discounts:read`), «Paquetes de
 * crédito» pide los productos (`menu:read`), y la lista principal de una sección que el puesto no puede leer («Descuentos» con
 * `discounts:create` sin `discounts:read`).
 *
 * Ahora: toda lectura de una lista de Artículos va de fondo (su 403 no abre el aviso global); la lista de un selector se pide
 * sólo con su permiso de lectura y el selector dice por qué está vacío; y la sección cuya lista el servidor niega lo dice en
 * su lugar.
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

    // ── El repositorio: toda lectura de una lista va de fondo, y el «no» del puesto se recuerda ─

    /** Lo que salió a la red. */
    private val enviadas = mutableListOf<Request>()

    /** Lo que contesta cada ruta (por su final); lo demás, 200 con una lista vacía. */
    private val respuestas = mutableMapOf<String, Pair<Int, String>>()

    private val cliente = mockk<OkHttpClient> {
        every { newCall(any()) } answers {
            val peticion = firstArg<Request>()
            enviadas += peticion
            val ruta = peticion.url.encodedPath
            val (codigo, cuerpo) = respuestas.entries.firstOrNull { ruta.endsWith(it.key) }?.value ?: (200 to "[]")
            mockk<Call> {
                every { execute() } returns Response.Builder()
                    .request(peticion).protocol(Protocol.HTTP_1_1).code(codigo).message("x")
                    .body(cuerpo.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }
    }

    private fun repositorio() = ArticlesRepository(secureStorage, cliente, mockk<PayloadCache>(relaxed = true))

    /** El 403 de `checkPermission` (`authorizeRole.middleware.ts`). */
    private fun sinPermiso(permiso: String) = 403 to """{"error":"Forbidden","message":"Permission '$permiso' required"}"""

    @Test
    fun `toda lectura de una lista de Articulos sale de fondo - su 403 no abre el aviso global`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val repo = repositorio()
        repo.fetchProducts()
        repo.fetchCategories()
        repo.fetchModifierGroups()
        repo.fetchDiscounts()
        repo.fetchCoupons()
        repo.fetchCreditPacks()
        repo.searchRawMaterials("le")

        assertEquals(7, enviadas.size)
        for (peticion in enviadas) {
            assertEquals(peticion.url.encodedPath, "1", peticion.header(ForbiddenInterceptor.BACKGROUND_HEADER))
        }
    }

    @Test
    fun `descuentos negados al puesto - la lista se vacia, la seccion lo sabe y no sale el error rojo`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - "discounts:read")
        val repo = repositorio()
        respuestas["/discounts"] = 200 to """[{"id":"d1","name":"Martes"}]"""
        repo.fetchDiscounts()
        assertEquals(1, repo.discounts.value.size)

        respuestas["/discounts"] = sinPermiso("discounts:read")
        repo.fetchDiscounts()

        assertEquals(setOf(ArticleSection.DISCOUNTS), repo.listasNegadas.value)
        assertTrue("lo que el servidor ya no deja ver no se queda en pantalla", repo.discounts.value.isEmpty())
        assertNull("la sección lo dice; sin el aviso rojo «Error al cargar»", repo.errorMessage.value)

        respuestas["/discounts"] = 200 to "[]"
        repo.fetchDiscounts()
        assertTrue("una lectura buena quita la marca", repo.listasNegadas.value.isEmpty())
    }

    @Test
    fun `cada lista negada marca su seccion`() = runTest {
        sesion("MANAGER", emptyList(), vigente = true)
        respuestas["/products"] = sinPermiso("menu:read")
        respuestas["/categories"] = sinPermiso("menu:read")
        respuestas["/modifier-groups"] = sinPermiso("menu:read")
        respuestas["/discounts"] = sinPermiso("discounts:read")
        respuestas["/coupons"] = sinPermiso("coupons:read")
        respuestas["/credit-packs"] = sinPermiso("creditPacks:read")
        val repo = repositorio()

        repo.fetchProducts()
        repo.fetchCategories()
        repo.fetchModifierGroups()
        repo.fetchDiscounts()
        repo.fetchCoupons()
        repo.fetchCreditPacks()

        assertEquals(
            setOf(
                ArticleSection.PRODUCTS, ArticleSection.CATEGORIES, ArticleSection.MODIFIERS,
                ArticleSection.DISCOUNTS, ArticleSection.COUPONS, ArticleSection.CREDIT_PACKS,
            ),
            repo.listasNegadas.value,
        )
        assertNull(repo.errorMessage.value)
    }

    @Test
    fun `un 403 del candado de plan o de un intermediario no es del puesto`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val repo = repositorio()

        respuestas["/discounts"] = 403 to """{"error":"Forbidden","message":"Plan","featureCode":"PROMOTIONS"}"""
        repo.fetchDiscounts()
        assertTrue("el candado de plan lo resuelve el upsell, no el puesto", repo.listasNegadas.value.isEmpty())
        assertEquals("Error al cargar descuentos", repo.errorMessage.value)

        repo.clearError()
        respuestas["/discounts"] = 403 to "<html>Forbidden</html>"
        repo.fetchDiscounts()
        assertTrue("un portal de WiFi o un proxy no habla del puesto", repo.listasNegadas.value.isEmpty())
    }

    @Test
    fun `al cambiar de sesion se borran las marcas de quien salio`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - "discounts:read")
        every { secureStorage.generacion } returns 1L
        respuestas["/discounts"] = sinPermiso("discounts:read")
        val repo = repositorio()
        repo.fetchDiscounts()
        assertEquals(setOf(ArticleSection.DISCOUNTS), repo.listasNegadas.value)

        every { secureStorage.generacion } returns 2L
        assertTrue(repo.vaciarSiCambioLaSesion())
        assertTrue(repo.listasNegadas.value.isEmpty())
    }

    // ── El ViewModel: las listas de un selector se piden sólo con su permiso de lectura ─────────

    private val repository = mockk<ArticlesRepository>(relaxed = true) {
        every { products } returns MutableStateFlow(emptyList())
        every { categories } returns MutableStateFlow(emptyList())
        every { errorMessage } returns MutableStateFlow(null)
    }

    private fun viewModel(leeElMenu: Boolean = true, leeDescuentos: Boolean = true): ArticlesViewModel {
        val plan = mockk<SecureStorage> {
            every { planSnapshot } returns null
            every { planTier } returns null
            every { planExempt } returns false
        }
        val fabrica = mockk<RefreshGateFactory> { every { create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }) }
        val roleManager = mockk<RoleManager> {
            every { puedeEnArticulos(any()) } returns true
            every { puedeEnArticulos("discounts:read") } returns leeDescuentos
            every { canReadMenu } returns leeElMenu
        }
        return ArticlesViewModel(repository, PlanManager(plan), fabrica, roleManager)
    }

    @Test
    fun `el ViewModel lee el menu con la misma regla - canReadMenu`() {
        assertFalse(viewModel(leeElMenu = false).puedeLeerElMenu)
        assertTrue(viewModel(leeElMenu = true).puedeLeerElMenu)
    }

    @Test
    fun `sin leer el menu la hoja de descuento no pide productos ni categorias`() = runTest {
        val vm = viewModel(leeElMenu = false)

        vm.cargarListasDelDescuento()
        advanceUntilIdle()

        // Sin petición no hay 403, ni aviso global encima de la hoja.
        coVerify(exactly = 0) { repository.fetchProducts() }
        coVerify(exactly = 0) { repository.fetchCategories() }
    }

    @Test
    fun `con el menu la hoja pide productos y categorias`() = runTest {
        val vm = viewModel(leeElMenu = true)

        vm.cargarListasDelDescuento()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.fetchProducts() }
        coVerify(exactly = 1) { repository.fetchCategories() }
    }

    @Test
    fun `Cupones sin ver los descuentos - pide los cupones y no los descuentos de su selector`() = runTest {
        val vm = viewModel(leeDescuentos = false)
        assertFalse(vm.puedeLeerDescuentos)

        vm.selectSection(ArticleSection.COUPONS)
        vm.refreshNow()
        advanceUntilIdle()

        coVerify(exactly = 2) { repository.fetchCoupons() }
        coVerify(exactly = 0) { repository.fetchDiscounts() }
    }

    @Test
    fun `Paquetes de credito sin ver el menu - pide los paquetes y no los productos de su selector`() = runTest {
        val vm = viewModel(leeElMenu = false)

        vm.selectSection(ArticleSection.CREDIT_PACKS)
        vm.refreshNow()
        advanceUntilIdle()

        coVerify(exactly = 2) { repository.fetchCreditPacks(any()) }
        coVerify(exactly = 0) { repository.fetchProducts() }
    }

    @Test
    fun `con sus permisos de lectura los selectores se llenan como siempre`() = runTest {
        val vm = viewModel()
        vm.selectSection(ArticleSection.COUPONS)
        vm.selectSection(ArticleSection.CREDIT_PACKS)
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.fetchDiscounts() }
        coVerify(exactly = 1) { repository.fetchProducts() }
    }

    // ── Lo que lee la gerente ───────────────────────────────────────────────────────────────────

    @Test
    fun `la seccion cuya lista niega el servidor lo dice en su lugar`() {
        assertEquals("Tu puesto puede crear descuentos pero no ver la lista.", avisoDeListaNegada(ArticleSection.DISCOUNTS, puedeCrear = true))
        assertEquals("Tu puesto no puede ver los descuentos.", avisoDeListaNegada(ArticleSection.DISCOUNTS, puedeCrear = false))
        assertEquals("Tu puesto puede crear artículos pero no ver la lista.", avisoDeListaNegada(ArticleSection.PRODUCTS, puedeCrear = true))
        assertEquals("Tu puesto no puede ver los paquetes de crédito.", avisoDeListaNegada(ArticleSection.CREDIT_PACKS, puedeCrear = false))
    }

    @Test
    fun `los selectores sin lista dicen por que`() {
        assertEquals(
            "Tu puesto no puede ver los descuentos: no puedes elegir a cuál aplica el cupón.",
            avisoCuponSinDescuentos(editando = false),
        )
        assertEquals(
            "Tu puesto no puede ver los descuentos: este cupón conserva el que ya tiene.",
            avisoCuponSinDescuentos(editando = true),
        )
        assertEquals("Tu puesto no puede ver el menú: no puedes agregar artículos al paquete.", AVISO_PAQUETE_SIN_MENU)
    }

    // ── La hoja de descuento: qué alcance se puede elegir y qué le dice a la gerente ────────────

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
