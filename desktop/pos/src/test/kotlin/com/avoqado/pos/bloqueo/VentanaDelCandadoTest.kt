package com.avoqado.pos.bloqueo

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b): la ventana del candado de WINDOWS. Las pruebas corren sin pantalla (headless), así que se
 * fija en el código, como `FuenteDelCandadoTest` de ANDROID; el comportamiento se midió en WINDOWS.
 */
class VentanaDelCandadoTest {
    private val codigo = File("src/main/kotlin/com/avoqado/pos/bloqueo/VentanaDelCandado.kt").readLines()
        .filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") }.joinToString("\n")

    // hz:f240839f:D3: como ventana suelta, Win+M y un clic en la barra regresaban sólo la caja, con la venta a la vista y el ratón sirviendo sin PIN.
    // Hija de la caja, WINDOWS la minimiza y la regresa con ella.
    @Test fun `el candado es hijo de la caja`() {
        assertTrue("ComposeDialog(caja)" in codigo, "la dueña del candado es la caja: no se minimiza solo")
    }

    // Codex bloqueo r1 #8: con la caja minimizada cuando vence el reloj, el candado no aparece encima del programa que la cajera usa.
    // Y ya abierto nadie lo vuelve a esconder a mano: Compose suelta el foco del PIN y al regresar no escribe (medido en WINDOWS).
    @Test fun `el candado nace oculto si la caja esta minimizada y ya abierto nadie lo esconde`() {
        assertTrue("visible by remember(caja) { mutableStateOf(caja.extendedState and Frame.ICONIFIED == 0) }" in codigo)
        assertEquals(listOf("visible", "true"), Regex("""\bvisible = (\w+)""").findAll(codigo).map { it.groupValues[1] }.toList())
    }

    // hz:f240839f:D3 (auditoría r1): cada renglón sostiene un caso y ninguno truena si falta.
    @Test fun `el candado siempre cubre la caja`() {
        assertTrue("caja.addComponentListener(alMover)" in codigo, "sigue a la caja al moverla o maximizarla")
        assertTrue("seguir()" in codigo.substringAfter("windowGainedFocus(").substringBefore("candado.toFront()"), "si se lo llevaron al otro monitor, un clic en la caja lo regresa")
        assertTrue("    CubiertaDeLaCaja()\n" in codigo, "lo que asome no enseña la venta ni recibe el ratón: ver CubiertaDeLaCajaEnLaEscenaTest")
        assertTrue("caja.addWindowStateListener(alRegresar)" in codigo, "una caja que se tapó minimizada regresa con el candado")
        assertTrue("caja.addWindowFocusListener(alEnfocar)" in codigo, "al volver a la caja, el PIN se teclea sin un clic")
        assertTrue("isResizable = false" in codigo, "Compose dejaría arrastrar sus bordes y encogerlo")
    }

    // hz:f240839f:D4: con la cajera escribiendo en otro programa, el candado salía encima y lo que tecleaba caía en el PIN.
    @Test fun `el candado no se pone encima del programa que la cajera usa ni le quita el teclado`() {
        assertFalse("alwaysOnTop" in codigo || "isAlwaysOnTop" in codigo, "sólo tapa la caja")
        assertTrue("isAutoRequestFocus = VentanaActiva.activa.value" in codigo, "pide el teclado sólo si la caja es el programa en uso")
        val alAbrir = codigo.substringAfter("VentanaDelCandadoAbierta.actual = candado").substringBefore("onDispose")
        assertFalse("toFront" in alAbrir, "pasar al frente al abrir levantaría la caja sobre el otro programa")
        val alEnfocar = codigo.substringAfter("windowGainedFocus(").substringBefore("candado.toFront()")
        assertTrue("isAutoRequestFocus = true" in alEnfocar, "al volver a la caja sí toma el teclado")
        assertTrue("ICONIFIED" in alEnfocar, "minimizar la caja no le quita el teclado al otro programa")
    }
}
