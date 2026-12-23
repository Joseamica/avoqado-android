package com.avoqado.pos.articles

import com.avoqado.pos.articles.data.model.PriceType
import com.avoqado.pos.articles.data.model.ProductType
import io.mockk.coEvery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.presentation.AccionDeArticulos
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PermisosRealesDelServer
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.articles.presentation.motivoDeGrupoInvalido
import com.avoqado.pos.articles.presentation.motivoDeOpcionInvalida
import com.avoqado.pos.pos.data.CategoriasDelAlta
import com.avoqado.pos.pos.data.categoriaEsOpcional
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.presentation.checkout.botonDeCodigoDesconocido
import com.avoqado.pos.pos.presentation.checkout.textoDeCodigoDesconocido
import org.junit.Assert.assertNull
import com.avoqado.pos.MainDispatcherRule
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:5fad4f26:D4 (1-dic-2026). D3 arregló la ENTRADA a «Artículos»; por dentro la pantalla seguía ofreciendo «+», «Editar»
 * y «Eliminar» a quien el dueño le quitó ese permiso en «Roles y permisos», y el 403 llegaba al confirmar. Caso real: una
 * gerente a la que le dejaron «crear productos en TPV» y le quitaron editar y eliminar el menú, descuentos, cupones y
 * paquetes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArticulosBotonesPorPermisoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val secureStorage = mockk<SecureStorage>()
    private val roleManager = RoleManager(secureStorage)

    private fun sesion(rol: String, permisos: List<String>, vigente: Boolean = permisos.isNotEmpty()) {
        every { secureStorage.userRole } returns rol
        every { secureStorage.venuePermissions } returns permisos
        every { secureStorage.listaDePermisosVigente } returns vigente
        every { secureStorage.listaConSecciones } returns true
    }

    private fun puede(accion: AccionDeArticulos) = roleManager.puedeEnArticulos(accion.permiso)

    /** La gerente del caso: conserva «crear productos en TPV»; el dueño le apagó todo lo demás de «Artículos». */
    private val gerenteQueSoloCrea = PermisosRealesDelServer.MANAGER - setOf(
        "menu:create", "menu:update", "menu:delete", "menu:*",
        "discounts:create", "discounts:update", "discounts:delete", "discounts:*",
        "coupons:create", "coupons:update", "coupons:delete", "coupons:*",
        "creditPacks:create", "creditPacks:update", "creditPacks:delete", "creditPacks:*",
    )

    // ── Cada botón, por el permiso de SU llamada ─────────────────────────────────────────────

    @Test
    fun `la gerente que solo puede crear productos ve el mas de productos y ningun otro boton`() {
        sesion("MANAGER", gerenteQueSoloCrea)

        assertEquals(listOf(AccionDeArticulos.CREAR_PRODUCTO), AccionDeArticulos.entries.filter(::puede))
    }

    @Test
    fun `quitar solo eliminar deja crear y editar`() {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - "menu:delete")

        assertTrue(puede(AccionDeArticulos.EDITAR_PRODUCTO))
        assertTrue(puede(AccionDeArticulos.CREAR_CATEGORIA))
        assertFalse(puede(AccionDeArticulos.ELIMINAR_PRODUCTO))
        assertFalse(puede(AccionDeArticulos.ELIMINAR_CATEGORIA))
        assertFalse(puede(AccionDeArticulos.ELIMINAR_MODIFICADORES))
    }

    @Test
    fun `con la lista de fabrica gerente admin y dueno conservan todos los botones`() {
        mapOf(
            "MANAGER" to PermisosRealesDelServer.MANAGER,
            "ADMIN" to PermisosRealesDelServer.ADMIN,
            "OWNER" to PermisosRealesDelServer.OWNER,
        ).forEach { (rol, permisos) ->
            sesion(rol, permisos)
            assertEquals("$rol pierde un botón con la lista de fábrica", emptyList<AccionDeArticulos>(), AccionDeArticulos.entries.filterNot(::puede))
        }
    }

    @Test
    fun `fase 4c - un cajero al que su puesto le da editar el menu gana justo esos botones`() {
        sesion("CASHIER", PermisosRealesDelServer.CASHIER + listOf("menu:update", "menu:delete", "tpv-products:write"))

        val esperados = AccionDeArticulos.entries.filter { it.permiso in setOf("menu:update", "menu:delete", "tpv-products:write") }
        assertEquals(esperados, AccionDeArticulos.entries.filter(::puede))
    }

    @Test
    fun `con la lista de antes de la fase 4c el permiso solo quita - un cajero no gana botones`() {
        sesion("CASHIER", PermisosRealesDelServer.CASHIER + listOf("menu:update", "menu:delete", "tpv-products:write"))
        every { secureStorage.listaConSecciones } returns false

        assertEquals(emptyList<AccionDeArticulos>(), AccionDeArticulos.entries.filter(::puede))
    }

    @Test
    fun `una sesion vieja sin lista de permisos se queda como antes - el puesto decide`() {
        sesion("MANAGER", emptyList(), vigente = false)

        assertEquals(emptyList<AccionDeArticulos>(), AccionDeArticulos.entries.filterNot(::puede))
    }

    // ── Las secciones: sólo donde queda algo que hacer ───────────────────────────────────────

    @Test
    fun `la gerente que solo puede crear productos ve Productos y Unidades y nada mas`() {
        sesion("MANAGER", gerenteQueSoloCrea)

        assertEquals(listOf(ArticleSection.PRODUCTS, ArticleSection.UNITS), AccionDeArticulos.seccionesVisibles(::puede))
    }

    @Test
    fun `quien solo administra descuentos ve solo Descuentos`() {
        val soloDescuentos = gerenteQueSoloCrea - "tpv-products:write" + "discounts:update"
        sesion("MANAGER", soloDescuentos)

        assertEquals(listOf(ArticleSection.DISCOUNTS), AccionDeArticulos.seccionesVisibles(::puede))
    }

    @Test
    fun `con la lista de fabrica el menu de secciones es el de siempre`() {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)

        assertEquals(ArticleSection.entries - ArticleSection.OPTIONS, AccionDeArticulos.seccionesVisibles(::puede))
    }

    // ── El candado en la acción: sin permiso no sale ninguna llamada ─────────────────────────

    private val repository = mockk<ArticlesRepository>(relaxed = true).also {
        every { it.products } returns MutableStateFlow(emptyList())
        every { it.categories } returns MutableStateFlow(emptyList())
        every { it.modifierGroups } returns MutableStateFlow(emptyList())
        every { it.discounts } returns MutableStateFlow(emptyList())
        every { it.coupons } returns MutableStateFlow(emptyList())
        every { it.creditPacks } returns MutableStateFlow(emptyList())
        every { it.isLoading } returns MutableStateFlow(false)
        every { it.errorMessage } returns MutableStateFlow(null)
    }

    private fun modelo(): ArticlesViewModel {
        val plan = mockk<SecureStorage>()
        every { plan.planSnapshot } returns null
        every { plan.planTier } returns null
        every { plan.planExempt } returns false
        val fabrica = mockk<RefreshGateFactory>()
        every { fabrica.create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return ArticlesViewModel(repository, PlanManager(plan), fabrica, roleManager)
    }

    // hz:310453f8:D14: un SKU distinto en cada intento hacía que repetir un alta sin respuesta dejara dos productos.
    @Test
    fun `sin SKU, repetir el alta que no se confirmo manda el mismo - y tras guardarse, otro`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val altas = mutableListOf<String>()
        coEvery { repository.createProduct(capture(altas)) } returnsMany listOf(false, true, true)
        val vm = modelo()

        repeat(3) { vm.createProduct(name = "Café", type = ProductType.REGULAR, priceType = PriceType.FIXED, isActive = true, trackInventory = false) }

        val skus = altas.map { Json.parseToJsonElement(it).jsonObject.getValue("sku").toString() }
        assertEquals(3, skus.size)
        assertEquals(skus[0], skus[1])
        assertFalse(skus[1] == skus[2])
    }

    @Test
    fun `eliminar sin permiso no llama al servidor y deja el motivo`() = runTest {
        sesion("MANAGER", gerenteQueSoloCrea)
        val vm = modelo()

        vm.deleteProduct("p1")
        vm.deleteCategory("c1")
        vm.deleteModifierGroup("g1")
        vm.deleteDiscount("d1")
        vm.deleteCoupon("k1")
        vm.deleteCreditPack("q1")
        advanceUntilIdle()

        coVerify(exactly = 0) { repository.deleteProduct(any()) }
        coVerify(exactly = 0) { repository.deleteCategory(any()) }
        coVerify(exactly = 0) { repository.deleteModifierGroup(any()) }
        coVerify(exactly = 0) { repository.deleteDiscount(any()) }
        coVerify(exactly = 0) { repository.deleteCoupon(any()) }
        coVerify(exactly = 0) { repository.deleteCreditPack(any()) }
        verify { repository.setError(AccionDeArticulos.ELIMINAR_PRODUCTO.motivo) }
    }

    @Test
    fun `guardar una edicion sin permiso contesta false sin llamar al servidor`() = runTest {
        sesion("MANAGER", gerenteQueSoloCrea)
        val vm = modelo()
        val respuestas = mutableListOf<Boolean>()

        vm.updateCategory(categoryId = "c1", name = "Panadería", onResult = { respuestas += it })
        vm.createCategory(name = "Cremería", onResult = { respuestas += it })
        advanceUntilIdle()

        assertEquals(listOf(false, false), respuestas)
        coVerify(exactly = 0) { repository.updateCategory(any(), any()) }
        coVerify(exactly = 0) { repository.createCategory(any()) }
    }

    @Test
    fun `con permiso la accion sigue saliendo`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val vm = modelo()

        vm.deleteProduct("p1")
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.deleteProduct("p1") }
    }

    @Test
    fun `agregar una opcion sin permiso de crear no guarda antes el nombre del grupo`() = runTest {
        // Puede editar modificadores (`menu:update`) y no agregarlos (`menu:create`): antes el PATCH del grupo se guardaba
        // y el POST de la opción nueva se rechazaba — un guardado a medias.
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - "menu:create")
        val vm = modelo()
        var respuesta: Boolean? = null

        vm.updateModifierGroup(
            groupId = "g1",
            name = "Leches (nuevo nombre)",
            required = false,
            allowMultiple = false,
            originalModifiers = emptyList(),
            currentModifiers = listOf(ArticlesViewModel.InlineModifier(id = null, name = "Avena", price = 12.0)),
            onResult = { respuesta = it },
        )
        advanceUntilIdle()

        assertEquals(false, respuesta)
        coVerify(exactly = 0) { repository.updateModifierGroup(any(), any()) }
        coVerify(exactly = 0) { repository.addModifierToGroup(any(), any()) }
        verify { repository.setError(AccionDeArticulos.CREAR_MODIFICADORES.motivo) }
    }

    // ── Las listas de quien salió ────────────────────────────────────────────────────────────

    private fun respuesta(codigo: Int, cuerpo: String) = Response.Builder()
        .request(Request.Builder().url("http://localhost/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(codigo)
        .message("")
        .body(cuerpo.toResponseBody("application/json".toMediaType()))
        .build()

    @Test
    fun `al entrar otra persona se vacian los paquetes que cargo la anterior aunque el servidor le diga 403`() = runTest {
        var generacion = 7L
        var codigo = 200
        val storage = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "venue-1"
            every { this@mockk.generacion } answers { generacion }
        }
        val cliente = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                mockk<Call> {
                    every { execute() } answers {
                        if (codigo == 200) respuesta(200, """{"success":true,"data":[{"id":"q1","name":"10 clases"}]}""") else respuesta(403, "{}")
                    }
                }
            }
        }
        val repo = ArticlesRepository(storage, cliente, mockk(relaxed = true))

        repo.fetchCreditPacks()
        assertEquals(listOf("10 clases"), repo.creditPacks.value.map { it.name })

        // «Cambiar usuario»: entra alguien a quien el servidor le niega los paquetes.
        generacion = 8L
        codigo = 403
        assertTrue("la pantalla que pinta sin pedir también los tira", repo.vaciarSiCambioLaSesion())
        assertEquals(emptyList<String>(), repo.creditPacks.value.map { it.name })

        repo.fetchCreditPacks()
        assertEquals(emptyList<String>(), repo.creditPacks.value.map { it.name })
    }

    @Test
    fun `una respuesta que llega cuando ya entro otra persona no vuelve a llenar la lista`() = runTest {
        // La consulta de quien sale sigue en vuelo cuando entra otra persona con su PIN: su respuesta llega después.
        var generacion = 7L
        val storage = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "venue-1"
            every { this@mockk.generacion } answers { generacion }
        }
        val cliente = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                mockk<Call> {
                    every { execute() } answers {
                        generacion = 8L // «Cambiar usuario» ocurre mientras la respuesta viaja
                        respuesta(200, """{"success":true,"data":[{"id":"q1","name":"10 clases"}]}""")
                    }
                }
            }
        }
        val repo = ArticlesRepository(storage, cliente, mockk(relaxed = true))

        val resultado = repo.fetchCreditPacks()

        assertTrue(resultado.isFailure)
        assertEquals(emptyList<String>(), repo.creditPacks.value.map { it.name })
    }

    @Test
    fun `la misma persona no pierde sus listas entre una carga y otra`() = runTest {
        val storage = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "venue-1"
            every { generacion } returns 7L
        }
        val cliente = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                mockk<Call> { every { execute() } answers { respuesta(200, """{"success":true,"data":[{"id":"q1","name":"10 clases"}]}""") } }
            }
        }
        val repo = ArticlesRepository(storage, cliente, mockk(relaxed = true))

        repo.fetchCreditPacks()

        assertFalse(repo.vaciarSiCambioLaSesion())
        assertEquals(1, repo.creditPacks.value.size)
    }

    // ── El escáner del cobro ─────────────────────────────────────────────────────────────────

    @Test
    fun `el texto del aviso de codigo desconocido solo invita a crear a quien puede`() {
        assertTrue(textoDeCodigoDesconocido("750100", puedeCrear = true).endsWith("¿Quieres crear uno nuevo?"))
        assertFalse(textoDeCodigoDesconocido("750100", puedeCrear = false).contains("crear"))
        assertTrue(textoDeCodigoDesconocido("750100", puedeCrear = false).startsWith("No existe un producto con el código 750100."))
    }

    @Test
    fun `el aviso de codigo desconocido ofrece Crear nuevo solo a quien puede y a los demas Entendido`() {
        assertEquals("Crear nuevo", botonDeCodigoDesconocido(puedeCrear = true))
        assertEquals("Entendido", botonDeCodigoDesconocido(puedeCrear = false))
    }

    // ── Alta rápida del cobro: cuándo la categoría es opcional (Codex r2) ──────────────────────

    @Test
    fun `la categoria del alta rapida es opcional solo con lista vacia o negada`() {
        assertFalse("mientras carga", categoriaEsOpcional(null))
        assertFalse("con un fallo no se sabe si hay categorías", categoriaEsOpcional(CategoriasDelAlta.Fallo))
        assertFalse("con categorías hay que elegir", categoriaEsOpcional(CategoriasDelAlta.Lista(listOf(ProductCategory(id = "c1", name = "Pan")))))
        assertTrue("el negocio no tiene categorías", categoriaEsOpcional(CategoriasDelAlta.Lista(emptyList())))
        assertTrue("el puesto no puede leerlas", categoriaEsOpcional(CategoriasDelAlta.Negada))
    }

    // ── Opciones de modificadores: lo que el servidor rechazaría se revisa antes de enviar ─────

    @Test
    fun `las opciones que el servidor rechazaria se detectan antes de enviar`() {
        fun op(nombre: String, precio: Double, borrada: Boolean = false) =
            ArticlesViewModel.InlineModifier(name = nombre, price = precio, isDeleted = borrada)

        assertNull(motivoDeOpcionInvalida(listOf(op("Avena", 12.0), op("Almendra", 12.5), op("Soya", 0.01))))
        assertNull("una borrada no cuenta", motivoDeOpcionInvalida(listOf(op("", 1.005, borrada = true))))
        assertEquals("El precio de «Avena» lleva máximo dos decimales.", motivoDeOpcionInvalida(listOf(op("Avena", 1.005))))
        assertEquals("Ponle nombre a cada opción o quítala.", motivoDeOpcionInvalida(listOf(op("  ", 1.0))))
        assertEquals("El precio de «Avena» no puede ser negativo.", motivoDeOpcionInvalida(listOf(op("Avena", -1.0))))
        assertEquals(
            "El nombre de una opción puede tener máximo 255 letras.",
            motivoDeOpcionInvalida(listOf(op("x".repeat(256), 1.0))),
        )
    }

    @Test
    fun `una opcion con tres decimales no deja guardar nada del grupo`() = runTest {
        // Codex r2: subía el mínimo del grupo y luego el servidor rechazaba el precio de la opción nueva: la caja ya no vendía.
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val vm = modelo()
        var respuesta: Boolean? = null

        vm.updateModifierGroup(
            groupId = "g1",
            name = "Leches",
            required = true,
            allowMultiple = true,
            minSelections = 2,
            originalModifiers = emptyList(),
            currentModifiers = listOf(ArticlesViewModel.InlineModifier(id = null, name = "Avena", price = 12.005)),
            onResult = { respuesta = it },
        )
        advanceUntilIdle()

        assertEquals(false, respuesta)
        coVerify(exactly = 0) { repository.updateModifierGroup(any(), any()) }
        coVerify(exactly = 0) { repository.addModifierToGroup(any(), any()) }
    }

    @Test
    fun `sin nada que administrar la pantalla no pide listas`() = runTest {
        sesion("MANAGER", PermisosRealesDelServer.MANAGER - todoLoQueEscribeArticulos)
        val vm = modelo()

        vm.autoRefresh()
        advanceUntilIdle()

        assertTrue(vm.seccionesVisibles().isEmpty())
        coVerify(exactly = 0) { repository.fetchProducts() }
        coVerify(exactly = 0) { repository.fetchDiscounts() }
    }

    private val todoLoQueEscribeArticulos = setOf(
        "tpv-products:write", "menu:create", "menu:update", "menu:delete", "menu:*",
        "discounts:create", "discounts:update", "discounts:delete", "discounts:*",
        "coupons:create", "coupons:update", "coupons:delete", "coupons:*",
        "creditPacks:create", "creditPacks:update", "creditPacks:delete", "creditPacks:*",
    )

    @Test
    fun `un grupo con maximo menor al minimo no toca ninguna opcion`() = runTest {
        // Codex r4: las opciones se guardan antes que el grupo; si el servidor rechazaba el grupo, el precio ya había cambiado.
        assertEquals("El máximo de selecciones debe ser mayor o igual al mínimo.", motivoDeGrupoInvalido("Leches", true, 2, 1))
        assertNull(motivoDeGrupoInvalido("Leches", false, 2, 1))
        assertNull(motivoDeGrupoInvalido("Leches", true, 1, null))
        assertEquals("El máximo de selecciones debe ser al menos 1.", motivoDeGrupoInvalido("Leches", true, null, 0))
        assertEquals("El mínimo de selecciones no puede ser negativo.", motivoDeGrupoInvalido("Leches", true, -1, null))
        assertEquals("El nombre del grupo puede tener máximo 255 letras.", motivoDeGrupoInvalido("x".repeat(256), false, null, null))
        sesion("MANAGER", PermisosRealesDelServer.MANAGER)
        val vm = modelo()
        var respuesta: Boolean? = null

        vm.updateModifierGroup(
            groupId = "g1",
            name = "Leches",
            required = true,
            allowMultiple = true,
            minSelections = 2,
            maxSelections = 1,
            originalModifiers = emptyList(),
            currentModifiers = listOf(ArticlesViewModel.InlineModifier(id = "m1", name = "Avena", price = 15.0)),
            onResult = { respuesta = it },
        )
        advanceUntilIdle()

        assertEquals(false, respuesta)
        coVerify(exactly = 0) { repository.updateModifier(any(), any(), any()) }
        coVerify(exactly = 0) { repository.updateModifierGroup(any(), any()) }
    }
}
