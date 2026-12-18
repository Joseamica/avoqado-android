package com.avoqado.pos.pos.presentation.scanner

import android.app.Application
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import com.avoqado.pos.designsystem.components.AvoqadoErrorToast
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.LectorHidBus
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import com.avoqado.pos.pos.presentation.search.SearchOverlayView
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * hz:bddf63f4:D1: la pistola USB/Bluetooth perdía el disparo con el aviso «marcaba 0» en pantalla (es otra ventana y se quedaba con sus
 * teclas) y con el cursor en «Buscar» (el teclado de Android las escribía). El lector integrado de Sunmi sí agregaba en los dos casos.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class PistolaConAvisoYBuscadorTest {
    @get:Rule val rule = createComposeRule()

    private val bus = LectorHidBus()
    private val leidos = mutableListOf<String>()
    private val escucha = CoroutineScope(Dispatchers.Unconfined)

    @Before fun escuchar() { escucha.launch { bus.leidos.collect { leidos += it.texto } } }
    @After fun soltar() = escucha.cancel()

    private var reloj = 0L
    private fun disparo(codigo: String): List<KeyEvent> {
        reloj = maxOf(reloj + 500, SystemClock.uptimeMillis())
        val letras = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(codigo.toCharArray()).toList()
        val enter = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { KeyEvent(it, KeyEvent.KEYCODE_ENTER) }
        return (letras + enter).map { reloj += 3; KeyEvent(reloj, reloj, it.action, it.keyCode, 0, it.metaState, PISTOLA, it.scanCode) }
    }

    private fun pintar(contenido: @Composable () -> Unit) {
        rule.mainClock.autoAdvance = false   // que el aviso no se quite solo a media prueba
        rule.setContent { AvoqadoTheme { contenido() } }
        rule.mainClock.advanceTimeByFrame()
    }

    /** Sin el foco, las teclas siguen llegando a la ventana de abajo, enteras y en orden. */
    private fun tomaElFoco(ventana: android.app.Dialog = ShadowDialog.getLatestDialog()) =
        ventana.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0

    /**
     * Sunmi D3, 17-dic: el aviso «Producto sin existencias» es otra ventana y tomaba el foco a media ráfaga: unas letras llegaban a la caja y
     * otras al aviso, en desorden o tiradas («Dropping event (no window focus)»): «EBIDAS-003», «EBBIDAS-002».
     */
    @Test fun `los avisos de la pistola no toman el foco`() {
        var cual by mutableStateOf(0)
        pintar {
            when (cual) {
                0 -> AvoqadoWarningToast(message = "Producto sin existencias", onDismiss = {}, pasajero = true)
                else -> AvoqadoSuccessToast(message = "Ronda enviada", onDismiss = {}, pasajero = true)
            }
        }
        repeat(2) {
            cual = it
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { assertFalse(tomaElFoco()) }
        }
    }

    /**
     * Codex r10: sólo el aviso que provoca el disparo deja seguir a la pistola. Los demás se leen antes de seguir y toman el foco como en
     * `develop`: «La terminal sí cobró este pago» (2.6 s), «Venta a medio cobrar» (6 s) y «No salió la comanda» (60 s, la pistola lo tapaba).
     */
    @Test fun `P1 los demas avisos toman el foco como antes`() {
        var cual by mutableStateOf(0)
        pintar {
            when (cual) {
                0 -> AvoqadoSuccessToast(message = "La terminal sí cobró este pago", onDismiss = {})
                1 -> AvoqadoWarningToast(message = "Venta a medio cobrar", onDismiss = {}, durationMs = 6000L)
                else -> AvoqadoErrorToast(message = "No salió la comanda de: Cocina", onDismiss = {}, durationMs = 60_000L)
            }
        }
        repeat(3) {
            cual = it
            rule.mainClock.advanceTimeByFrame()
            rule.runOnIdle { assertTrue("aviso $it", tomaElFoco()) }
        }
    }

    @Test fun `en la mesa sólo marcaba 0 y la ronda enviada dejan seguir a la pistola`() {
        val deja = com.avoqado.pos.tables.presentation.TableOrderViewModel.Companion::dejaSeguirLaPistola
        listOf("⚠️ \"Coca-Cola 600ml\" marcaba 0 — se agregó, revisa tus existencias", "Ronda enviada a cocina — Mesa 3",
            "Comanda registrada — Mesa 3", com.avoqado.pos.tables.presentation.TableOrderViewModel.MENSAJE_RONDA_SIN_CONEXION)
            .forEach { assertTrue(it, deja(it, false)) }
        listOf("No salió la comanda de: Cocina", "Cupón aplicado", "Cuenta actualizada", "Producto cancelado — se cayó",
            // Codex r11 #3: un menú que se llame igual que el final del aviso no es el aviso.
            "Menú: marcaba 0 — se agregó, revisa tus existencias")
            .forEach { assertFalse(it, deja(it, false)) }
        assertFalse(deja(null, false))
    }

    /**
     * Codex r11 #2: «No salió la comanda» (rojo, 60 s) en la cuenta de una mesa frena la pistola. Antes cualquier aviso de la mesa se
     * descontaba y el disparo que llegaba (lector de la Sunmi, o la ráfaga que WINDOWS rehace en «Buscar») ponía «marcaba 0» encima.
     */
    @Test fun `P1 en la mesa un aviso rojo frena la pistola`() {
        val deja = com.avoqado.pos.tables.presentation.TableOrderViewModel.Companion::dejaSeguirLaPistola
        assertFalse(deja("No salió la comanda de: Cocina", true))
        assertFalse(deja("⚠️ \"Coca-Cola 600ml\" marcaba 0 — se agregó, revisa tus existencias", true))
        val noFrenan = com.avoqado.pos.tables.presentation.ventanasQueNoFrenan(fichaAbierta = false, isTablet = true,
            avisoPasajero = deja("No salió la comanda de: Cocina", true))
        assertFalse(com.avoqado.pos.tables.presentation.disparoEntraALaCuenta(cobroAbierto = false, panelEncima = false, ventanasAbiertas = 1 - noFrenan))
    }

    /**
     * Codex r11 #1: un aviso que se lee es el diálogo de `develop`. Con la ventana a toda la pantalla del pasajero, tocar el margen de 20 dp
     * junto al recuadro («Revisa el saldo de la venta») lo cerraba; en el diálogo de antes ese margen es del aviso.
     */
    @Test fun `P1 tocar junto al recuadro de un aviso que se lee no lo cierra`() {
        var cerrado = 0
        pintar { AvoqadoWarningToast(message = "Revisa el saldo de la venta", onDismiss = { cerrado++ }, durationMs = Long.MAX_VALUE) }
        val texto = rule.onNodeWithText("Revisa el saldo de la venta")
        val nodo = texto.fetchSemanticsNode()
        var tarjeta = nodo
        while (androidx.compose.ui.semantics.SemanticsProperties.IsTraversalGroup !in tarjeta.config) tarjeta = tarjeta.parent!!
        val dx = tarjeta.boundsInRoot.left - nodo.boundsInRoot.left - 10f
        texto.performTouchInput { click(androidx.compose.ui.geometry.Offset(dx, height / 2f)) }
        rule.mainClock.advanceTimeBy(500)
        rule.runOnIdle { assertEquals(0, cerrado) }
    }

    /**
     * Otra ventana de la caja abierta («Nombre y notas»): se registra como lo hace cada una con `ImmersiveWindow`. Devuelve cómo cerrarla.
     * Directo y no con un `Dialog` de Compose: en Robolectric, con uno abierto, el segundo (el aviso) no llega a mostrarse (medido el 17-dic).
     */
    private fun abrirOtraVentana(): () -> Unit {
        val ventana = android.app.Dialog(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        return com.avoqado.pos.giftcards.presentation.escucharLectorEnDialogo(ventana) { false }
    }

    /**
     * Codex r3 #5: con otra ventana de la caja abierta («Nombre y notas», «Ordenar»), la pistola no va a la caja y el aviso toma el foco como
     * antes: así «atrás» cierra el aviso y no la ventana de abajo con lo que tenía escrito.
     */
    @Test fun `P1 con otra ventana de la caja abierta el aviso toma el foco`() {
        val cerrarOtra = abrirOtraVentana()
        pintar { AvoqadoWarningToast(message = "Ronda enviada a cocina", onDismiss = {}, pasajero = true) }
        rule.runOnIdle { assertTrue(tomaElFoco()) }
        cerrarOtra()
    }

    /** Codex r4 #2: la barra de notificaciones le quita el foco a la caja, pero no es una ventana de la caja: al cerrarla, la pistola sigue. */
    @Test fun `P1 con la barra de notificaciones abierta el aviso no toma el foco`() {
        lateinit var caja: android.view.View
        pintar { caja = androidx.compose.ui.platform.LocalView.current; AvoqadoWarningToast(message = "Producto sin existencias", onDismiss = {}, pasajero = true) }
        rule.runOnIdle { focoDeLaCaja(caja, false) }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle { assertFalse(tomaElFoco()) }
    }

    /**
     * Codex r5 #1: con el aviso encima de otra ventana que recibe la pistola (la ficha del producto en el teléfono), el aviso tiene el foco:
     * las teclas siguen siendo de la ventana de abajo y sólo «atrás» es del aviso.
     */
    @Test fun `P1 con el aviso encima de otra ventana la pistola sigue llegando a ella y atras cierra el aviso`() {
        val recibidas = mutableListOf<Int>()
        val ventana = android.app.Dialog(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        ventana.window!!.decorView   // como en el aparato, ya pintada
        val cerrarOtra = com.avoqado.pos.giftcards.presentation.escucharLectorEnDialogo(ventana) { recibidas += it.keyCode; false }
        var abierto by mutableStateOf(true)
        pintar { if (abierto) AvoqadoWarningToast(message = "Producto sin existencias", onDismiss = { abierto = false }, pasajero = true) }
        val aviso = ShadowDialog.getLatestDialog()
        val teclas = disparo("BEBIDAS-001")
        rule.runOnIdle { assertTrue(tomaElFoco(aviso)); teclas.forEach { aviso.dispatchKeyEvent(it) } }
        assertEquals(teclas.map { it.keyCode }, recibidas)
        recibidas.clear()
        rule.runOnIdle { listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).forEach { aviso.dispatchKeyEvent(KeyEvent(it, KeyEvent.KEYCODE_BACK)) } }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle { assertEquals(emptyList<Int>(), recibidas); assertFalse("«atrás» cierra el aviso", abierto) }
        cerrarOtra()
    }

    /** Si la ventana de abajo se cierra mientras el aviso sigue, el aviso suelta el foco y la pistola vuelve a la caja. */
    @Test fun `al cerrarse la ventana de abajo el aviso suelta el foco`() {
        val cerrarOtra = abrirOtraVentana()
        pintar { AvoqadoWarningToast(message = "Producto sin existencias", onDismiss = {}, pasajero = true) }
        rule.runOnIdle { assertTrue(tomaElFoco()) }
        cerrarOtra()
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle { assertFalse(tomaElFoco()) }
    }

    /** Los avisos no se cuentan como «otra ventana»: un segundo aviso no le quita la pistola a la caja. */
    @Test fun `un aviso encima de otro aviso tampoco toma el foco`() {
        var segundo by mutableStateOf(false)
        pintar {
            AvoqadoSuccessToast(message = "Ronda enviada", onDismiss = {}, pasajero = true)
            if (segundo) AvoqadoWarningToast(message = "Producto sin existencias", onDismiss = {}, pasajero = true)
        }
        segundo = true
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle { assertFalse(tomaElFoco()) }
    }

    /** Android lo avisa en un mensaje: se procesa aquí mismo, como en el aparato antes del siguiente cuadro. */
    private fun focoDeLaCaja(caja: android.view.View, tiene: Boolean) {
        org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowViewRootImpl>(caja.rootView.parent).callWindowFocusChanged(tiene)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(tiene, caja.hasWindowFocus())
    }

    /** Con botones ya no es un aviso pasajero: pide decidir (la comanda que no salió) y el disparo se queda fuera, como en un diálogo. */
    @Test fun `un aviso con botones si lo toma, aunque haya empezado sin ellos`() {
        var boton by mutableStateOf<String?>(null)
        pintar { AvoqadoWarningToast(message = "La comanda no salió", onDismiss = {}, primaryLabel = boton, onPrimary = {}, pasajero = true) }
        rule.runOnIdle { assertFalse(tomaElFoco()) }
        boton = "Volver a imprimir"
        rule.mainClock.advanceTimeByFrame()
        rule.runOnIdle { assertTrue(tomaElFoco()) }
    }

    /** Codex r9 #1: «Revisa el saldo de la venta» no se va solo y se lee antes de seguir: toma el foco, como en `develop`. */
    @Test fun `P1 un aviso que no se va solo toma el foco`() {
        pintar { AvoqadoWarningToast(message = "Revisa el saldo de la venta", onDismiss = {}, durationMs = Long.MAX_VALUE) }
        rule.runOnIdle { assertTrue(tomaElFoco()) }
    }

    /** Sin el foco, Android deja pasar a la caja lo que se toca fuera del recuadro: el toque para cerrarlo apretaría «Cobrar». */
    @Test fun `tocar fuera del aviso lo cierra y no aprieta lo de abajo`() {
        var cerrado = 0
        pintar { AvoqadoWarningToast(message = "Producto sin existencias", onDismiss = { cerrado++ }, pasajero = true) }
        rule.mainClock.advanceTimeByFrame()
        val ventana = ShadowDialog.getLatestDialog().window!!.decorView
        // Toda la pantalla de verdad: con el tamaño que Compose calcula, en la D3 quedaban descubiertas las pestañas de abajo (954 de 1080 px).
        val medidas = ShadowDialog.getLatestDialog().window!!.attributes
        rule.runOnIdle { assertEquals(MATCH_PARENT to MATCH_PARENT, medidas.width to medidas.height) }
        fun tocar(x: Float, y: Float) {
            rule.runOnIdle {
                listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 20L).forEach { (accion, hora) ->
                    ventana.dispatchTouchEvent(MotionEvent.obtain(0, hora, accion, x, y, 0))
                }
            }
            rule.mainClock.advanceTimeBy(100)
        }
        tocar(ventana.width / 2f, ventana.height / 2f)
        assertEquals("tocar el aviso mismo no lo cierra, como antes", 0, cerrado)
        tocar(5f, 5f)
        assertEquals(1, cerrado)
    }

    private val consulta = MutableStateFlow("")
    private val vm = mockk<CartViewModel>(relaxed = true) {
        every { searchQuery } returns consulta
        every { busqueda } returns MutableStateFlow(com.avoqado.pos.pos.presentation.cart.Busqueda())
        every { cierresDeHojas } returns MutableStateFlow(0)
        every { familias } returns MutableStateFlow(emptyMap())
        every { updateSearchQuery(any()) } answers { consulta.value = firstArg() }
    }
    private lateinit var vista: android.view.View

    private fun abrirBuscador(llevas: String? = null) {
        var buscando by mutableStateOf(false)
        rule.setContent {
            vista = androidx.compose.ui.platform.LocalView.current
            AvoqadoTheme {
                CompositionLocalProvider(LocalLectorHid provides bus) {
                    if (buscando) SearchOverlayView(viewModel = vm, onProductTap = {}, onDismiss = {}, llevas = llevas)
                }
            }
        }
        rule.runOnIdle { buscando = true }   // como en la caja: la pantalla ya estaba y se abre encima (pide el foco al abrirse)
        rule.waitForIdle()
    }

    /** Las teclas que el campo NO se quedó: ésas las escribe el teclado de Android o llegan a la pantalla. */
    private fun alCampo(teclas: List<KeyEvent>): List<KeyEvent> {
        val pasaron = mutableListOf<KeyEvent>()
        rule.runOnIdle { teclas.filterTo(pasaron) { !vista.dispatchKeyEventPreIme(it) } }
        rule.waitForIdle()
        return pasaron
    }

    @Test fun `con el cursor en Buscar los disparos se leen, no se escriben y la busqueda se queda`() {
        abrirBuscador()
        rule.onNode(hasSetTextAction()).performTextInput("agua")
        val pasaron = alCampo(disparo("BEBIDAS-001")) + alCampo(disparo("BEBIDAS-003"))
        assertEquals(listOf("BEBIDAS-001", "BEBIDAS-003"), leidos)
        // Ni la primera letra de una pistola que el lector todavía no conoce: el Shift sí puede pasar, no escribe.
        assertEquals(emptyList<Int>(), pasaron.map { it.keyCode }.filter { it != KeyEvent.KEYCODE_SHIFT_LEFT })
        assertEquals("agua", consulta.value)
        rule.onNodeWithText("Buscar").assertExists()
    }

    /** La cajera cierra «Buscar» a media ráfaga: unas teclas las vio el campo y otras la pantalla. Es el mismo lector. */
    @Test fun `un disparo partido entre Buscar y la pantalla llega entero`() {
        abrirBuscador()
        val teclas = disparo("BEBIDAS-001")
        alCampo(teclas.take(8))
        rule.runOnIdle { teclas.drop(8).forEach(bus::procesar) }
        assertEquals(listOf("BEBIDAS-001"), leidos)
    }

    /** Dos «0» seguidos que el sistema entrega en el mismo milisegundo son dos teclas, no una (D3: «BEBIDAS-02»). */
    @Test fun `dos teclas iguales en el mismo milisegundo cuentan dos`() {
        abrirBuscador()
        val ahora = SystemClock.uptimeMillis()
        alCampo(disparo("BEBIDAS-001").map { KeyEvent(ahora, ahora, it.action, it.keyCode, 0, it.metaState, PISTOLA, it.scanCode) })
        assertEquals(listOf("BEBIDAS-001"), leidos)
    }

    @Test fun `quien escribe en la pantalla no pierde letras`() {
        abrirBuscador()
        rule.onNode(hasSetTextAction()).performTextInput("agua")
        val borrar = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0)
        val letra = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_S, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0)
        assertEquals(listOf(borrar, letra), alCampo(listOf(borrar, letra)))
        assertEquals("agua", consulta.value)
        assertEquals(emptyList<String>(), leidos)
    }

    /** En el teléfono «Buscar» tapa la venta: sin esto la cajera no ve que el disparo entró. */
    @Test fun `el buscador del telefono dice cuanto lleva la venta`() {
        abrirBuscador(llevas = "Carrito (3)")
        rule.onNodeWithText("Carrito (3)").assertExists()
    }

    /** Con la nota abierta la ficha le avisa a SU pantalla: la de una mesa que se está yendo no deja sorda a la de Cobrar. */
    @Test fun `la ficha avisa a su pantalla mientras hay una nota a medio escribir`() {
        var enLaMesa by mutableStateOf(true)
        var mesaAMedias = false
        var cobrarAMedias = false
        rule.setContent {
            AvoqadoTheme {
                Ficha("Coca-Cola 600ml") { cobrarAMedias = it }
                if (enLaMesa) Ficha("Agua Mineral 1L") { mesaAMedias = it }   // la última va encima: recibe el toque
            }
        }
        rule.onAllNodesWithText("Nota del producto")[1].performClick()
        rule.waitForIdle()
        assertEquals(true, mesaAMedias)
        assertFalse(cobrarAMedias)
        enLaMesa = false
        rule.waitForIdle()
        assertFalse(mesaAMedias)
    }

    /** En «Descuentos» no hay nada escrito que perder: otro disparo cambia de ficha, como siempre (Codex r2 #5, también en WINDOWS). */
    @Test fun `la lista de descuentos de la ficha no cuenta como algo a medias`() {
        var aMedias = false
        rule.setContent { AvoqadoTheme { Ficha("Coca-Cola 600ml") { aMedias = it } } }
        rule.onNodeWithText("Descuentos").performClick()
        rule.waitForIdle()
        assertFalse(aMedias)
    }

    @Composable private fun Ficha(nombre: String, aMedias: (Boolean) -> Unit) =
        com.avoqado.pos.pos.presentation.product.ProductDetailPanel(
            product = com.avoqado.pos.pos.data.model.Product(nombre, nombre, priceValue = 20.0), isTablet = true,
            onAddToCart = { _, _, _, _, _, _, _, _ -> }, onDismiss = {}, aMedias = aMedias,
        )

    private companion object { const val PISTOLA = 7 }
}
