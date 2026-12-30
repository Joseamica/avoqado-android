package com.avoqado.pos.navigation

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.avoqado.pos.atrasNoCierraLaCaja
import com.avoqado.pos.payment.domain.PaymentOverlayState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** hz:7bbc2870:D1: «atrás» en una pestaña que no es la de inicio borraba lo capturado (la venta a medias de Cobrar en modo Mesas). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = android.app.Application::class)
class AtrasEnLasPestanasTest {

    class Carrito : ViewModel() {
        var piezas by mutableIntStateOf(0)
    }

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var nav: NavHostController
    private lateinit var carrito: Carrito
    private var cobrando by mutableStateOf(false)
    private var ventanaAbierta by mutableStateOf(false)
    private var primeraALaVista by mutableStateOf<String?>(null)
    private val vueltas = mutableListOf<String>()

    private fun montar(inicio: String = "mesas") {
        rule.activity.runOnUiThread { rule.activity.atrasNoCierraLaCaja() }
        rule.setContent {
            nav = rememberNavController()
            NavHostDelPos(navController = nav, startDestination = inicio, modifier = Modifier) {
                pestana(nav, "mesas", regreso = { primeraALaVista ?: "mesas" }) { Text("Plano") }
                pestana(nav, "cobrar", cobrando = { cobrando }, regreso = { primeraALaVista ?: "mesas" }, volver = { vueltas += it; nav.irAPestana(it) }) {
                    carrito = viewModel()
                    Text("Piezas: ${carrito.piezas}")
                    if (ventanaAbierta) BackHandler { ventanaAbierta = false }
                }
                pestana(nav, "ventas", regreso = { primeraALaVista ?: "mesas" }) { Text("Ventas") }
                composable("detalle") { Text("Detalle") }
                composable("table-order") { Text("Mesa 5") }
            }
        }
        rule.waitForIdle()
    }

