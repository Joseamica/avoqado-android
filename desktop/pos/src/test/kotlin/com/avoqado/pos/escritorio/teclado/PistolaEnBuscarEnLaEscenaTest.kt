package com.avoqado.pos.escritorio.teclado

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.Density
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.escritorio.enElHiloDeSwing
import com.avoqado.pos.giftcards.presentation.VentanaDeAviso
import com.avoqado.pos.pos.presentation.scanner.BuscadorConElCursor
import com.avoqado.pos.pos.presentation.scanner.avisaAlLectorDeWindows
import java.awt.event.KeyEvent
import javax.swing.SwingUtilities
import org.junit.Rule
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** «Buscar» REAL de Compose con el lector delante, como en la ventana de la caja (hz:bddf63f4:D1). */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class PistolaEnBuscarEnLaEscenaTest {
    private var consulta by mutableStateOf("")
    private var abierto by mutableStateOf(true)
    private var aviso by mutableStateOf(false)
    private val codigos = mutableListOf<String>()
    private val origen = object : java.awt.Component() {}
    private val buscador = FocusRequester()
    private val otro = FocusRequester()
    private var ms = 1_000L

    // Como en la ventana, y como cuando otra prueba de la suite ya abrió Compose con Swing: cada cambio de estado se avisa después, en el
    // hilo de Swing. Sin esto la prueba sólo veía ese hilo 1 de cada ~9 corridas de la suite entera (la falla del 17-dic).
    private val avisoEnSwing = Snapshot.registerGlobalWriteObserver { SwingUtilities.invokeLater { Snapshot.sendApplyNotifications() } }

    /**
     * Y como en la ventana, todo corre en el hilo de Swing. Fuera de él, ese aviso llegaba a media tecla y se perdían letras: medido el
     * 17-dic, 36 de 40 vueltas perdían alguna fuera de Swing y 0 de 40 dentro.
     */
    @get:Rule val enSwing = enElHiloDeSwing

    @AfterTest fun soltarElAviso() = avisoEnSwing.dispose()

    private fun conBuscar(prueba: ImageComposeScene.(LectorDePistola) -> Unit) {
        val escena = ImageComposeScene(600, 300, Density(1f)) {
            CompositionLocalProvider(LocalEsEscritorio provides true) {
                MaterialTheme {
                    Column {
                        if (abierto) SearchPillField(
                            query = consulta, onQueryChange = { consulta = it }, placeholder = "Buscar productos...",
                            textFieldModifier = Modifier.focusRequester(buscador).avisaAlLectorDeWindows({ consulta }, { consulta = it }),
                        )
                        SearchPillField(query = "", onQueryChange = {}, placeholder = "Buscar cliente", textFieldModifier = Modifier.focusRequester(otro))
                        if (aviso) VentanaDeAviso(pasajero = true, alCerrar = { aviso = false }) { Text("Producto sin existencias") }
                    }
                }
            }
        }
        val lector = LectorDePistola(
            reenviar = { escena.sendKeyEvent(teclaDeCompose(it)) },
            emitir = { codigos += it },
            programar = { _, _ -> },
        )
        try {
            escena.cuadro(); buscador.requestFocus(); escena.cuadro()
            escena.prueba(lector)
        } finally { escena.close() }
    }

    // Como en la ventana, donde todo corre en el hilo de Swing: lo escrito por fuera de la escena se avisa antes de pintar. Sin esto, el
    // aviso lo manda otro hilo y a veces llegaba tarde (la prueba fallaba 1 de cada varias corridas).
    private fun ImageComposeScene.pintar() { Snapshot.sendApplyNotifications(); render(ms * 1_000_000) }

    private fun ImageComposeScene.cuadro() { ms += 16; pintar() }

    /** Como llega a la ventana: primero el lector y, si no se la queda, Compose. [cadaCuantas] teclas se vuelve a pintar (0 = PC lenta). */
    private fun ImageComposeScene.teclear(lector: LectorDePistola, texto: String, cadaMs: Long, cadaCuantas: Int = 1) {
        texto.forEachIndexed { i, c ->
            val vk = if (c == '\n') KeyEvent.VK_ENTER else KeyEvent.getExtendedKeyCodeForChar(c.code)
            listOf(
                KeyEvent(origen, KeyEvent.KEY_PRESSED, ms, 0, vk, c),
                KeyEvent(origen, KeyEvent.KEY_TYPED, ms, 0, KeyEvent.VK_UNDEFINED, c),
                KeyEvent(origen, KeyEvent.KEY_RELEASED, ms + 1, 0, vk, c),
            ).forEach { if (!lector.procesar(it, true, BuscadorConElCursor.actual)) sendKeyEvent(teclaDeCompose(it)) }
            ms += cadaMs
            if (cadaCuantas > 0 && (i + 1) % cadaCuantas == 0) pintar()
        }
    }

    @Test fun `P1 la persona busca, dispara tres veces y sigue escribiendo`() = listOf(1, 4, 0).forEach { cadaCuantas ->
        consulta = ""; codigos.clear()
        conBuscar { lector ->
            teclear(lector, "agua", cadaMs = 120)
            assertEquals("agua", consulta)
            repeat(3) { teclear(lector, "bebidas003\n", cadaMs = 8, cadaCuantas = cadaCuantas); ms += 400 }
            cuadro(); cuadro()
            assertEquals(List(3) { "bebidas003" }, codigos, "pintando cada $cadaCuantas")
            assertEquals("agua", consulta)
            teclear(lector, " mineral", cadaMs = 120)   // el campo de verdad volvió a «agua» y su cursor sigue al final
            assertEquals("agua mineral", consulta)
        }
    }

    @Test fun `P1 el campo avisa solo mientras tiene el cursor`() = conBuscar {
        assertNotNull(BuscadorConElCursor.actual)
        otro.requestFocus(); cuadro()
        assertNull(BuscadorConElCursor.actual, "«Buscar cliente»: ahí la pistola sigue tecleando")
        buscador.requestFocus(); cuadro()
        assertNotNull(BuscadorConElCursor.actual)
        abierto = false; cuadro(); cuadro()
        assertNull(BuscadorConElCursor.actual, "al cerrar «Buscar» no queda nadie")
    }

    // Codex r3 #4 y #6: el aviso que se quita solo no se queda con el teclado (como en ANDROID). Con él encima, la persona sigue escribiendo
    // en «Buscar» y el disparo entra; antes era otra capa con el foco y las teclas caían en él.
    @Test fun `P1 con el aviso encima la persona sigue escribiendo y el disparo entra`() {
        consulta = ""; codigos.clear(); aviso = false
        conBuscar { lector ->
            teclear(lector, "agua", cadaMs = 120)
            aviso = true; cuadro(); cuadro()
            teclear(lector, "bebidas003\n", cadaMs = 8)
            cuadro()
            assertEquals(listOf("bebidas003"), codigos)
            assertEquals("agua", consulta, "con el aviso encima")
            teclear(lector, " mineral", cadaMs = 120)
            assertEquals("agua mineral", consulta)
        }
    }

    /** Sin el foco, el aviso tiene que seguir tapando: el clic que lo quita no aprieta lo de abajo («Cobrar»). */
    @Test fun `tocar fuera del aviso lo quita y no aprieta lo de abajo`() {
        var cerrado = 0
        var abajo = 0
        val escena = ImageComposeScene(600, 300, Density(1f)) {
            MaterialTheme {
                androidx.compose.material3.Button(onClick = { abajo++ }, modifier = Modifier.fillMaxSize()) { Text("Cobrar") }
                VentanaDeAviso(pasajero = true, alCerrar = { cerrado++ }) { Text("Producto sin existencias") }
            }
        }
        try {
            repeat(3) { escena.cuadro() }
            listOf(androidx.compose.ui.input.pointer.PointerEventType.Press, androidx.compose.ui.input.pointer.PointerEventType.Release).forEach {
                escena.sendPointerEvent(it, androidx.compose.ui.geometry.Offset(10f, 10f), timeMillis = ms); ms += 50; escena.cuadro()
            }
            escena.cuadro()
            assertEquals(1 to 0, cerrado to abajo, "(veces que se cerró, veces que se apretó «Cobrar»)")
        } finally { escena.close() }
    }

    /**
     * Codex r4 #1: sin el foco, el Esc del aviso caía en la ventana de abajo y cerraba «Nombre y notas» con lo escrito. Ahora cierra sólo el
     * aviso, en la tecla y en la que se suelta.
     */
    @Test fun `P1 Esc con el aviso encima cierra el aviso y no la ventana de abajo`() {
        var notas by mutableStateOf(true)
        var avisoAbierto by mutableStateOf(true)
        val escena = ImageComposeScene(600, 300, Density(1f)) {
            MaterialTheme {
                if (notas) androidx.compose.ui.window.Dialog(onDismissRequest = { notas = false }) { Text("Nombre y notas: sin cebolla") }
                if (avisoAbierto) VentanaDeAviso(pasajero = true, alCerrar = { avisoAbierto = false }) { Text("Ronda enviada a cocina") }
            }
        }
        try {
            repeat(3) { escena.cuadro() }
            listOf(KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED).forEach { tipo ->
                val esc = KeyEvent(origen, tipo, ms, 0, KeyEvent.VK_ESCAPE, KeyEvent.CHAR_UNDEFINED)
                if (!com.avoqado.pos.giftcards.presentation.AvisosPasajeros.atenderEsc(esc)) escena.sendKeyEvent(teclaDeCompose(esc))
                ms += 50; escena.cuadro()
            }
            assertEquals(false to true, avisoAbierto to notas, "(aviso abierto, «Nombre y notas» abierta)")
        } finally { escena.close() }
    }

    private fun esc(escena: ImageComposeScene, vararg tipos: Int) = tipos.forEach { tipo ->
        val e = KeyEvent(origen, tipo, ms, 0, KeyEvent.VK_ESCAPE, KeyEvent.CHAR_UNDEFINED)
        if (!com.avoqado.pos.giftcards.presentation.AvisosPasajeros.atenderEsc(e)) escena.sendKeyEvent(teclaDeCompose(e))
        ms += 50; escena.cuadro()
    }

    /** Codex r5 #5: sostenido, Windows repite el Esc; la repetición ya no encuentra aviso y cerraba «Nombre y notas» con lo escrito. */
    @Test fun `P1 Esc sostenido cierra el aviso y no la ventana de abajo`() {
        var notas by mutableStateOf(true)
        var avisoAbierto by mutableStateOf(true)
        var escena: ImageComposeScene? = null
        escena = ImageComposeScene(600, 300, Density(1f)) {
            MaterialTheme {
                if (notas) androidx.compose.ui.window.Dialog(onDismissRequest = { notas = false }) { Text("Nombre y notas: sin cebolla") }
                if (avisoAbierto) VentanaDeAviso(pasajero = true, alCerrar = { avisoAbierto = false }) { Text("Ronda enviada a cocina") }
            }
        }
        try {
            repeat(3) { escena.cuadro() }
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_PRESSED, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(false to true, avisoAbierto to notas, "(aviso abierto, «Nombre y notas» abierta)")
        } finally { escena.close() }
    }

    /**
     * Codex r5 #6 y r6 #1 (parada tras r7): con un aviso en pantalla Esc sólo quita avisos, aunque un diálogo más nuevo quede encima, y
     * dejarlo sostenido no cierra nada más. El diálogo conserva lo suyo y el segundo Esc lo cierra.
     */
    @Test fun `P1 Esc con un dialogo encima del aviso quita el aviso y el segundo Esc cierra el dialogo`() = listOf(1, 3).forEach { veces ->
        var avisoAbierto by mutableStateOf(true)
        var noEncontrado by mutableStateOf(false)
        var escena: ImageComposeScene? = null
        try {
            escena = ImageComposeScene(600, 300, Density(1f)) {
                MaterialTheme {
                    if (avisoAbierto) VentanaDeAviso(pasajero = true, alCerrar = { avisoAbierto = false }) { Text("No salió la comanda de: Cocina") }
                    if (noEncontrado) androidx.compose.ui.window.Dialog(onDismissRequest = { noEncontrado = false }) { Text("Producto no encontrado") }
                }
            }
            repeat(3) { escena.cuadro() }
            noEncontrado = true
            repeat(3) { escena.cuadro() }
            esc(escena, *IntArray(veces) { KeyEvent.KEY_PRESSED }, KeyEvent.KEY_RELEASED)
            assertEquals(false to true, avisoAbierto to noEncontrado, "con $veces: (aviso abierto, «Producto no encontrado» abierta)")
            ms += 2_000
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(false, noEncontrado, "el segundo Esc ya es del diálogo")
        } finally { escena?.close() }
    }

    /** Codex r7 #1: el teclado en pantalla de la caja se dibuja encima del aviso; el Esc quita el aviso y no «Nombre y notas». */
    @Test fun `P1 Esc quita el aviso aunque el teclado en pantalla quede encima`() {
        var notas by mutableStateOf(true)
        var avisoAbierto by mutableStateOf(false)
        var teclado by mutableStateOf(false)
        var escena: ImageComposeScene? = null
        try {
            escena = ImageComposeScene(600, 300, Density(1f)) {
                MaterialTheme {
                    if (notas) androidx.compose.ui.window.Dialog(onDismissRequest = { notas = false }) { Text("Nombre y notas: sin cebolla") }
                    if (avisoAbierto) VentanaDeAviso(pasajero = true, alCerrar = { avisoAbierto = false }) { Text("No salió la comanda de: Cocina") }
                    if (teclado) androidx.compose.ui.window.Popup(properties = androidx.compose.ui.window.PopupProperties(focusable = false)) { Text("Q W E R T Y") }
                }
            }
            repeat(3) { escena.cuadro() }
            avisoAbierto = true
            repeat(3) { escena.cuadro() }
            teclado = true
            repeat(3) { escena.cuadro() }
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(false to true, avisoAbierto to notas, "(aviso abierto, «Nombre y notas» abierta)")
        } finally { escena?.close() }
    }

    /** Codex r7 #2: dos avisos que salen en el mismo cuadro («¡Combo agregado!» y «Descuento»): cada Esc quita uno y la ventana se queda. */
    @Test fun `P1 dos avisos que salen juntos se van de uno en uno y la ventana de abajo se queda`() {
        var notas by mutableStateOf(true)
        var avisos by mutableStateOf(false)
        var combo by mutableStateOf(true)
        var descuento by mutableStateOf(true)
        val escena = ImageComposeScene(600, 300, Density(1f)) {
            MaterialTheme {
                if (notas) androidx.compose.ui.window.Dialog(onDismissRequest = { notas = false }) { Text("Nombre y notas: sin cebolla") }
                if (avisos && combo) VentanaDeAviso(pasajero = true, alCerrar = { combo = false }) { Text("¡Combo agregado!") }
                if (avisos && descuento) VentanaDeAviso(pasajero = true, alCerrar = { descuento = false }) { Text("Se quitó el descuento del cliente") }
            }
        }
        try {
            repeat(3) { escena.cuadro() }
            avisos = true
            repeat(3) { escena.cuadro() }
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(1 to true, listOf(combo, descuento).count { it } to notas, "(avisos que siguen, «Nombre y notas» abierta)")
            ms += 2_000
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(Triple(false, false, true), Triple(combo, descuento, notas), "(combo, descuento, «Nombre y notas»)")
        } finally { escena.close() }
    }

    /** Codex r8 #1: «Revisa el saldo de la venta» (dinero, no se va solo) y luego «Reintentando la comanda»: Esc quita sólo el de la comanda. */
    @Test fun `P1 Esc quita solo el aviso mas reciente y el del saldo se queda`() {
        var saldo by mutableStateOf(true)
        var comanda by mutableStateOf(false)
        val escena = ImageComposeScene(600, 300, Density(1f)) {
            MaterialTheme {
                if (saldo) VentanaDeAviso(pasajero = true, alCerrar = { saldo = false }) { Text("Revisa el saldo de la venta") }
                if (comanda) VentanaDeAviso(pasajero = true, alCerrar = { comanda = false }) { Text("Reintentando la comanda") }
            }
        }
        try {
            repeat(3) { escena.cuadro() }
            comanda = true
            repeat(3) { escena.cuadro() }
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(true to false, saldo to comanda, "(saldo, comanda)")
        } finally { escena.close() }
    }

    /** Codex r8 #2: con el Esc sostenido llega un aviso; la repetición ya no cierra «Descuentos». */
    @Test fun `P1 un aviso que llega con el Esc sostenido frena la repeticion`() {
        var descuentos by mutableStateOf(true)
        var motivo by mutableStateOf(true)
        var avisoAbierto by mutableStateOf(false)
        val escena = ImageComposeScene(600, 300, Density(1f)) {
            MaterialTheme {
                if (descuentos) androidx.compose.ui.window.Dialog(onDismissRequest = { descuentos = false }) { Text("Descuentos") }
                if (motivo) androidx.compose.ui.window.Dialog(onDismissRequest = { motivo = false }) { Text("Motivo del descuento") }
                if (avisoAbierto) VentanaDeAviso(pasajero = true, alCerrar = { avisoAbierto = false }) { Text("No salió la comanda de: Cocina") }
            }
        }
        try {
            repeat(3) { escena.cuadro() }
            esc(escena, KeyEvent.KEY_PRESSED)
            assertEquals(false, motivo, "el primer Esc es de «Motivo del descuento»")
            avisoAbierto = true
            repeat(3) { escena.cuadro() }
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(true to true, descuentos to avisoAbierto, "(«Descuentos» abierta, aviso abierto)")
        } finally { escena.close() }
    }

    /** Codex r9 #1: «Revisa el saldo de la venta» no se va solo y se lee antes de seguir: con él encima, Enter no aprieta «Venta nueva». */
    @Test fun `P1 el aviso que no se va solo se queda con el teclado`() {
        var ventaNueva = 0
        var saldo by mutableStateOf(false)
        val boton = FocusRequester()
        val escena = ImageComposeScene(600, 300, Density(1f)) {
            MaterialTheme {
                androidx.compose.material3.Button(onClick = { ventaNueva++ }, Modifier.focusRequester(boton)) { Text("Venta nueva") }
                // Como en AppEscritorio: el aviso cuenta su tiempo sólo mientras la ventana se ve (hz:dcc82294:D6).
                CompositionLocalProvider(LocalLifecycleOwner provides RaizDeEscritorio) {
                    if (saldo) com.avoqado.pos.designsystem.components.AvoqadoWarningToast(
                        message = "Revisa el saldo de la venta", onDismiss = { saldo = false }, durationMs = Long.MAX_VALUE,
                    )
                }
            }
        }
        val enter = { listOf(KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED).forEach { tipo ->
            escena.sendKeyEvent(teclaDeCompose(KeyEvent(origen, tipo, ms, 0, KeyEvent.VK_ENTER, '\n'))); ms += 50; escena.cuadro()
        } }
        try {
            escena.cuadro(); boton.requestFocus(); escena.cuadro()
            enter()
            assertEquals(1, ventaNueva, "sin aviso, Enter aprieta el botón (la prueba sí llega)")
            saldo = true
            repeat(3) { escena.cuadro() }
            enter()
            assertEquals(1 to true, ventaNueva to saldo, "(veces que se apretó «Venta nueva», aviso abierto)")
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(false, saldo, "Esc lo cierra")
        } finally { escena.close() }
    }

    /** Codex r6 #2: el aviso llegó con «Motivo» abierto; al cerrarse «Motivo» el foco vuelve a «Descuentos», pero el aviso sigue encima. */
    @Test fun `P1 Esc cierra el aviso que quedo encima aunque el foco volvio a una hoja de abajo`() {
        var descuentos by mutableStateOf(true)
        var motivo by mutableStateOf(false)
        var avisoAbierto by mutableStateOf(false)
        var escena: ImageComposeScene? = null
        try {
            escena = ImageComposeScene(600, 300, Density(1f)) {
                MaterialTheme {
                    if (descuentos) androidx.compose.ui.window.Dialog(onDismissRequest = { descuentos = false }) { Text("Descuentos") }
                    if (motivo) androidx.compose.ui.window.Dialog(onDismissRequest = { motivo = false }) { Text("Motivo del descuento") }
                    if (avisoAbierto) VentanaDeAviso(pasajero = true, alCerrar = { avisoAbierto = false }) { Text("No salió la comanda de: Cocina") }
                }
            }
            repeat(3) { escena.cuadro() }
            motivo = true
            repeat(3) { escena.cuadro() }
            avisoAbierto = true
            repeat(3) { escena.cuadro() }
            motivo = false                                            // «Cancelar» con Enter
            repeat(3) { escena.cuadro() }
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(false to true, avisoAbierto to descuentos, "(aviso abierto, «Descuentos» abierta)")
            ms += 2_000
            esc(escena, KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)
            assertEquals(false, descuentos, "el siguiente Esc ya es de «Descuentos»")
        } finally { escena?.close() }
    }
}
