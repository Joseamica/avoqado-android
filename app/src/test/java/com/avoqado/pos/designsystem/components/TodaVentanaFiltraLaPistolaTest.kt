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
    private fun llamadas(nombre: String) = Regex("""(?<![A-Za-z]|fun )($nombre)\s*[({]""")
    private fun File.sinComentarios() = readText().replace(Regex("""(?s)/\*.*?\*/"""), "").lines().joinToString("\n") { it.substringBefore("//") }

    @Test fun `los avisos, calendarios y menus usan los de la casa`() {
        val sueltos = fuentes.filter { it.name != "VentanasDeMaterial.kt" }.filter { f ->
            f.readLines().any { llamadas("(Basic)?AlertDialog|(Exposed)?DropdownMenu|DatePickerDialog|TimePickerDialog|Popup").containsMatchIn(it) }
        }
        assertEquals("usa los de VentanasDeMaterial.kt", emptyList<String>(), sueltos.map { it.name })
    }

    @Test fun `quien abre su propia ventana pone el filtro`() {
        val sinFiltro = fuentes.map { it.name to it.sinComentarios() }
            .filter { (_, t) -> listOf("Dialog", "ModalBottomSheet").any { llamadas(it).containsMatchIn(t) } }
            .filterNot { (_, t) -> "ImmersiveWindow()" in t || "SinDisparosDeLaPistola()" in t }
        assertEquals(emptyList<String>(), sinFiltro.map { it.first })
    }

    /**
     * hz:f240839f:D11: lo que se toca o teclea en otra ventana no llega a la del POS, y la caja se bloqueaba con la cajera usándola. Se cuenta
     * ventana por ventana, también las de `desktop/` (Codex r3 #5: una marca en el archivo tapaba a todas las demás). Si esto truena, a tu
     * ventana le falta `Modifier.cuentaComoUso()`, o `BarreraDeAtajos()` si con ella abierta la caja no debe bloquearse.
     */
    @Test fun `usar una ventana cuenta como usar la caja o detiene el reloj del bloqueo`() {
        val ventana = llamadas("Dialog|(Basic)?AlertDialog|DatePickerDialog|TimePickerDialog|ModalBottomSheet|(Exposed)?DropdownMenu|Popup|VentanaDeAviso|ComponentDialog|DialogWindow|show(Message|Confirm|Input|Option)Dialog")
        val marca = Regex("""cuentaComoUso\(\)|BarreraDeAtajos\(\)|HojaConAtajo\(|PaymentOverlayState\.setPaying\(true\)""")
        val disparejas = (fuentes + File("../desktop").walkTopDown().filter { it.extension == "kt" && "/src/main/" in it.invariantSeparatorsPath })
            .map { it to it.sinComentarios() }
            .map { (f, t) -> Triple(f, ventana.findAll(t).count(), marca.findAll(t).count()) }
            .filter { (_, ventanas, marcas) -> ventanas > 0 && ventanas != marcas }
            .map { (f, ventanas, marcas) -> "${if ("/desktop/" in f.invariantSeparatorsPath) "WINDOWS " else ""}${f.name}: $ventanas/$marcas" }
        assertEquals(
            setOf(
                "MoreMenuScreen.kt: 1/0", // su hoja ya no la abre nadie
                "CheckoutScreen.kt: 2/5", // el cobro ya detiene el reloj; las de más son de hojas que viven en otro archivo
                "AvoqadoNavGraph.kt: 1/0", // el resultado de una tarjeta de regalo: la barrera la pone su hoja
                "LectorHidDeLaVentana.kt: 2/0", "WINDOWS LectorHidDeLaVentana.kt: 2/0", // la marca la pone cada aviso que lo usa
                "VisorDeFoto.kt: 1/0", "WINDOWS VisorDeFoto.kt: 1/0", // la foto de un anuncio, que ya detiene el reloj
                "VentanaDelCandado.kt: 1/0", "WINDOWS VentanaDelCandado.kt: 3/0", // la del PIN: la caja ya está bloqueada
                "WINDOWS Escritorio.kt: 1/0", // «No disponible en Windows todavía»: aviso de Windows (huecos-extremadamente-raros.md)
                "WINDOWS Main.kt: 1/0", // la app falló y se está cerrando
            ),
            disparejas.toSet(),
        )
        // Las letras del teclado de la pantalla van aparte: las oye la raíz del POS, que también reparte el candado a todas sus ventanas.
        val raiz = fuentes.single { it.name == "AvoqadoNavGraph.kt" }.sinComentarios()
        assertEquals(listOf(1, 1), listOf("OirElTecladoDePantalla(candado)", "LocalCandado provides candado").map { raiz.split(it).size - 1 })
        // La de WINDOWS envuelve también su teclado táctil, que no pasa por la de arriba (Codex r4).
        val raizDeWindows = File("../desktop/pos/src/main/kotlin/com/avoqado/pos/escritorio/AppEscritorio.kt").sinComentarios()
        assertEquals(1, raizDeWindows.split("LocalCandado provides candado").size - 1)
    }

    /** Renglones completos: con la llamada en un comentario, o una de las cuatro quitada, esto truena (Codex r2 del código, #4). */
    @Test fun `la pantalla principal y las cuatro ventanas de Material conservan el filtro`() {
        fun renglones(archivo: String) = fuentes.single { it.name == archivo }.sinComentarios().lines().map { it.trim() }
        assertEquals(1, renglones("MainActivity.kt").count { it == "if (lectorHid.procesar(event) || enterParaUnBoton(event, currentFocus)) return true" })
        val deMaterial = renglones("VentanasDeMaterial.kt")
        assertEquals(2, deMaterial.count { it == "confirmButton = { SinDisparosDeLaPistola(); confirmButton() }," })
        assertEquals(2, deMaterial.count { it.startsWith(") =") && ".sinTeclasDeClic(!LocalEsEscritorio.current), content = content)" in it })
    }
}