    private fun ir(ruta: String) = rule.runOnUiThread { nav.irAPestana(ruta) }.also { rule.waitForIdle() }
    private fun atras() = rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }.also { rule.waitForIdle() }
    private fun ruta() = rule.runOnIdle { nav.currentDestination?.route }

    private fun ventaAMedias() {
        ir("cobrar")
        rule.runOnIdle { carrito.piezas = 3 }
        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    // hz:dcc82294:D6: «Mover» con el SERVIDOR lento; el mesero se va a otra pestaña o ya salió, y entonces contesta.
    @Test
    fun `lo que termina en una mesa que ya no se ve no quita la pantalla donde esta el mesero`() {
        montar()
        rule.runOnUiThread { nav.navigate("table-order") }
        ir("cobrar")
        rule.runOnUiThread { nav.cerrarLaMesa() }
        assertEquals("cobrar", ruta())

        ir("mesas") // la mesa sigue abierta en su pestaña, y ahí sí se cierra
        assertEquals("table-order", ruta())
        rule.runOnUiThread { nav.cerrarLaMesa() }
        assertEquals("mesas", ruta())
        rule.runOnUiThread { nav.navigate("detalle"); nav.cerrarLaMesa() }
        assertEquals("detalle", ruta())
    }

    @Test
    fun `atras en Cobrar lleva al plano y la venta sigue ahi al volver`() {
        montar()
        ventaAMedias()

        atras()
        rule.onNodeWithText("Plano").assertExists()

        ir("cobrar")
        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    // hz:d3f49dab:D1: quitaron «Calendario» (la de inicio) de la barra con la app abierta: «atrás» no vuelve a una pestaña que ya no se ve.
    @Test
    fun `si quitaron de la barra la de inicio atras va a la primera a la vista y ahi se queda sin borrar la venta`() {
        montar()
        ventaAMedias()
        rule.runOnIdle { primeraALaVista = "cobrar" }

        atras()
        assertEquals("cobrar", ruta())
        rule.onNodeWithText("Piezas: 3").assertExists()

        ir("ventas")
        atras()
        assertEquals("cobrar", ruta())
        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    /** Codex código r2 #2: quien se quedó en la agenda (la de inicio) cuando la quitaron; «atrás» mandaba la app al fondo. */
    @Test
    fun `atras en la de inicio que quitaron de la barra va a la primera a la vista y no cierra la app`() {
        montar()
        rule.runOnIdle { primeraALaVista = "cobrar" }
        rule.waitForIdle()
        assertEquals("mesas", ruta())

        atras()
        assertEquals("cobrar", ruta())
        atras()
        assertEquals("cobrar", ruta())
        assertEquals(Lifecycle.State.RESUMED, rule.activity.lifecycle.currentState)
    }

    @Test
    fun `tambien despues de mandar la app al fondo y traerla`() {
        montar()
        ventaAMedias()
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)

        atras()
        ir("cobrar")
        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    @Test
    fun `con el cobro abierto atras no saca a la cajera`() {
        montar()
        ventaAMedias()
        rule.runOnIdle { cobrando = true }
        rule.waitForIdle()

        atras()
        assertEquals("cobrar", ruta())

        rule.runOnIdle { cobrando = false }
        rule.waitForIdle()
        atras()
        assertEquals("mesas", ruta())
    }

    @Test
    fun `tocar Cobrar y atras en el mismo instante tampoco la saca`() {
        montar()
        ventaAMedias()
        // Sin esperar a que la pantalla se vuelva a pintar: el «atrás» tiene que leer el cobro en ese momento (Codex r1 #1).
        rule.runOnUiThread {
            cobrando = true
            rule.activity.onBackPressedDispatcher.onBackPressed()
        }
        rule.waitForIdle()
        assertEquals("cobrar", ruta())
    }

    @Test
    fun `dos atras seguidos sin esperar dejan la venta viva`() {
        montar()
        ventaAMedias()
        rule.runOnUiThread {
            rule.activity.onBackPressedDispatcher.onBackPressed()
            rule.activity.onBackPressedDispatcher.onBackPressed()
        }
        rule.waitForIdle()
        assertFalse(rule.activity.isFinishing)
        ir("cobrar")
        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    @Test
    fun `lo que la pantalla tenga abierto se cierra primero`() {
        montar()
        ventaAMedias()
        rule.runOnIdle { ventanaAbierta = true }
        rule.waitForIdle()

        atras()
        assertFalse(ventanaAbierta)
        assertEquals("cobrar", ruta())
    }

    @Test
    fun `desde una pantalla encima atras regresa a la pestana con su venta`() {
        montar()
        ventaAMedias()
        rule.runOnUiThread { nav.navigate("detalle") }
        rule.waitForIdle()

        atras()
        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    @Test
    fun `atras en la pestana de inicio manda la app al fondo sin cerrarla`() {
        montar(inicio = "cobrar")
        rule.runOnIdle { carrito.piezas = 3 }

        atras()
        assertFalse(rule.activity.isFinishing)
        assertEquals(3, rule.runOnIdle { carrito.piezas })
    }

    /** hz:d4b40380:D3: irse desmontaba el cobro con la mesa todavía «cobrando», y «Cobrar» vaciaba su venta para poner la de la mesa. */
    @Test
    fun `P1 con el cobro de una mesa a la vista nada cambia de pestana, y al terminar si`() {
        montar()
        ventaAMedias()
        ir("mesas")
        rule.runOnUiThread { nav.navigate("detalle") }
        rule.waitForIdle()

        try {
            PaymentOverlayState.setPaying(true)
            ir("cobrar")
            assertEquals("detalle", ruta())
            ir("mesas")
            assertEquals("detalle", ruta())
        } finally {
            PaymentOverlayState.setPaying(false)
        }

        ir("cobrar")
        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    /** hz:d4b40380:D3: anotada antes de saber si se puede ir, la barra marcaba una pestaña a la que no se fue. */
    @Test
    fun `navigateToTab no anota la pestana con un cobro a la vista`() {
        val cuerpo = File("src/main/java/com/avoqado/pos/navigation/AvoqadoNavGraph.kt").readText()
            .substringAfter("fun navigateToTab(tab: MainTab, aSuRaiz: Boolean = false) {").substringBefore("navController.irAPestana(")
        assertTrue("PaymentOverlayState.isPaying.value) return" in cuerpo.substringBefore("ultimaPestana = tab"))
    }

    /** hz:94a235df:D6: la mesa no es pestaña; al volver a ella desde Cobrar hay que avisar a la barra que se fue a la de inicio. */
    @Test
    fun `atras desde Cobrar regresa a la mesa y avisa que fue a la de inicio`() {
        montar()
        rule.runOnUiThread { nav.navigate("detalle") }
        rule.waitForIdle()
        ir("cobrar")

        atras()

        assertEquals("detalle", ruta())
        assertEquals(listOf("mesas"), vueltas)
    }

    @Test
    fun `con el cobro abierto atras no anota otra pestana`() {
        montar()
        ventaAMedias()
        rule.runOnIdle { cobrando = true }
        rule.waitForIdle()

        atras()

        assertEquals(emptyList<String>(), vueltas)
    }

    @Test
    fun `el grafo anota la pestana de inicio al volver con atras`() {
        val fuente = File("src/main/java/com/avoqado/pos/navigation/AvoqadoNavGraph.kt").readText()
        assertTrue("sin esto la barra se queda en «Cobrar» sobre la mesa", "volver = { navigateToTab(pestanaDeRegreso) }" in fuente)
    }

    @Test
    fun `todas las pestanas del grafo se registran con pestana`() {
        val fuente = File("src/main/java/com/avoqado/pos/navigation/AvoqadoNavGraph.kt").readText()
        assertFalse("usa pestana(MainTab.X): con composable a secas, «atrás» borra lo capturado", "composable(MainTab." in fuente)
        assertTrue("pestana(MainTab.CHECKOUT" in fuente)
    }

    /** hz:0e9fdf20:D4: en la CPAD, picando «Cancelar» en la ficha se encimaban cuatro hojas, y a veces la caja quedaba en blanco y sin contestar. */
    private lateinit var ficha: NavBackStackEntry
    private lateinit var hoja: NavBackStackEntry
    private fun enLaFicha() {
        rule.setContent {
            nav = rememberNavController()
            NavHostDelPos(navController = nav, startDestination = "calendario", modifier = Modifier) {
                composable("calendario") { Text("Calendario") }
                composable("ficha") { ficha = it; Text("Ficha") }
                composable("cancelar") { hoja = it; Text("Cancelar reserva") }
                composable("reagendar") { Text("Reagendar") }
            }
        }
        enPantalla { nav.navigate("ficha") }
    }
    private fun enPantalla(toques: () -> Unit) = rule.runOnUiThread(toques).also { rule.waitForIdle() }

    @Test
    fun `picar dos botones de la ficha antes de que salga la hoja abre una sola`() {
        enLaFicha()
        enPantalla { listOf("cancelar", "cancelar", "reagendar", "cancelar").forEach { nav.abreDesde(ficha, it) } }
        assertEquals("cancelar", ruta())
        enPantalla { nav.popBackStack() }
        assertEquals("ficha", ruta())
    }

    @Test
    fun `cerrar dos veces la hoja o la ficha no se lleva lo de abajo`() {
        enLaFicha()
        enPantalla { nav.abreDesde(ficha, "cancelar") }
        enPantalla { repeat(3) { nav.cierraDesde(hoja) } }
        assertEquals("ficha", ruta())
        enPantalla { repeat(3) { nav.cierraDesde(ficha) } }
        assertEquals("calendario", ruta())
    }

    @Test
    fun `la ficha de la cita y sus hojas abren y cierran con ese cuidado, en la tableta y en el telefono`() {
        val fuente = File("src/main/java/com/avoqado/pos/navigation/AvoqadoNavGraph.kt").readText()
        assertEquals("editar, reagendar y cancelar", 6, Regex("""abreDesde\(backStackEntry, "reservations/""").findAll(fuente).count())
        assertEquals("la ficha no abre una ventana si ya se abrió una hoja", 2, Regex("""estaEncima = \{ navController.estaEncima\(backStackEntry\) }""").findAll(fuente).count())
        assertEquals("la ficha y sus tres hojas", 8, Regex("""cierraDesde\((backStackEntry|formulario|hoja)\)""").findAll(fuente).count())
    }
}
