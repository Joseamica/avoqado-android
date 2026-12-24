package com.avoqado.pos.articles.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.ArticlesRepository.Lectura
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.presentation.categories.CategoryListView
import com.avoqado.pos.articles.presentation.coupons.CouponFormSheet
import com.avoqado.pos.articles.presentation.coupons.CouponListView
import com.avoqado.pos.articles.presentation.creditpacks.CreditPackFormSheet
import com.avoqado.pos.articles.presentation.creditpacks.CreditPackListView
import com.avoqado.pos.articles.presentation.discounts.DiscountListView
import com.avoqado.pos.articles.presentation.modifiers.ModifierGroupListView
import com.avoqado.pos.articles.presentation.options.OptionsView
import com.avoqado.pos.articles.presentation.products.ProductDetailView
import com.avoqado.pos.articles.presentation.products.ProductListView
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After

/**
 * hz:00e03653:D16: sin internet, «Modificadores» decía «No hay modificadores · Crea tu primer grupo» a un negocio con cinco, y el
 * gerente podía creer que se borraron. Pantalla, ViewModel y repositorio de verdad; sólo la red es de mentira.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class CatalogoSinCargarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val sinRed: (String) -> Pair<Int, String> = { throw UnknownHostException("api.avoqado.io") }

    /** Lo que contesta el SERVIDOR a cualquier lista. */
    @Volatile private var servidor = sinRed
    @Volatile private var sesion = 0L

    private val cliente = OkHttpClient.Builder().addInterceptor { chain ->
        val (code, body) = servidor(chain.request().url.encodedPath)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("-")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "venue-1"
        every { generacion } answers { sesion }
        every { planSnapshot } returns null
        every { planTier } returns null
        every { planExempt } returns false
    }
    private val sinPermiso = mutableSetOf<String>()
    private val repo = ArticlesRepository(storage, cliente, mockk(relaxed = true))
    private val vm by lazy {
        val gates = mockk<RefreshGateFactory> { every { create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO }) }
        val puesto = mockk<RoleManager>(relaxed = true) { every { puedeEnArticulos(any()) } answers { firstArg<String>() !in sinPermiso }; every { canReadMenu } returns true }
        ArticlesViewModel(repo, PlanManager(storage), gates, puesto)
    }

    /** El servidor colgado: la petición no contesta hasta que la prueba acaba. */
    private val colgado = CountDownLatch(1)
    private fun seCuelga(): Nothing { colgado.await(20, TimeUnit.SECONDS); throw UnknownHostException("colgado") }
    @After fun soltar() = colgado.countDown()

    private var seccion by mutableStateOf(ArticleSection.MODIFIERS)

    private fun hay(texto: String) = rule.onAllNodesWithText(texto, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun espera(texto: String) = rule.waitUntil(5_000) { hay(texto) }

    private fun abrir(cual: ArticleSection) {
        seccion = cual
        vm.selectSection(cual)
        rule.setContent {
            AvoqadoTheme {
                when (seccion) {
                    ArticleSection.PRODUCTS -> ProductListView(vm)
                    ArticleSection.CATEGORIES -> CategoryListView(vm)
                    ArticleSection.MODIFIERS -> ModifierGroupListView(vm)
                    ArticleSection.OPTIONS -> OptionsView(vm)
                    ArticleSection.DISCOUNTS -> DiscountListView(vm)
                    ArticleSection.COUPONS -> CouponListView(vm)
                    ArticleSection.CREDIT_PACKS -> CreditPackListView(vm)
                    ArticleSection.UNITS -> Unit
                }
            }
        }
    }

    private val vacios = mapOf(
        ArticleSection.CATEGORIES to "No hay categorías",
        ArticleSection.MODIFIERS to "No hay modificadores",
        ArticleSection.OPTIONS to "Sin opciones de producto",
        ArticleSection.DISCOUNTS to "No hay descuentos",
        ArticleSection.COUPONS to "No hay cupones",
        ArticleSection.CREDIT_PACKS to "No hay paquetes",
    )

    @Test fun `sin red ninguna seccion dice que esta vacia`() {
        abrir(ArticleSection.PRODUCTS)
        for (cual in listOf(ArticleSection.PRODUCTS) + vacios.keys) {
            vm.selectSection(cual)
            rule.runOnIdle { seccion = cual }
            // `hay` primero: es lo que deja correr la pantalla; mirar sólo el dato no la avanza.
            rule.waitUntil(5_000) { hay("Sin conexión") && repo.lecturas.value[cual] == Lectura.Fallida(FalloDeLectura.SIN_RED) }
            rule.waitForIdle()
            assertTrue("$cual dice que no hay conexión", hay("Sin conexión"))
            assertTrue("$cual ofrece «Reintentar»", hay("Reintentar"))
            vacios[cual]?.let { assertTrue("$cual no dice «$it»", !hay(it)) }
            assertTrue("$cual no invita a crear el primero", !hay("Crea tu primer") && !hay("Crea opciones"))
        }
        assertNull("sin un segundo aviso rojo encima", repo.errorMessage.value)
    }

    @Test fun `al volver la red Reintentar trae la lista`() {
        abrir(ArticleSection.MODIFIERS)
        espera("Sin conexión")
        servidor = { 200 to """[{"id":"g1","name":"Extras de queso","modifiers":[]}]""" }
        rule.onNodeWithText("Reintentar").performClick()
        espera("Extras de queso")
        assertTrue(!hay("Sin conexión"))
    }

    @Test fun `una lista de verdad vacia sigue diciendo que esta vacia`() {
        servidor = { 200 to "[]" }
        abrir(ArticleSection.MODIFIERS)
        espera("No hay modificadores")
        assertTrue(hay("Crea tu primer grupo de modificadores"))
        assertTrue(!hay("Reintentar"))
    }

    @Test fun `si el servidor contesta mal no culpa a la conexion`() {
        servidor = { 500 to "" }
        abrir(ArticleSection.MODIFIERS)
        espera("No se pudieron cargar los modificadores")
        assertTrue(!hay("Sin conexión") && !hay("No hay modificadores"))
    }

    @Test fun `una lista ya cargada se queda aunque luego falle la red`() = runBlocking {
        servidor = { 200 to """[{"id":"g1","name":"Extras","modifiers":[]}]""" }
        repo.fetchModifierGroups()
        servidor = sinRed
        repo.fetchModifierGroups()
        assertEquals(1, repo.modifierGroups.value.size)
        assertEquals(Lectura.Hecha, repo.lecturas.value[ArticleSection.MODIFIERS])
    }

    @Test fun `el no del puesto gana sobre sin conexion y otra persona empieza limpia`() = runBlocking {
        servidor = { 403 to """{"error":"Forbidden","message":"Permission 'menu:read' required","required":"menu:read","userRole":"MANAGER"}""" }
        repo.fetchModifierGroups()
        servidor = sinRed
        repo.fetchModifierGroups()
        assertTrue(ArticleSection.MODIFIERS in repo.listasNegadas.value)
        assertEquals(Lectura.Hecha, repo.lecturas.value[ArticleSection.MODIFIERS])

        repo.fetchDiscounts()
        assertEquals(Lectura.Fallida(FalloDeLectura.SIN_RED), repo.lecturas.value[ArticleSection.DISCOUNTS])
        sesion = 1L
        repo.vaciarSiCambioLaSesion()
        assertTrue(repo.lecturas.value.isEmpty())
    }

    // Codex r1: el servidor colgado, no el que falla al instante.

    @Test fun `si falla otra lista la que sigue cargando no dice que esta vacia`() {
        servidor = { ruta -> if (ruta.endsWith("/discounts")) seCuelga() else sinRed(ruta) }
        abrir(ArticleSection.DISCOUNTS)
        espera("Cargando descuentos")
        runBlocking { repo.fetchModifierGroups() }
        assertFalse("el «cargando» compartido se apagó", repo.isLoading.value)
        rule.waitForIdle()
        assertTrue(hay("Cargando descuentos"))
        assertFalse(hay("No hay descuentos") || hay("Crea tu primer"))
    }

    @Test fun `Reintentar no se queda esperando la carga colgada de otra seccion`() {
        servidor = { ruta -> if (ruta.endsWith("/products")) seCuelga() else sinRed(ruta) }
        vm.autoRefresh() // Catálogo abre en Productos, que se cuelga
        abrir(ArticleSection.MODIFIERS)
        espera("Sin conexión")
        servidor = { ruta -> if (ruta.endsWith("/products")) seCuelga() else 200 to """[{"id":"g1","name":"Extras de queso","modifiers":[]}]""" }
        rule.onNodeWithText("Reintentar").performClick()
        espera("Extras de queso")
    }

    @Test fun `si se vacio al entrar otra persona se vuelve a pedir y no se queda cargando`() {
        servidor = { 200 to """[{"id":"g1","name":"Extras de queso","modifiers":[]}]""" }
        abrir(ArticleSection.MODIFIERS)
        espera("Extras de queso")
        vm.autoRefresh()
        rule.waitForIdle()
        sesion++
        repo.vaciarSiCambioLaSesion() // la vacía otra pantalla: este ViewModel ya no se entera del cambio
        espera("Cargando")
        vm.autoRefresh()
        espera("Extras de queso")
    }

    @Test fun `el selector de un cupon nuevo dice por que no hay descuentos`() {
        servidor = sinRed
        runBlocking { repo.fetchDiscounts() }
        rule.setContent { AvoqadoTheme { CouponFormSheet(coupon = null, viewModel = vm, onDismiss = {}) } }
        espera("Sin conexión. No se pudieron cargar los descuentos.")
        servidor = { 200 to "[]" }
        runBlocking { repo.fetchDiscounts() }
        espera("No hay descuentos: primero crea uno.") // hz:40b5938b:D3
        assertFalse(hay("No se pudieron cargar"))
    }

    // hz:40b5938b:D3: leída y vacía, el selector abría en blanco sin decir qué hacer.

    @Test fun `un paquete nuevo sin productos en el menu dice que primero se crea uno`() {
        servidor = { 200 to "[]" }
        runBlocking { repo.fetchProducts() }
        rule.setContent { AvoqadoTheme { CreditPackFormSheet(pack = null, viewModel = vm, onDismiss = {}) } }
        espera("No hay productos: primero crea uno.")
    }

    @Test fun `a quien no puede crear descuentos el cupon no le pide que cree uno`() {
        sinPermiso += "discounts:create"
        servidor = { 200 to "[]" }
        runBlocking { repo.fetchDiscounts() }
        rule.setContent { AvoqadoTheme { CouponFormSheet(coupon = null, viewModel = vm, onDismiss = {}) } }
        espera("No hay descuentos. Pídele uno a quien administra el negocio.")
        assertFalse(hay("primero crea uno"))
    }

    @Test fun `un producto nuevo de quien no puede ver el menu lo dice en la categoria`() {
        servidor = { 403 to """{"error":"Forbidden","message":"Permission 'menu:read' required","required":"menu:read","userRole":"MANAGER"}""" }
        runBlocking { repo.fetchCategories() }
        rule.setContent { AvoqadoTheme { ProductDetailView(product = null, viewModel = vm, onDismiss = {}) } }
        espera("Tu puesto no puede ver las categorías.")
    }

    @Test fun `un producto nuevo sin categorias de verdad no avisa nada`() {
        servidor = { 200 to "[]" }
        runBlocking { repo.fetchCategories() }
        rule.setContent { AvoqadoTheme { ProductDetailView(product = null, viewModel = vm, onDismiss = {}) } }
        espera("TIPO Y CATEGORÍA")
        assertFalse(hay("Tu puesto no puede") || hay("No hay categorías"))
    }

    @Test fun `buscar algo que no esta no dice que no hay productos`() {
        servidor = { ruta -> 200 to if (ruta.endsWith("/products")) """[{"id":"p1","name":"Corte","price":200.0}]""" else "[]" }
        abrir(ArticleSection.PRODUCTS)
        espera("Corte")
        vm.updateSearch("zzzz")
        espera("No se encontraron productos")
        assertFalse(hay("Crea tu primer"))
    }
}
