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

    /** hz:f240839f:D11: lo que se toca o teclea en otra ventana no llega a la del POS, y la caja se bloqueaba con la cajera usándola. */
    @Test fun `usar una ventana cuenta como usar la caja o detiene el reloj del bloqueo`() {
        val sinContar = fuentes.map { it.name to it.readText() }
            .filter { (_, t) -> llamadas("Dialog|AlertDialog|DatePickerDialog|ModalBottomSheet").containsMatchIn(t) }
            .filterNot { (_, t) -> listOf("cuentaComoUso(", "BarreraDeAtajos(", "HojaConAtajo(", "PaymentOverlayState.setPaying(true)").any { it in t } }
        // LectorHidDeLaVentana: la barrera la pone cada aviso que lo usa. MoreMenuScreen: su hoja ya no la abre nadie. ReportsScreen: el
        // calendario de Android.
        assertEquals(setOf("LectorHidDeLaVentana.kt", "MoreMenuScreen.kt", "ReportsScreen.kt"), sinContar.map { it.first }.toSet())
        // Las letras del teclado de la pantalla van aparte: las oye la raíz del POS para todas sus ventanas.
        assertEquals(1, llamadas("OirElTecladoDePantalla").findAll(fuentes.single { it.name == "AvoqadoNavGraph.kt" }.readText()).count())
    }

    /** Renglones completos: con la llamada en un comentario, o una de las cuatro quitada, esto truena (Codex r2 del código, #4). */
    @Test fun `la pantalla principal y las cuatro ventanas de Material conservan el filtro`() {
        fun renglones(archivo: String) = fuentes.single { it.name == archivo }.readText()
            .replace(Regex("""(?s)/\*.*?\*/"""), "").lines().map { it.trim() }.filterNot { it.startsWith("//") }
        assertEquals(1, renglones("MainActivity.kt").count { it == "if (lectorHid.procesar(event) || enterParaUnBoton(event, currentFocus)) return true" })
        val deMaterial = renglones("VentanasDeMaterial.kt")
        assertEquals(2, deMaterial.count { it == "confirmButton = { SinDisparosDeLaPistola(); confirmButton() }," })
        assertEquals(2, deMaterial.count { it.startsWith(") =") && ".sinTeclasDeClic(!LocalEsEscritorio.current), content = content)" in it })
    }
}
