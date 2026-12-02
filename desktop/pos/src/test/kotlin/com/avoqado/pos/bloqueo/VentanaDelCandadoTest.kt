package com.avoqado.pos.bloqueo

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b), Codex bloqueo r1 #8: la ventana del candado de WINDOWS es «siempre encima»; si la caja
 * está minimizada cuando vence el reloj, el candado NO aparece encima del programa que la cajera usa. Las pruebas corren sin pantalla
 * (headless), así que se fija en el código, como `FuenteDelCandadoTest` de ANDROID: la ventana nace con la visibilidad de la caja.
 */
class VentanaDelCandadoTest {
    private val fuente = File("src/main/kotlin/com/avoqado/pos/bloqueo/VentanaDelCandado.kt").readText()

    @Test fun `la ventana del candado nace oculta si la caja esta minimizada`() {
        val argumentos = fuente.substringAfter("    Window(").substringBefore(") {")
        assertTrue("visible =" in argumentos, "La ventana del candado se crea con la visibilidad de la caja, no siempre visible")
        assertTrue("ICONIFIED" in fuente.substringBefore("    Window("), "La visibilidad inicial se lee de la caja ANTES de crear la ventana")
    }
}
