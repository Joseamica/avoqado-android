package com.avoqado.pos.navigation

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * hz:d4b40380:D1 (auditoría r1 #1): los permisos y el plan llegan solos (al volver a la app, al volver la red, con el sondeo). Navigation
 * vacía la pila si cambia cuántas pantallas tiene o cuál es la de inicio, y con ella moría la venta a medias de «Cobrar», sin copia ni aviso.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LaVentaNoMuereAlCambiarPermisosTest {

    class Carrito : ViewModel() {
        var piezas by mutableIntStateOf(0)
    }

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var nav: NavHostController
    private var carrito: Carrito? = null
    private var inicio by mutableStateOf(MainTab.CHECKOUT)
    private var puedeCobrar by mutableStateOf(true)

    private val giro = StateRestorationTester(rule)

    private fun montar() {
        giro.setContent {
            nav = rememberNavController()
            val fijo = inicioSinBorrarLaVenta(inicio, permitida = { it != MainTab.CHECKOUT || puedeCobrar }) { (carrito?.piezas ?: 0) > 0 }
            NavHostDelPos(navController = nav, startDestination = fijo.route, modifier = Modifier) {
                pestana(nav, MainTab.CALENDAR.route) { Text("Agenda") }
                pestana(nav, MainTab.CHECKOUT.route) {
                    val este: Carrito = viewModel()
                    carrito = este
                    Text("Piezas: ${este.piezas}")
                }
            }
        }
        rule.waitForIdle()
    }

    private fun leQuitanElPermisoDeCobrar() = rule.runOnIdle { puedeCobrar = false; inicio = MainTab.CALENDAR }.also { rule.waitForIdle() }

    @Test
    fun `P1 si cambia la pestana de inicio con una venta a medias la venta se queda`() {
        montar()
        rule.runOnIdle { carrito!!.piezas = 3 }

        leQuitanElPermisoDeCobrar()

        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    @Test
    fun `P1 al girar la tablet con el inicio esperando la venta sigue al ir a otra pestana y volver`() {
        montar()
        rule.runOnIdle { carrito!!.piezas = 3 }
        leQuitanElPermisoDeCobrar()

        giro.emulateSavedInstanceStateRestore()
        assertEquals("el inicio dejó de esperar a la venta", MainTab.CHECKOUT.route, rule.runOnIdle { nav.graph.startDestinationRoute })
        rule.runOnIdle { nav.irAPestana(MainTab.CALENDAR.route) }
        rule.onNodeWithText("Agenda").assertExists()
        rule.runOnIdle { nav.irAPestana(MainTab.CHECKOUT.route) }

        rule.onNodeWithText("Piezas: 3").assertExists()
    }

    @Test
    fun `P1 si al girar ya no hay venta la siguiente tampoco se pierde al ir a otra pestana y volver`() {
        montar()
        rule.runOnIdle { carrito!!.piezas = 3 }
        leQuitanElPermisoDeCobrar()
        rule.runOnIdle { carrito!!.piezas = 0 } // se vació a mano; nada repinta la navegación hasta el giro

        giro.emulateSavedInstanceStateRestore()
        rule.runOnIdle { nav.irAPestana(MainTab.CHECKOUT.route) }
        rule.waitForIdle()
        rule.runOnIdle { carrito!!.piezas = 5 }
        rule.runOnIdle { nav.irAPestana(MainTab.CALENDAR.route) }
        rule.onNodeWithText("Agenda").assertExists()
        rule.runOnIdle { nav.irAPestana(MainTab.CHECKOUT.route) }

        rule.onNodeWithText("Piezas: 5").assertExists()
    }

    @Test
    fun `sin venta y sin permiso de cobrar la pestana de inicio cambia como siempre`() {
        montar()

        leQuitanElPermisoDeCobrar()

        rule.onNodeWithText("Agenda").assertExists()
        assertEquals(MainTab.CALENDAR.route, rule.runOnIdle { nav.graph.startDestinationRoute })
    }

    // hz:d3f49dab:D1, Codex código r1 #1: con la cajera tecleando un importe (todavía sin venta) la mandaba a la agenda y lo borraba.
    @Test
    fun `poner el Calendario no mueve a nadie de su pantalla aunque no haya venta`() {
        montar()
        rule.runOnIdle { inicio = MainTab.CALENDAR }
        rule.waitForIdle()
        rule.onNodeWithText("Piezas: 0").assertExists()
    }

    @Test
    fun `quitar el Calendario tampoco, ni a quien lo tiene abierto`() {
        inicio = MainTab.CALENDAR
        montar()
        rule.runOnIdle { inicio = MainTab.CHECKOUT }
        rule.waitForIdle()
        rule.onNodeWithText("Agenda").assertExists()
    }

    @Test
    fun `P1 ninguna pantalla se registra segun el permiso`() {
        val fuente = File("src/main/java/com/avoqado/pos/navigation/AvoqadoNavGraph.kt").readText()
        assertFalse(
            "el permiso decide qué pestañas se VEN, no cuáles existen: registrarlas o quitarlas en vivo borra la venta de «Cobrar»",
            Regex("""if \(MainTab\.\w+ in \w+\) \{\s*(pestana|composable)\(""").containsMatchIn(fuente),
        )
    }
}
