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
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.presentation.categories.CategoryListView
import com.avoqado.pos.articles.presentation.coupons.CouponListView
import com.avoqado.pos.articles.presentation.creditpacks.CreditPackListView
import com.avoqado.pos.articles.presentation.discounts.DiscountListView
import com.avoqado.pos.articles.presentation.modifiers.ModifierGroupListView
import com.avoqado.pos.articles.presentation.options.OptionsView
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.UnknownHostException

/**
 * hz:00e03653:D16: sin internet, «Modificadores» decía «No hay modificadores · Crea tu primer grupo» a un negocio con cinco, y el
 * gerente podía creer que se borraron. Pantalla, ViewModel y repositorio de verdad; sólo la red es de mentira.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class CatalogoSinCargarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val sinRed: () -> Pair<Int, String> = { throw UnknownHostException("api.avoqado.io") }

    /** Lo que contesta el SERVIDOR a cualquier lista. */
    @Volatile private var servidor = sinRed
    @Volatile private var sesion = 0L

    private val cliente = OkHttpClient.Builder().addInterceptor { chain ->
        val (code, body) = servidor()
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
    private val repo = ArticlesRepository(storage, cliente, mockk(relaxed = true))
    private val vm by lazy {
        val gates = mockk<RefreshGateFactory> { every { create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO }) }
        val puesto = mockk<RoleManager>(relaxed = true) { every { puedeEnArticulos(any()) } returns true }
        ArticlesViewModel(repo, PlanManager(storage), gates, puesto)
    }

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
            rule.waitUntil(5_000) { repo.listasSinCargar.value[cual] == FalloDeLectura.SIN_RED && !repo.isLoading.value }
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
        assertTrue(repo.listasSinCargar.value.isEmpty())
    }

    @Test fun `el no del puesto gana sobre sin conexion y otra persona empieza limpia`() = runBlocking {
        servidor = { 403 to """{"error":"Forbidden","message":"Permission 'menu:read' required","required":"menu:read","userRole":"MANAGER"}""" }
        repo.fetchModifierGroups()
        servidor = sinRed
        repo.fetchModifierGroups()
        assertTrue(ArticleSection.MODIFIERS in repo.listasNegadas.value)
        assertTrue(repo.listasSinCargar.value.isEmpty())

        repo.fetchDiscounts()
        assertEquals(setOf(ArticleSection.DISCOUNTS), repo.listasSinCargar.value.keys)
        sesion = 1L
        repo.vaciarSiCambioLaSesion()
        assertTrue(repo.listasSinCargar.value.isEmpty())
    }
}
