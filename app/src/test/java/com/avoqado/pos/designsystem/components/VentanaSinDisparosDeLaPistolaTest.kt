package com.avoqado.pos.designsystem.components

import android.app.Application
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * hz:f28a005c:D8 (Sunmi D3, 15-dic): con «Elige cómo se paga la diferencia» abierta, un disparo de la pistola apretó «Efectivo» con su
 * Enter y registró el cobro sin que nadie lo tocara.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h540dp-land")
class VentanaSinDisparosDeLaPistolaTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var efectivo = 0

    private fun abrir() {
        rule.setContent {
            AvoqadoTheme {
                AvoqadoDialog(title = "Elige cómo se paga la diferencia", onDismiss = {}) {
                    PrimaryButton(text = "Efectivo", onClick = { efectivo++ }, fullWidth = true)
                }
            }
        }
        rule.onNodeWithText("Efectivo").assertIsDisplayed()
    }

    private fun teclas(codigo: String, pausaMs: Long): List<KeyEvent> {
        var ms = SystemClock.uptimeMillis()
        val letras = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(codigo.toCharArray()).orEmpty().toList()
        val enter = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { KeyEvent(it, KeyEvent.KEYCODE_ENTER) }
        return (letras + enter).map { ms += pausaMs; KeyEvent(ms, ms, it.action, it.keyCode, 0, it.metaState, 7, it.scanCode) }
    }

    private fun mandar(eventos: List<KeyEvent>) {
        // El foco inicial de una ventana lo pone la primera tecla: se baja al botón como lo deja Android al salir del modo táctil.
        eventos.forEach { e -> rule.runOnIdle { ShadowDialog.getLatestDialog().dispatchKeyEvent(e) } }
        rule.waitForIdle()
    }

    private fun enfocarElBoton() = mandar(
        listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { KeyEvent(0L, 0L, it, KeyEvent.KEYCODE_TAB, 0, 0, 3, 0) } +
            listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { KeyEvent(0L, 0L, it, KeyEvent.KEYCODE_TAB, 0, 0, 3, 0) },
    )

    @Test fun `un disparo no aprieta el boton de la ventana`() {
        abrir()
        enfocarElBoton()
        repeat(3) { mandar(teclas("BEBIDAS-001", pausaMs = 3)) }
        assertEquals(0, efectivo)
    }

    /** Codex r3 #1: el ritmo no basta para reconocerla. */
    @Test fun `tampoco lo aprieta un codigo de 3 letras ni una pistola lenta`() {
        abrir()
        enfocarElBoton()
        mandar(teclas("A-1", pausaMs = 3))
        mandar(teclas("BEBIDAS-001", pausaMs = 300))
        assertEquals(0, efectivo)
    }

    /** En ANDROID los botones de una ventana se aprietan con el dedo: no hay teclado (founder, 17-nov) y el Enter es de la pistola. */
    @Test fun `un Enter suelto tampoco lo aprieta, el dedo si`() {
        abrir()
        enfocarElBoton()
        mandar(teclas("", pausaMs = 200))
        assertEquals(0, efectivo)
        rule.onNodeWithText("Efectivo").performClick()
        assertEquals(1, efectivo)
    }

    /** Codex r3 #2: en un teclado físico, un PIN tecleado muy rápido parece una pistola; su Enter tiene que confirmar. */
    @Test fun `un PIN tecleado rapido se confirma con Enter`() {
        var pin by androidx.compose.runtime.mutableStateOf("")
        var confirmados = 0
        rule.setContent {
            AvoqadoTheme {
                AvoqadoDialog(title = "Cambiar usuario", onDismiss = {}) {
                    com.avoqado.pos.timeclock.presentation.PinPadView(pin = pin, onPinChange = { pin = it }, leerPin = { pin }, compact = true,
                        onConfirmar = { confirmados++ })
                }
            }
        }
        rule.waitForIdle()
        mandar(teclas("1234", pausaMs = 40))
        assertEquals("1234", pin)
        assertEquals(1, confirmados)
    }

    // hz:f28a005c:D9: las hojas, las ventanas sueltas y los importes que se teclean (retiro de caja, reembolso, «Monto recibido»).

    private var veces = 0

    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    private fun abrirHoja(dentro: @androidx.compose.runtime.Composable () -> Unit = {}) {
        rule.setContent {
            AvoqadoTheme {
                AvoqadoModalBottomSheet(onDismissRequest = {}) {
                    dentro()
                    PrimaryButton(text = "Reembolsar $450.00", onClick = { veces++ }, fullWidth = true)
                }
            }
        }
        rule.onNodeWithText("Reembolsar $450.00").assertExists()
    }

    /** El dedo: en Robolectric el toque por coordenadas no atina dentro de una hoja; se verifica en la tableta. */
    private fun tocar(texto: String) =
        rule.onNodeWithText(texto).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)

    private fun enfocar(texto: String) {
        enfocarElBoton()   // saca a la ventana del modo táctil: sin eso un botón no puede tener el foco
        rule.onNodeWithText(texto).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
        rule.onNodeWithText(texto).assertIsFocused()
    }

    @Test fun `un disparo no aprieta el boton de una hoja, el dedo si`() {
        abrirHoja()
        enfocar("Reembolsar $450.00")
        repeat(3) { mandar(teclas("BEBIDAS-001", pausaMs = 3)) }
        mandar(teclas("A-1", pausaMs = 3))
        mandar(teclas("", pausaMs = 1_500))   // el Enter que llega tarde, o de un disparo que empezó en otra ventana (Codex r1 #6)
        assertEquals(0, veces)
        tocar("Reembolsar $450.00")
        assertEquals(1, veces)
    }

    @Test fun `un codigo con espacio tampoco lo aprieta`() {
        abrirHoja()
        enfocar("Reembolsar $450.00")
        mandar(teclas("KIT 01", pausaMs = 3))
        assertEquals(0, veces)
    }

    @Test fun `una hoja con su propio lector lo conserva y sigue sin apretarse`() {
        var conLector by androidx.compose.runtime.mutableStateOf(true)
        val oidas = StringBuilder()
        abrirHoja {
            if (conLector) com.avoqado.pos.giftcards.presentation.LectorHidDeLaVentana { e ->
                if (e.action == KeyEvent.ACTION_DOWN) oidas.append(if (e.keyCode == KeyEvent.KEYCODE_ENTER) '\n' else e.unicodeChar.toChar())
                false
            }
        }
        enfocar("Reembolsar $450.00")
        oidas.setLength(0)
        mandar(teclas("ABC1", pausaMs = 3))
        assertEquals("ABC1\n", oidas.toString())
        assertEquals(0, veces)
        // Al irse el lector de la hoja, la protección se queda.
        conLector = false
        rule.waitForIdle()
        mandar(teclas("ABC1", pausaMs = 3))
        assertEquals(0, veces)
    }

    @Test fun `un disparo no aprieta el boton de una ventana suelta`() {
        rule.setContent {
            AvoqadoTheme {
                androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
                    ImmersiveWindow()
                    PrimaryButton(text = "Cobrar $80.00", onClick = { veces++ }, fullWidth = true)
                }
            }
        }
        enfocar("Cobrar $80.00")
        mandar(teclas("BEBIDAS-001", pausaMs = 3))
        assertEquals(0, veces)
    }

    @Test fun `un disparo no aprieta el boton de un aviso ni de una pantalla completa`() {
        var pantalla by androidx.compose.runtime.mutableStateOf(false)
        rule.setContent {
            AvoqadoTheme {
                if (pantalla) AvoqadoFullScreenModal(title = "Usar puntos", onDismiss = {}) {
                    PrimaryButton(text = "Continuar", onClick = { veces++ }, fullWidth = true)
                }
            }
        }
        pantalla = true
        enfocar("Continuar")
        mandar(teclas("BEBIDAS-001", pausaMs = 3))
        assertEquals(0, veces)
    }

    /** El Enter baja en un campo, el campo pasa el foco al botón y el mismo Enter, al soltarse, lo apretaba. */
    @Test fun `el Enter de un campo no aprieta al soltarse el boton que sigue`() {
        var monto by androidx.compose.runtime.mutableStateOf("")
        abrirHoja {
            androidx.compose.material3.TextField(
                value = monto, onValueChange = { monto = it }, singleLine = true,
                modifier = androidx.compose.ui.Modifier.testTag("monto"),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Next),
            )
        }
        rule.onNodeWithTag("monto").performClick()
        mandar(teclas("750105531", pausaMs = 3))
        assertEquals(0, veces)
    }

    /** «Aceptar» un pedido en línea es esto: los minutos son botones. Codex r1 del código, #5: sin esta prueba se podía quitar el filtro. */
    @Test fun `un disparo no aprieta el boton de un AlertDialog`() {
        rule.setContent {
            AvoqadoTheme {
                AvoqadoAlertDialog(onDismissRequest = {}, confirmButton = { PrimaryButton(text = "15 min", onClick = { veces++ }) },
                    text = { androidx.compose.material3.Text("Aceptar pedido") })
            }
        }
        enfocar("15 min")
        mandar(teclas("BEBIDAS-001", pausaMs = 3))
        assertEquals(0, veces)
        tocar("15 min")
        assertEquals(1, veces)
    }

    /** El motivo del reembolso y «Quitar cliente»: un menú es un `Popup`, sin `Dialog` (Codex r1 del código, #2). */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun `un disparo no elige el renglon de un menu`() {
        var conFiltro by androidx.compose.runtime.mutableStateOf(false)
        rule.setContent {
            AvoqadoTheme {
                val renglon: @androidx.compose.runtime.Composable () -> Unit = {
                    val modo = androidx.compose.ui.platform.LocalInputModeManager.current
                    androidx.compose.runtime.LaunchedEffect(Unit) { modo.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard) }
                    androidx.compose.material3.DropdownMenuItem(text = { androidx.compose.material3.Text("Cargo duplicado") }, onClick = { veces++ })
                }
                if (conFiltro) AvoqadoDropdownMenu(expanded = true, onDismissRequest = {}) { renglon() }
                else androidx.compose.material3.DropdownMenu(expanded = true, onDismissRequest = {}) { renglon() }
            }
        }
        fun enter() {
            rule.onNodeWithText("Cargo duplicado").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
            rule.onNodeWithText("Cargo duplicado").assertIsFocused()
            rule.onNodeWithText("Cargo duplicado").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        }
        enter()
        assertEquals("el de Material sí lo elige: por eso no se usa directo", 1, veces)
        conFiltro = true
        rule.waitForIdle()
        enter()
        assertEquals(1, veces)
        tocar("Cargo duplicado")
        assertEquals(2, veces)
    }

    /** «Pagar con saldo» del mostrador va en la pantalla principal, sin ventana encima (Codex r1 del código, #1). */
    @Test fun `en la pantalla principal un Enter suelto solo llega a un campo`() {
        var nombre by androidx.compose.runtime.mutableStateOf("")
        rule.setContent {
            AvoqadoTheme {
                androidx.compose.material3.TextField(value = nombre, onValueChange = { nombre = it },
                    modifier = androidx.compose.ui.Modifier.testTag("nombre"))
            }
        }
        fun sePierde(tecla: Int) = rule.runOnIdle {
            com.avoqado.pos.giftcards.presentation.enterParaUnBoton(KeyEvent(KeyEvent.ACTION_DOWN, tecla), rule.activity.currentFocus)
        }
        assertEquals(true, sePierde(KeyEvent.KEYCODE_ENTER))
        assertEquals(false, sePierde(KeyEvent.KEYCODE_A))
        rule.onNodeWithTag("nombre").performClick()
        assertEquals(false, sePierde(KeyEvent.KEYCODE_ENTER))
    }

    /** Codex r1 #5: una pistola que termina con Tab + Enter, con el cursor en «Concepto»: Tab brinca a «Confirmar». */
    @Test fun `Tab y Enter desde un campo no aprietan el boton`() {
        var concepto by androidx.compose.runtime.mutableStateOf("")
        abrirHoja {
            androidx.compose.material3.TextField(value = concepto, onValueChange = { concepto = it }, singleLine = true,
                modifier = androidx.compose.ui.Modifier.testTag("concepto"))
        }
        rule.onNodeWithTag("concepto").performClick()
        val disparo = teclas("ABC1", pausaMs = 3)
        val tab = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { KeyEvent(0L, 0L, it, KeyEvent.KEYCODE_TAB, 0, 0, 7, 0) }
        mandar(disparo.dropLast(2) + tab)
        rule.onNodeWithText("Reembolsar $450.00").assertIsFocused()
        mandar(disparo.takeLast(2))
        assertEquals(0, veces)
    }

    /** Codex r1 #4: el teclado de PIN de la ventana de abajo no le quita la protección a la de encima. */
    @Test fun `una ventana encima de un PIN tampoco se aprieta`() {
        rule.setContent {
            AvoqadoTheme {
                AvoqadoDialog(title = "Autorizar retiro", onDismiss = {}) {
                    com.avoqado.pos.timeclock.presentation.PinPadView(pin = "", onPinChange = {}, leerPin = { "" }, compact = true)
                }
                AvoqadoDialog(title = "Retiro", onDismiss = {}) {
                    PrimaryButton(text = "Retirar $450.00", onClick = { veces++ }, fullWidth = true)
                }
            }
        }
        enfocar("Retirar $450.00")
        mandar(teclas("7501", pausaMs = 3))
        assertEquals(0, veces)
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    /** Codex r1 #3: el nombre lo confirma «Listo» del teclado de la pantalla o el botón; el Enter de la pistola abría la cuenta. */
    @Test fun `Abrir cuenta no se confirma con un disparo en el nombre`() {
        val abiertas = mutableListOf<String>()
        rule.setContent {
            AvoqadoTheme {
                com.avoqado.pos.tables.presentation.AbrirCuentaSheet(
                    actionState = com.avoqado.pos.tables.presentation.TableActionState.Idle, onAbrir = { nombre, _ -> abiertas += nombre })
            }
        }
        val nombre = rule.onNode(androidx.compose.ui.test.hasSetTextAction())
        nombre.performTextInput("BEBIDAS-001")
        nombre.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        assertEquals(emptyList<String>(), abiertas)
        nombre.performImeAction()   // «Listo» del teclado de la pantalla
        assertEquals(listOf("BEBIDAS-001"), abiertas)
    }

    private val ean = "7501055310883"

    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    @Test fun `Monto recibido del mostrador no toma un codigo como efectivo`() {
        val cobrados = mutableListOf<Int>()
        rule.setContent {
            AvoqadoTheme {
                com.avoqado.pos.payment.presentation.CustomCashSheet(totalCents = 8_000, onConfirm = { cobrados += it }, onDismiss = {})
            }
        }
        rule.waitForIdle()
        mandar(teclas(ean, pausaMs = 3))
        assertEquals(emptyList<Int>(), cobrados)
        rule.onNodeWithText("Mínimo $80.00").assertExists()
        // Con lo que le dieron ya puesto con el dedo, un disparo tampoco lo cambia ni lo confirma.
        listOf("1", "0", "0", "0", "0").forEach { tocar(it); rule.waitForIdle() }
        mandar(teclas(ean, pausaMs = 3))
        mandar(teclas("123", pausaMs = 3))
        assertEquals(emptyList<Int>(), cobrados)
        rule.onNodeWithText("Cambio: $20.00").assertExists()
    }

    @Test fun `Monto recibido de una mesa no toma un codigo como efectivo`() {
        val cobrados = mutableListOf<Int>()
        rule.setContent {
            AvoqadoTheme {
                com.avoqado.pos.payment.presentation.EfectivoRecibidoEnMesa(
                    totalCents = 8_000, esUltimo = false, puedeConfirmar = true, onConfirm = { cobrados += it }, onDismiss = {},
                    recibidoInicialCents = null, preparando = true,
                )
            }
        }
        rule.waitForIdle()
        mandar(teclas(ean, pausaMs = 3))
        assertEquals(emptyList<Int>(), cobrados)
        rule.onNodeWithText("—").assertExists()   // «Cambio a devolver —»: no entró nada
    }
}
