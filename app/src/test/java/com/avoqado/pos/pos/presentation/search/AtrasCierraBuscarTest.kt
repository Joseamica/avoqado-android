package com.avoqado.pos.pos.presentation.search

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.navigation.NavHostDelPos
import com.avoqado.pos.navigation.irAPestana
import com.avoqado.pos.navigation.pestana
import com.avoqado.pos.pos.data.CategoriasDelAlta
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.presentation.cart.Busqueda
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.product.CreateProductView
import com.avoqado.pos.pos.presentation.product.variantes.Familia
import com.avoqado.pos.pos.presentation.product.variantes.ResultadoDeBusqueda
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** hz:310453f8:D5: con «Buscar» o «Crear producto» abierto, «atrás» minimizaba el POS (en Mesas pedía salir de la mesa) en vez de cerrarlos. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class AtrasCierraBuscarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var nav: NavHostController
    private var buscando by mutableStateOf(false)
    private var creando by mutableStateOf(false)
    private var cobrando by mutableStateOf(false)
    private var pideSalirDeLaMesa by mutableIntStateOf(0)
    private var alFondo = 0

    private val consulta = MutableStateFlow("")
    private val agua = Product(id = "p1", name = "Agua", priceValue = 20.0)
    private val playera = Familia("g1", "Playera", null, listOf(agua.copy(id = "v1", name = "Playera M")), emptyList())
    private val encontrados = MutableStateFlow(Busqueda())
    private val vm = mockk<CartViewModel>(relaxed = true) {
        every { searchQuery } returns consulta
        every { busqueda } returns encontrados
        every { cierresDeHojas } returns MutableStateFlow(0)
        every { familias } returns MutableStateFlow(mapOf("g1" to playera))
        every { updateSearchQuery(any()) } answers {
            consulta.value = firstArg()
            encontrados.value = Busqueda(firstArg(), listOf(ResultadoDeBusqueda.DeProducto(agua), ResultadoDeBusqueda.DeFamilia(playera)))
        }
    }

    private val alta = CompletableDeferred<Result<Product>>()
    private val repo = mockk<ProductsRepository> {
        coEvery { fetchMenuCategories() } returns CategoriasDelAlta.Lista(listOf(ProductCategory(id = "c1", name = "Bebidas")))
        coEvery { createProduct(any()) } coAnswers { alta.await() }
    }

    /** Las pestañas de verdad; [mesa] pone el «atrás» de la cuenta de una mesa, que se registra antes que el buscador. */
    private fun montar(inicio: String = "cobrar", mesa: Boolean = false) {
        rule.activity.runOnUiThread {
            rule.activity.onBackPressedDispatcher.addCallback(object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { alFondo++ }   // en el aparato lo hace `atrasNoCierraLaCaja`
            })
        }
        rule.setContent {
            nav = rememberNavController()
            AvoqadoTheme {
                NavHostDelPos(navController = nav, startDestination = inicio, modifier = Modifier) {
                    pestana(nav, "mesas") { Text("Plano") }
                    pestana(nav, "cobrar", cobrando = { cobrando }) {
                        if (mesa) BackHandler { if (!cobrando) pideSalirDeLaMesa++ }
                        Box {
                            if (buscando) SearchOverlayView(viewModel = vm, automaticoDe = { null }, grupoId = null, onProductTap = { _, _ -> buscando = false }, onDismiss = { buscando = false })
                            else Text("Pantalla de atrás")
                            if (creando) CreateProductView(productsRepository = repo, onProductCreated = { creando = false }, onDismiss = { creando = false })
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        if (inicio != "cobrar") rule.runOnUiThread { nav.irAPestana("cobrar") }
        rule.waitForIdle()
    }

    private fun buscar(texto: String = "pla") {
        rule.runOnIdle { buscando = true }
        rule.onNode(hasSetTextAction()).performTextInput(texto)
        rule.waitForIdle()
    }

    /** Como Android: «atrás» es de la ventana de encima (una hoja o un aviso) y, si no hay, de la pantalla. */
    private fun atras() {
        rule.runOnUiThread {
            val ventana = ShadowDialog.getShownDialogs().lastOrNull { it.isShowing } as ComponentDialog?
            (ventana?.onBackPressedDispatcher ?: rule.activity.onBackPressedDispatcher).onBackPressed()
        }
        rule.waitForIdle()
    }

    private fun ruta() = rule.runOnIdle { nav.currentDestination?.route }

    @Test fun `atras cierra Buscar y lo vacia como su flecha, sin mandar la app al fondo`() {
        montar()
        buscar()
        atras()
        assertFalse(buscando)
        assertEquals("", consulta.value)
        assertEquals(0, alFondo)
        atras()
        assertEquals("sin nada abierto hace lo de siempre", 1, alFondo)
    }

    @Test fun `en modo Mesas atras en Cobrar cierra Buscar y no regresa al plano`() {
        montar(inicio = "mesas")
        buscar()
        atras()
        assertFalse(buscando)
        assertEquals("cobrar", ruta())
        atras()
        assertEquals("mesas", ruta())
    }

    @Test fun `en la cuenta de una mesa atras cierra Buscar y no pide salir`() {
        montar(mesa = true)
        buscar()
        atras()
        assertFalse(buscando)
        assertEquals(0, pideSalirDeLaMesa)
        atras()
        assertEquals(1, pideSalirDeLaMesa)
    }

    @Test fun `elegir un producto conserva el texto`() {
        montar(mesa = true)
        buscar()
        rule.onNodeWithText("Agua").performClick()
        rule.waitForIdle()
        assertFalse(buscando)
        assertEquals("pla", consulta.value)
    }

    @Test fun `la hoja de tallas se cierra primero y Buscar sigue con su texto`() {
        montar()
        buscar()
        rule.onNodeWithText("Playera").performClick()
        rule.onNodeWithText("Agregar", substring = true).assertExists()
        atras()
        rule.onNodeWithText("Agregar", substring = true).assertDoesNotExist()
        assertTrue(buscando)
        assertEquals("pla", consulta.value)
        atras()
        assertFalse(buscando)
        assertEquals(0, alFondo)
    }

    @Test fun `despues de mandar la app al fondo y traerla atras sigue cerrando Buscar`() {
        montar(inicio = "mesas")
        buscar()
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        atras()
        assertFalse(buscando)
        assertEquals("cobrar", ruta())
    }

    @Test fun `con el cobro abierto encima de Buscar atras no saca a la cajera`() {
        montar(inicio = "mesas")
        buscar()
        rule.runOnIdle { cobrando = true }
        repeat(3) { atras() }
        assertEquals("cobrar", ruta())
        assertTrue(cobrando)
        assertEquals(0, alFondo)
    }

    @Test fun `atras cierra Crear producto sin mandar la app al fondo`() {
        montar()
        rule.runOnIdle { creando = true }
        rule.waitForIdle()
        atras()
        assertFalse(creando)
        assertEquals(0, alFondo)
    }

    /** Llena el alta y toca «Guardar»; el SERVIDOR todavía no contesta. Dentro de una hoja el toque simulado no llega: va por la acción. */
    private fun guardar() {
        rule.onNode(hasSetTextAction() and hasText("Nombre *")).performTextInput("Agua")
        rule.onNode(hasSetTextAction() and hasText("Precio", substring = true)).performTextInput("20")
        rule.onNodeWithText("Categoría *").performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Bebidas").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.onNodeWithText("Seleccionar categoría").assertDoesNotExist()
        rule.onNodeWithText("Guardar").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        coVerify(exactly = 1) { repo.createProduct(any()) }
    }

    @Test fun `el selector de categoria se cierra primero`() {
        montar()
        rule.runOnIdle { creando = true }
        rule.onNodeWithText("Categoría *").performClick()
        rule.onNodeWithText("Bebidas").assertExists()
        atras()
        rule.onNodeWithText("Bebidas").assertDoesNotExist()
        assertTrue(creando)
        atras()
        assertFalse(creando)
    }

    @Test fun `mientras guarda atras no hace nada, y el aviso de error se cierra primero`() {
        montar()
        rule.runOnIdle { creando = true }
        guardar()
        atras()
        assertTrue("guardando", creando)
        assertEquals(0, alFondo)

        alta.complete(Result.failure(Exception("Sin conexión")))
        rule.waitForIdle()
        rule.onNodeWithText("No se pudo crear").assertExists()
        atras()
        rule.onNodeWithText("No se pudo crear").assertDoesNotExist()
        assertTrue("sólo se cerró el aviso", creando)
        atras()
        assertFalse(creando)
    }

    /** hz:310453f8:D11: la ✕ cerraba a medio guardar; el producto se creaba pero no entraba a la venta. */
    @Test fun `mientras guarda la X tampoco cierra, y al contestar el producto se entrega`() {
        montar()
        rule.runOnIdle { creando = true }
        guardar()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        rule.waitForIdle()
        assertTrue("guardando", creando)
        alta.complete(Result.success(agua))
        rule.waitForIdle()
        assertFalse(creando)
    }

    /** hz:94a235df:D3: cambiar de pestaña cancelaba la espera: el producto quedaba creado pero sin entrar a la venta. */
    @Test fun `mientras guarda no se sale por otra pestana, y al contestar si`() {
        montar()
        rule.runOnIdle { creando = true }
        guardar()
        rule.runOnUiThread { nav.irAPestana("mesas") }
        rule.waitForIdle()
        assertEquals("cobrar", ruta())
        alta.complete(Result.success(agua))
        rule.waitForIdle()
        assertFalse("el producto se entrego", creando)
        rule.runOnUiThread { nav.irAPestana("mesas") }
        rule.waitForIdle()
        assertEquals("mesas", ruta())
    }

    /** «Ver» de la franja de pedidos en línea se queda pedido: si no se vuelve a intentar al terminar, tocarlo otra vez no hace nada. */
    @Test fun `la bandeja pedida mientras guarda se abre al terminar`() {
        val barra = java.io.File("src/main/java/com/avoqado/pos/navigation/AvoqadoNavGraph.kt").readText()
        assertTrue("LaunchedEffect(bandejaSolicitada, guardandoAlta, isPaying, rutaConocida)" in barra)
    }

    /**
     * `CreateClassSessionScreen` lo monta dentro de una hoja, que es otra ventana. Sin `alAtras`, Material atiende «atrás» por su cuenta
     * (en Android 16 le gana al de adentro) y la cerraba a medio guardar.
     */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test fun `dentro de una hoja atras cierra solo Crear producto, y guardando no hace nada`() {
        val clases = File("src/main/java/com/avoqado/pos/reservations/presentation/classsessions/CreateClassSessionScreen.kt").readText()
        assertTrue("alAtras = " in clases.substringAfter("if (showCreateProduct) {").substringBefore("CreateProductView("))
        rule.setContent {
            AvoqadoTheme {
                BackHandler { alFondo++ }
                Text("Nueva clase")
                if (creando) {
                    AvoqadoModalBottomSheet(conXPropia = true, onDismissRequest = { creando = false }, alAtras = { creando = false },
                        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                        CreateProductView(productsRepository = repo, productType = "CLASS", onProductCreated = {}, onDismiss = { creando = false })
                    }
                }
            }
        }
        rule.runOnIdle { creando = true }
        rule.onNodeWithText("Crear clase nueva").assertExists()
        guardar()
        atras()
        assertTrue("guardando", creando)
        alta.complete(Result.failure(Exception("Sin conexión")))
        rule.waitForIdle()
        atras()   // el aviso
        assertTrue(creando)
        atras()
        assertFalse(creando)
        assertEquals(0, alFondo)
        rule.onNodeWithText("Nueva clase").assertExists()
    }
}
