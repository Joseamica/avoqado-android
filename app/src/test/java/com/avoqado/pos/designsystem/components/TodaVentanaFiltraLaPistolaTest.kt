package com.avoqado.pos.designsystem.components

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:f28a005c:D9: cada `Dialog`, `AlertDialog` u hoja es otra ventana y sus teclas no pasan por `MainActivity`. La que nace sin el filtro
 * deja que un disparo de la pistola apriete su botón, y nadie lo nota hasta que cobra solo.
 */
class TodaVentanaFiltraLaPistolaTest {
    private val fuentes = File("src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()
    private fun llamadas(nombre: String) = Regex("""(?<![A-Za-z])($nombre)\(""")

    @Test fun `los avisos, calendarios y menus usan los de la casa`() {
        val sueltos = fuentes.filter { it.name != "VentanasDeMaterial.kt" }.filter { f ->
            f.readLines().any { llamadas("(Basic)?AlertDialog|(Exposed)?DropdownMenu|DatePickerDialog|TimePickerDialog|Popup").containsMatchIn(it) }
        }
        // ReportsScreen abre el calendario de Android (no el de Material): sólo elige las fechas de un reporte.
        assertEquals("usa los de VentanasDeMaterial.kt", listOf("ReportsScreen.kt"), sueltos.map { it.name })
    }

    @Test fun `quien abre su propia ventana pone el filtro`() {
        val sinFiltro = fuentes.map { it.name to it.readText() }
            .filter { (_, t) -> listOf("Dialog", "ModalBottomSheet").any { llamadas(it).containsMatchIn(t) } }
            .filterNot { (_, t) -> "ImmersiveWindow()" in t || "SinDisparosDeLaPistola()" in t }
        assertEquals(emptyList<String>(), sinFiltro.map { it.first })
    }

    @Test fun `la pantalla principal usa la misma regla`() =
        assertEquals(1, fuentes.single { it.name == "MainActivity.kt" }.readLines().count { "enterParaUnBoton(event, currentFocus)" in it })
}
