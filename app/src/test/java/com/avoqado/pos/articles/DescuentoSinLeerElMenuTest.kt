package com.avoqado.pos.articles

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.ArticlesRepository.Lectura
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.model.CreditPackItem
import com.avoqado.pos.articles.data.model.DiscountScope
import com.avoqado.pos.articles.data.model.DiscountType
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.avisoDeListaNegada
import com.avoqado.pos.articles.presentation.coupons.avisoCuponSinDescuentos
import com.avoqado.pos.articles.presentation.coupons.cuponSePuedeGuardar
import com.avoqado.pos.articles.presentation.creditpacks.AVISO_PAQUETE_CAMBIOS_DESCARTADOS
import com.avoqado.pos.articles.presentation.creditpacks.avisoPaqueteSinMenu
import com.avoqado.pos.articles.presentation.creditpacks.hayCambiosDeRenglones
import com.avoqado.pos.articles.presentation.creditpacks.paqueteSePuedeGuardar
import com.avoqado.pos.articles.presentation.creditpacks.renglonNoDisponible
import com.avoqado.pos.articles.presentation.creditpacks.marcarRenglonNoDisponible
import com.avoqado.pos.articles.presentation.creditpacks.AVISO_RENGLON_NO_DISPONIBLE
import com.avoqado.pos.articles.presentation.creditpacks.renglonesDelPaquete
import com.avoqado.pos.articles.presentation.discounts.alcanceAlPerderElMenu
import com.avoqado.pos.articles.presentation.discounts.alcanceElegible
import com.avoqado.pos.articles.presentation.discounts.alcanceTocado
import com.avoqado.pos.articles.presentation.discounts.avisoSinMenu
import com.avoqado.pos.articles.presentation.selectorDisponible
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.pos.data.model.Product
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.SelloDePeticion
import com.avoqado.pos.core.domain.PermisosRealesDelServer
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.inventory.presentation.AVISO_ETIQUETAS_SIN_MENU
import com.avoqado.pos.inventory.presentation.PriceLabelViewModel
import com.avoqado.pos.pos.data.ProductsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Interceptor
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
 * Ahora: toda lectura de una lista de Artículos va de fondo (su 403 no abre el aviso global ni el PIN); la lista de un
 * selector se pide sólo con su permiso de lectura y el selector dice por qué está vacío, también si el servidor la negó; la
 * sección cuya lista el servidor niega lo dice en su lugar, sólo si el «no» es por ESE permiso de lectura; y editar sin tocar
 * el alcance o los renglones no los vuelve a mandar (Codex r1 de D7).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DescuentoSinLeerElMenuTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val secureStorage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "venue-1"
        every { accessToken } returns "token"
        // El candado de la sesión, como el de verdad: corre el efecto sólo si sigue la generación del sello.
        every { siSigueLaGeneracion(any(), any()) } answers {
            (this@mockk.generacion == firstArg<Long>()).also { sigue -> if (sigue) secondArg<() -> Unit>()() }
        }
    }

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

    private fun responder(peticion: Request): Response {
        val ruta = peticion.url.encodedPath
        val (codigo, cuerpo) = respuestas.entries.firstOrNull { ruta.endsWith(it.key) }?.value ?: (200 to "[]")
        return Response.Builder()
            .request(peticion).protocol(Protocol.HTTP_1_1).code(codigo).message("x")
            .body(cuerpo.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private val cliente = mockk<OkHttpClient> {
        every { newCall(any()) } answers {
            val peticion = firstArg<Request>()
            enviadas += peticion
            mockk<Call> { every { execute() } returns responder(peticion) }
        }
    }

    private fun repositorio(client: OkHttpClient = cliente) = ArticlesRepository(secureStorage, client, mockk<PayloadCache>(relaxed = true))

    /** El 403 de `checkPermission` (`checkPermission.middleware.ts`): trae `required`. */
    private fun sinPermiso(permiso: String, overridable: Boolean = false) =
        403 to """{"error":"Forbidden","message":"Permission '$permiso' required","required":"$permiso","userRole":"MANAGER"${if (overridable) ""","overridable":true""" else ""}}"""

    /** El 403 de `validateVenueAccess.middleware.ts`: nuestro, pero no habla de un permiso del puesto. */
    private val sinAccesoAlNegocio = 403 to """{"success":false,"message":"No tienes acceso a este establecimiento"}"""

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

        assertEquals(6, enviadas.size)
        for (peticion in enviadas) {
            assertEquals(peticion.url.encodedPath, "1", peticion.header(ForbiddenInterceptor.BACKGROUND_HEADER))
        }
    }

    @Test
    fun `buscar materia prima la inicia la persona - va en primer plano y conserva el PIN de gerente`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        repositorio().fetchRawMaterials()
        assertNull(enviadas.single().header(ForbiddenInterceptor.BACKGROUND_HEADER))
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
    fun `cada lista negada por su permiso de lectura marca su seccion`() = runTest {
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
    fun `un 403 por OTRO permiso, de plan o de un intermediario no es del puesto`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val repo = repositorio()

        respuestas["/discounts"] = sinPermiso("menu:read")
        repo.fetchDiscounts()
        assertTrue("el «no» tiene que ser por ESTE permiso de lectura", repo.listasNegadas.value.isEmpty())

        respuestas["/discounts"] = 403 to """{"error":"Forbidden","message":"Plan","featureCode":"PROMOTIONS"}"""
        repo.fetchDiscounts()
        assertTrue("el candado de plan lo resuelve el upsell, no el puesto", repo.listasNegadas.value.isEmpty())
        assertEquals(Lectura.Fallida(FalloDeLectura.SERVIDOR), repo.lecturas.value[ArticleSection.DISCOUNTS])

        respuestas["/discounts"] = 403 to "<html>Forbidden</html>"
        repo.fetchDiscounts()
        assertTrue("un portal de WiFi o un proxy no habla del puesto", repo.listasNegadas.value.isEmpty())
    }

    @Test
    fun `sin acceso al negocio - no culpa al puesto ni vacia los paquetes que usa la ficha del cliente`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val repo = repositorio()
        respuestas["/credit-packs"] = 200 to """[{"id":"q1","name":"10 clases"}]"""
        repo.fetchCreditPacks()
        assertEquals(1, repo.creditPacks.value.size)

        respuestas["/credit-packs"] = sinAccesoAlNegocio
        repo.fetchCreditPacks()

        assertTrue(repo.listasNegadas.value.isEmpty())
        assertEquals("la lista compartida no se vacía por un «no» que no es del puesto", 1, repo.creditPacks.value.size)
    }

    @Test
    fun `productos sin acceso al negocio - aviso generico, sin culpar al puesto ni ensenar la copia guardada`() = runTest {
        // D4 decide la copia guardada con cualquier «no» NUESTRO (el servidor contestó: no es sin red); el aviso por puesto
        // sólo con `required` = `menu:read`.
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val repo = repositorio()
        respuestas["/products"] = sinAccesoAlNegocio
        repo.fetchProducts()

        assertTrue(repo.listasNegadas.value.isEmpty())
        assertEquals(Lectura.Fallida(FalloDeLectura.SERVIDOR), repo.lecturas.value[ArticleSection.PRODUCTS])
        assertFalse(repo.vistaSinConexion.value)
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

    // ── Con el interceptor REAL: un 403 `overridable` de una lista de fondo no abre aviso ni PIN ─

    private class CoordinadorQueAnota : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        var pidioPin: String? = null
        override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? {
            pidioPin = permission
            return "tok"
        }
    }

    @Test
    fun `con el interceptor real - el 403 overridable de una lista no abre el aviso global ni el PIN de gerente`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - "discounts:read")
        respuestas["/discounts"] = sinPermiso("discounts:read", overridable = true)
        val aviso = ErrorNotifier()
        val coordinador = CoordinadorQueAnota()
        val conInterceptor = OkHttpClient.Builder()
            .addInterceptor(ForbiddenInterceptor(aviso, coordinador))
            // El «servidor»: contesta sin red.
            .addInterceptor(Interceptor { cadena -> responder(cadena.request()) })
            .build()
        val repo = repositorio(conInterceptor)

        repo.fetchDiscounts()

        assertNull("sin el aviso global encima de la sección", aviso.forbiddenError.value)
        assertNull("sin pedirle el PIN a nadie por una lectura de fondo", coordinador.pidioPin)
        assertEquals("la sección sí lo dice", setOf(ArticleSection.DISCOUNTS), repo.listasNegadas.value)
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

    @Test
    fun `un selector sin lista - por permiso local o porque el servidor ya la nego`() {
        assertTrue(selectorDisponible(true, emptySet(), ArticleSection.PRODUCTS, ArticleSection.CATEGORIES))
        assertFalse("sin permiso local", selectorDisponible(false, emptySet(), ArticleSection.DISCOUNTS))
        assertFalse(
            "el permiso guardado en el POS quedó viejo: el servidor ya dijo que no",
            selectorDisponible(true, setOf(ArticleSection.CATEGORIES), ArticleSection.PRODUCTS, ArticleSection.CATEGORIES),
        )
        assertTrue("el «no» de otra lista no cuenta", selectorDisponible(true, setOf(ArticleSection.COUPONS), ArticleSection.DISCOUNTS))
    }

    // ── Editar un descuento sin tocar su alcance no lo vuelve a mandar (Codex r1 #1) ────────────

    private fun guardarYCapturar(vm: ArticlesViewModel, enviarAlcance: Boolean): Map<String, *> {
        val cuerpo = slot<String>()
        coEvery { repository.updateDiscount("d1", capture(cuerpo)) } returns true
        vm.updateDiscount(
            discountId = "d1", name = "Martes 2", type = DiscountType.PERCENTAGE, value = 10.0, scope = DiscountScope.ITEM,
            active = true, requiresApproval = false, targetItemIds = listOf("p1"), enviarAlcance = enviarAlcance,
        )
        return Json.parseToJsonElement(cuerpo.captured).jsonObject
    }

    @Test
    fun `editar sin tocar el alcance - el cuerpo que sale no trae scope ni los ids`() = runTest {
        // GERENTE sin `menu:read` cambia sólo el nombre; mientras, el DUEÑO cambió los artículos en el panel. Si el POS
        // reenviara lo que tenía al abrir, deshacería el cambio del dueño (el servidor escribe lo que llega).
        val cuerpo = guardarYCapturar(viewModel(leeElMenu = false), enviarAlcance = false)
        assertEquals("\"Martes 2\"", cuerpo["name"].toString())
        assertFalse(cuerpo.containsKey("scope"))
        assertFalse(cuerpo.containsKey("targetItemIds"))
        assertFalse(cuerpo.containsKey("targetCategoryIds"))
    }

    @Test
    fun `editar tocando el alcance - el cuerpo sí lo trae`() = runTest {
        val cuerpo = guardarYCapturar(viewModel(), enviarAlcance = true)
        assertEquals("\"ITEM\"", cuerpo["scope"].toString())
        assertEquals("[\"p1\"]", cuerpo["targetItemIds"].toString())
    }

    @Test
    fun `alcance tocado - cambia el alcance o la seleccion, no el nombre`() {
        val guardado = AdminDiscount(id = "d1", scope = "ITEM", targetItemIds = listOf("p1", "p2"))
        assertFalse(alcanceTocado(guardado, DiscountScope.ITEM, setOf("p2", "p1"), emptySet()))
        assertTrue(alcanceTocado(guardado, DiscountScope.ORDER, setOf("p1", "p2"), emptySet()))
        assertTrue(alcanceTocado(guardado, DiscountScope.ITEM, setOf("p1"), emptySet()))
        assertFalse("las categorías que probó y descartó no cuentan", alcanceTocado(guardado, DiscountScope.ITEM, setOf("p1", "p2"), setOf("c1")))
    }

    @Test
    fun `alcance tocado - solo cuenta la seleccion del alcance final (Codex r2)`() {
        // GERENTE abre uno por «Categorías», prueba «Artículos» y elige uno, regresa a «Categorías» sin tocarlas: si eso
        // contara, «Guardar» reenviaría las categorías viejas encima de las que el DUEÑO cambió en el panel.
        val guardado = AdminDiscount(id = "d1", scope = "CATEGORY", targetCategoryIds = listOf("c1"))
        assertFalse(alcanceTocado(guardado, DiscountScope.CATEGORY, setOf("p9"), setOf("c1")))
        assertTrue(alcanceTocado(guardado, DiscountScope.CATEGORY, setOf("p9"), setOf("c2")))
    }

    @Test
    fun `editar - al llegar el no del menu vuelve al alcance guardado y Guardar no manda scope (Codex r3)`() {
        // Guardado por «Artículo» → el GERENTE toca «Categoría» → llega el 403 de `menu:read`. Antes la hoja ponía «Orden» sola
        // y «Guardar» dejaba el descuento para toda la cuenta.
        val guardado = AdminDiscount(id = "d1", scope = "ITEM", targetItemIds = listOf("p1"))
        val alcance = alcanceAlPerderElMenu(DiscountScope.CATEGORY, alcanceGuardado = guardado.discountScope)
        assertEquals(DiscountScope.ITEM, alcance)
        // La selección vuelve a la guardada (la hoja lo hace al mismo tiempo): nada que reenviar.
        assertFalse(alcanceTocado(guardado, alcance, setOf("p1"), emptySet()))

        assertEquals("el que ya tenía se conserva", DiscountScope.ITEM, alcanceAlPerderElMenu(DiscountScope.ITEM, DiscountScope.ITEM))
        assertEquals("«Orden» no pide el menú: si lo eligió, se respeta", DiscountScope.ORDER, alcanceAlPerderElMenu(DiscountScope.ORDER, DiscountScope.ITEM))
    }

    @Test
    fun `nuevo - al llegar el no del menu el alcance no cambia solo y Crear sigue apagado hasta elegir Orden (Codex r3)`() {
        val alcance = alcanceAlPerderElMenu(DiscountScope.ITEM, alcanceGuardado = null)
        assertEquals("no cambia a «Orden» sin que lo elija", DiscountScope.ITEM, alcance)
        assertFalse("«Crear» apagado (alcanceValido)", alcanceElegible(alcance, puedeLeerElMenu = false, alcanceGuardado = null))
        assertTrue("al tocar «Orden» se puede crear", alcanceElegible(DiscountScope.ORDER, puedeLeerElMenu = false, alcanceGuardado = null))
        assertEquals(
            "Tu puesto no puede ver el menú: este descuento sólo puede ser para toda la cuenta. Elige «Cuenta» para crearlo.",
            avisoSinMenu(puedeLeerElMenu = false, alcanceGuardado = null, alcanceActual = DiscountScope.ITEM),
        )
        assertEquals(
            "Tu puesto no puede ver el menú: este descuento sólo puede ser para toda la cuenta.",
            avisoSinMenu(puedeLeerElMenu = false, alcanceGuardado = null, alcanceActual = DiscountScope.ORDER),
        )
    }

    @Test
    fun `nuevo paquete - Crear pide al menos un articulo y el menu a la vista (Codex r3)`() {
        val uno = listOf(ArticlesViewModel.CreditPackItemInput("p1", 2))
        assertTrue(paqueteSePuedeGuardar("Yoga", guardando = false, editando = false, puedeLeerElMenu = true, renglones = uno, disponibles = setOf("p1")))
        assertFalse("el servidor rechaza items: []", paqueteSePuedeGuardar("Yoga", false, editando = false, puedeLeerElMenu = true, renglones = emptyList(), disponibles = setOf("p1")))
        assertFalse("con el menú bloqueado, el borrador se conserva pero no se crea", paqueteSePuedeGuardar("Yoga", false, editando = false, puedeLeerElMenu = false, renglones = uno, disponibles = setOf("p1")))
        assertTrue("al editar se puede guardar sin tocar los renglones", paqueteSePuedeGuardar("Yoga", false, editando = true, puedeLeerElMenu = false, renglones = emptyList(), disponibles = setOf("p1")))
        assertFalse(paqueteSePuedeGuardar(" ", false, editando = true, puedeLeerElMenu = true, renglones = uno, disponibles = setOf("p1")))
    }

    @Test
    fun `nuevo paquete - un articulo que ya no esta disponible apaga Crear hasta reemplazarlo o quitarlo (Codex r4)`() {
        // GERENTE agrega «Yoga» → pierde el menú → el DUEÑO desactiva «Yoga» → vuelve el menú: el renglón ya no tiene su
        // artículo en el catálogo y el SERVIDOR rechazaría el paquete.
        val renglones = listOf(ArticlesViewModel.CreditPackItemInput("p1", 2))
        assertFalse(paqueteSePuedeGuardar("Yoga", false, editando = false, puedeLeerElMenu = true, renglones = renglones, disponibles = setOf("p2")))
        assertTrue("al reemplazarlo", paqueteSePuedeGuardar("Yoga", false, editando = false, puedeLeerElMenu = true, renglones = listOf(ArticlesViewModel.CreditPackItemInput("p2", 2)), disponibles = setOf("p2")))
        assertTrue("al editar los renglones no se exigen", paqueteSePuedeGuardar("Yoga", false, editando = true, puedeLeerElMenu = true, renglones = renglones, disponibles = emptySet()))
        assertTrue(renglonNoDisponible("p1", disponibles = setOf("p2")))
        assertFalse(renglonNoDisponible("p1", disponibles = setOf("p1")))
        assertFalse("un renglón todavía sin elegir no es «no disponible»", renglonNoDisponible("", disponibles = setOf("p1")))
        assertEquals("Este producto ya no está disponible: elige otro o quítalo.", AVISO_RENGLON_NO_DISPONIBLE)
    }

    @Test
    fun `nuevo paquete - el aviso del articulo que ya no esta sale tambien con el catalogo cargado y vacio, no mientras carga (Codex r5)`() {
        // El DUEÑO desactivó el ÚLTIMO artículo: el catálogo terminó de cargar vacío.
        assertTrue(marcarRenglonNoDisponible(editando = false, productId = "p1", disponibles = emptySet(), cargandoCatalogo = false))
        assertFalse("mientras carga todavía no se sabe", marcarRenglonNoDisponible(false, "p1", emptySet(), cargandoCatalogo = true))
        assertFalse("al editar no se marca", marcarRenglonNoDisponible(editando = true, productId = "p1", disponibles = emptySet(), cargandoCatalogo = false))
        assertFalse(marcarRenglonNoDisponible(false, "p1", setOf("p1"), cargandoCatalogo = false))
    }

    // ── Cupón nuevo sin poder ver los descuentos (Codex r2) ─────────────────────────────────────

    @Test
    fun `cupon nuevo sin ver los descuentos no se puede crear aunque quede un id en el formulario`() {
        assertFalse(cuponSePuedeGuardar("PROMO", discountId = "d1", guardando = false, editando = false, puedeLeerDescuentos = false))
        assertTrue(cuponSePuedeGuardar("PROMO", discountId = "d1", guardando = false, editando = false, puedeLeerDescuentos = true))
        assertTrue("al editar el descuento no se cambia", cuponSePuedeGuardar("PROMO", "d1", guardando = false, editando = true, puedeLeerDescuentos = false))
        assertFalse(cuponSePuedeGuardar("PROMO", discountId = "", guardando = false, editando = false, puedeLeerDescuentos = true))
    }

    // ── Paquetes sin `menu:read`: renglones de lectura, sin `items` al editar y sin «Crear» ──────

    @Test
    fun `editar un paquete sin ver el menu no manda items`() {
        val leidos = listOf(CreditPackItem(id = "i1", productId = "p1", quantity = 2))
        val actuales = listOf(ArticlesViewModel.CreditPackItemInput("p1", 2))
        assertNull(renglonesDelPaquete(puedeLeerElMenu = false, leidos = leidos, actuales = emptyList()))
        assertNull("sin cambios tampoco", renglonesDelPaquete(puedeLeerElMenu = true, leidos = leidos, actuales = actuales))
        assertEquals(
            listOf(ArticlesViewModel.CreditPackItemInput("p1", 3)),
            renglonesDelPaquete(puedeLeerElMenu = true, leidos = leidos, actuales = listOf(ArticlesViewModel.CreditPackItemInput("p1", 3))),
        )
    }

    @Test
    fun `paquete - un cambio en los renglones que ya no se puede guardar se detecta (Codex r2)`() {
        val leidos = listOf(CreditPackItem(id = "i1", productId = "p1", quantity = 2))
        assertFalse(hayCambiosDeRenglones(leidos, listOf(ArticlesViewModel.CreditPackItemInput("p1", 2))))
        assertTrue("de 2 a 3 créditos", hayCambiosDeRenglones(leidos, listOf(ArticlesViewModel.CreditPackItemInput("p1", 3))))
        assertEquals(
            "Tu puesto no puede ver el menú: los cambios a los productos no se pueden guardar con este puesto; quedaron como estaban.",
            AVISO_PAQUETE_CAMBIOS_DESCARTADOS,
        )
    }

    // ── La copia guardada del catálogo: sólo un «no» de acceso del SERVIDOR la bloquea (Codex r2) ─

    /** Lo que Room tendría en disco, con el contrato de `CachedPayloadDao` para las llaves de `PayloadCache`. */
    private fun disco(): CachedPayloadDao {
        val filas = mutableMapOf<String, CachedPayloadEntity>()
        val dao = mockk<CachedPayloadDao>()
        coEvery { dao.get(any()) } answers { filas[firstArg()] }
        coEvery { dao.upsert(any()) } answers { firstArg<CachedPayloadEntity>().let { filas[it.cacheKey] = it } }
        coEvery { dao.delete(any()) } answers { filas.remove(firstArg<String>()); Unit }
        coEvery { dao.deleteOtherVenues(any()) } answers { filas.values.removeAll { it.venueId != firstArg<String>() }; Unit }
        return dao
    }

    private suspend fun conCatalogoGuardado(): PayloadCache {
        val cache = PayloadCache(disco())
        cache.save(
            PayloadCache.TYPE_PRODUCTS, "venue-1",
            Json.encodeToString(ListSerializer(Product.serializer()), listOf(Product(id = "p1", name = "Café", priceValue = 40.0))),
        )
        return cache
    }

    @Test
    fun `un 403 JSON de un intermediario no es del servidor - se ensena la copia guardada`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        respuestas["/products"] = 403 to """{"message":"Blocked by corporate proxy"}"""
        val repo = ArticlesRepository(secureStorage, cliente, conCatalogoGuardado())

        repo.fetchProducts()

        assertEquals(listOf("Café"), repo.products.value.map { it.name })
        assertTrue(repo.vistaSinConexion.value)
    }

    @Test
    fun `los no de acceso del SERVIDOR siguen bloqueando la copia guardada`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val delServidor = listOf(
            sinPermiso("menu:read"),
            403 to """{"error":"Forbidden","message":"No access to this venue"}""",
            sinAccesoAlNegocio,
            403 to """{"success":false,"message":"No tienes acceso a este venue"}""",
        )
        for (respuesta in delServidor) {
            respuestas["/products"] = respuesta
            val repo = ArticlesRepository(secureStorage, cliente, conCatalogoGuardado())
            repo.fetchProducts()
            assertTrue(respuesta.second, repo.products.value.isEmpty())
            assertFalse(respuesta.second, repo.vistaSinConexion.value)
        }
    }

    // ── «Etiquetas de precio»: el «no» del catálogo es de una sesión y una sucursal (Codex r2) ──

    @Test
    fun `el no del menu se borra al cambiar de sucursal y con un fallo de red`() = runTest {
        respuestas["/products"] = sinPermiso("menu:read")
        val productos = ProductsRepository(secureStorage, cliente, mockk<PayloadCache>(relaxed = true))
        productos.fetchProducts(enSegundoPlano = true)
        assertTrue(productos.menuNegado.value)

        productos.clearCache()
        assertFalse("otra sucursal no hereda el «no»", productos.menuNegado.value)

        productos.fetchProducts(enSegundoPlano = true)
        assertTrue(productos.menuNegado.value)
        val sinRed = mockk<OkHttpClient> { every { newCall(any()) } returns mockk<Call> { every { execute() } throws IOException("sin red") } }
        val otra = ProductsRepository(secureStorage, sinRed, mockk<PayloadCache>(relaxed = true))
        otra.fetchProducts(enSegundoPlano = true)
        assertFalse(otra.menuNegado.value)
    }

    @Test
    fun `el no del menu es de quien estaba - otra persona no lo hereda mientras carga`() = runTest {
        every { secureStorage.generacion } returns 1L
        respuestas["/products"] = sinPermiso("menu:read")
        var colgar = false
        val enVuelo = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val clienteColgado = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                val peticion = firstArg<Request>()
                mockk<Call> {
                    every { execute() } answers {
                        if (colgar) { enVuelo.countDown(); soltar.await(10, TimeUnit.SECONDS) }
                        responder(peticion)
                    }
                }
            }
        }
        val productos = ProductsRepository(secureStorage, clienteColgado, mockk<PayloadCache>(relaxed = true))
        productos.fetchProducts(enSegundoPlano = true)
        assertTrue(productos.menuNegado.value)

        // «Cambiar usuario»: entra otra persona y abre «Etiquetas de precio» mientras su catálogo viaja.
        every { secureStorage.generacion } returns 2L
        colgar = true
        val trabajo = launch(Dispatchers.Default) { productos.fetchProducts(enSegundoPlano = true) }
        assertTrue(enVuelo.await(10, TimeUnit.SECONDS))
        assertFalse("el «no» era de quien salió", productos.menuNegado.value)
        soltar.countDown()
        trabajo.join()
    }

    /**
     * Cobrar sin catálogo guardado: un refresco de fondo de la sesión 1 sale; la CAJERA entra por PIN (sesión 2). Ese refresco
     * se descarta (con su sello no sale con la sesión de la cajera: falla). [conOtraCarga] = Cobrar ya empezó a cargar para ella.
     */
    private fun refrescoDescartadoTrasUnRelevo(conOtraCarga: Boolean): ProductsRepository = kotlinx.coroutines.runBlocking {
        var sesion = 1L
        every { secureStorage.generacion } answers { sesion }
        val viejaEnVuelo = CountDownLatch(1)
        val soltarVieja = CountDownLatch(1)
        val nuevaEnVuelo = CountDownLatch(1)
        val soltarNueva = CountDownLatch(1)
        var llamadas = 0
        val clienteDelRelevo = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                val peticion = firstArg<Request>()
                val esLaVieja = ++llamadas == 1
                mockk<Call> {
                    every { execute() } answers {
                        if (esLaVieja) {
                            viejaEnVuelo.countDown()
                            soltarVieja.await(10, TimeUnit.SECONDS)
                            throw IOException("La sesión cambió: no sale con la de otra persona")
                        }
                        nuevaEnVuelo.countDown()
                        soltarNueva.await(10, TimeUnit.SECONDS)
                        responder(peticion)
                    }
                }
            }
        }
        val productos = ProductsRepository(secureStorage, clienteDelRelevo, mockk<PayloadCache>(relaxed = true))
        val vieja = launch(Dispatchers.Default) { productos.fetchProducts(enSegundoPlano = true) }
        assertTrue(viejaEnVuelo.await(10, TimeUnit.SECONDS))
        sesion = 2L
        val nueva = if (conOtraCarga) launch(Dispatchers.Default) { productos.fetchProducts() } else null
        if (nueva != null) assertTrue(nuevaEnVuelo.await(10, TimeUnit.SECONDS))
        soltarVieja.countDown()
        vieja.join()
        // Se lee ANTES de soltar la nueva: es lo que ve la cajera mientras su catálogo todavía viaja.
        val cargando = productos.isLoading.value
        val error = productos.error.value
        soltarNueva.countDown()
        nueva?.join()
        assertNull("el refresco descartado no deja su error a quien entró", error)
        if (conOtraCarga) assertTrue("ni apaga el «cargando» de la carga de la cajera", cargando)
        productos
    }

    @Test
    fun `Cobrar - un refresco descartado de quien salio no apaga la carga de quien entro por PIN (Codex r5)`() {
        refrescoDescartadoTrasUnRelevo(conOtraCarga = true)
    }

    @Test
    fun `Cobrar - si nadie empezo otra carga, el refresco descartado apaga su cargando sin dejar error (Codex r5)`() {
        val productos = refrescoDescartadoTrasUnRelevo(conOtraCarga = false)
        assertFalse("no se queda «Cargando productos…» para siempre", productos.isLoading.value)
    }

    @Test
    fun `el no del menu se publica bajo el candado de la sesion y la carga de fondo sale sellada (Codex r4)`() = runTest {
        // La revisión de afuera dice «sigue la sesión 1», pero bajo el candado ya entró otra persona por PIN: entre mirar y
        // publicar se coló el relevo. El aviso no se publica; y la petición de fondo lleva el sello de la sesión que la pidió.
        every { secureStorage.generacion } returns 1L
        every { secureStorage.siSigueLaGeneracion(1L, any()) } returns false
        respuestas["/products"] = sinPermiso("menu:read")
        val productos = ProductsRepository(secureStorage, cliente, mockk<PayloadCache>(relaxed = true))

        productos.fetchProducts(enSegundoPlano = true)

        assertFalse("el «no» no se le queda a quien entró", productos.menuNegado.value)
        assertEquals(1L, enviadas.single().tag(SelloDePeticion::class.java)?.generacion)
    }

    @Test
    fun `una respuesta vieja no deja el no del menu a quien acaba de entrar por PIN (Codex r3)`() = runTest {
        every { secureStorage.generacion } returns 1L
        respuestas["/products"] = sinPermiso("menu:read")
        val enVuelo = CountDownLatch(1)
        val soltar = CountDownLatch(1)
        val clienteLento = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                val peticion = firstArg<Request>()
                mockk<Call> {
                    every { execute() } answers {
                        enVuelo.countDown()
                        soltar.await(10, TimeUnit.SECONDS)
                        responder(peticion)
                    }
                }
            }
        }
        val productos = ProductsRepository(secureStorage, clienteLento, mockk<PayloadCache>(relaxed = true))

        // La carga sale con la sesión 1; mientras viaja, entra otra persona con su PIN en la misma sucursal.
        val trabajo = launch(Dispatchers.Default) { productos.fetchProducts(enSegundoPlano = true) }
        assertTrue(enVuelo.await(10, TimeUnit.SECONDS))
        every { secureStorage.generacion } returns 2L
        soltar.countDown()
        trabajo.join()

        assertFalse("el 403 era de quien salió", productos.menuNegado.value)
    }

    // ── «Imprimir etiqueta»: su carga del catálogo va de fondo y la hoja dice si se negó ─────────

    @Test
    fun `imprimir etiqueta - el catalogo se pide de fondo`() = runTest {
        val productos = mockk<ProductsRepository>(relaxed = true) { every { products } returns MutableStateFlow(emptyList()) }
        val vm = PriceLabelViewModel(productos, mockk(relaxed = true), secureStorage, mockk(relaxed = true), mockk(relaxed = true))

        vm.abrir(emptyList())
        advanceUntilIdle()

        coVerify(exactly = 1) { productos.fetchProducts(null, true) }
    }

    @Test
    fun `el catalogo negado por menu read lo sabe el repositorio del cobro`() = runTest {
        respuestas["/products"] = sinPermiso("menu:read")
        val productos = ProductsRepository(secureStorage, cliente, mockk<PayloadCache>(relaxed = true))

        productos.fetchProducts(enSegundoPlano = true)
        assertTrue(productos.menuNegado.value)
        assertEquals("1", enviadas.single().header(ForbiddenInterceptor.BACKGROUND_HEADER))

        respuestas["/products"] = sinAccesoAlNegocio
        productos.fetchProducts(enSegundoPlano = true)
        assertFalse("otro «no» no es por el menú", productos.menuNegado.value)
    }

    // ── Lo que lee la gerente ───────────────────────────────────────────────────────────────────

    @Test
    fun `la seccion cuya lista niega el servidor lo dice en su lugar`() {
        assertEquals("Tu puesto puede crear descuentos pero no ver la lista.", avisoDeListaNegada(ArticleSection.DISCOUNTS, puedeCrear = true))
        assertEquals("Tu puesto no puede ver los descuentos.", avisoDeListaNegada(ArticleSection.DISCOUNTS, puedeCrear = false))
        assertEquals("Tu puesto puede crear productos pero no ver la lista.", avisoDeListaNegada(ArticleSection.PRODUCTS, puedeCrear = true))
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
        assertEquals(
            "Tu puesto no puede ver el menú: un paquete necesita al menos un producto, así que no lo puedes crear.",
            avisoPaqueteSinMenu(editando = false),
        )
        assertEquals(
            "Tu puesto no puede ver el menú: el paquete conserva sus productos, pero no los puedes cambiar.",
            avisoPaqueteSinMenu(editando = true),
        )
        assertEquals("Tu puesto no puede ver el menú: no hay productos para imprimir etiquetas.", AVISO_ETIQUETAS_SIN_MENU)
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
        assertTrue("puede seguir siendo de productos", alcanceElegible(DiscountScope.ITEM, false, DiscountScope.ITEM))
        assertTrue("o pasar a toda la cuenta", alcanceElegible(DiscountScope.ORDER, false, DiscountScope.ITEM))
        assertFalse("pero no elegir categorías que no ve", alcanceElegible(DiscountScope.CATEGORY, false, DiscountScope.ITEM))
        assertEquals(
            "Tu puesto no puede ver el menú: este descuento conserva los productos que ya tiene, pero no los puedes cambiar.",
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
