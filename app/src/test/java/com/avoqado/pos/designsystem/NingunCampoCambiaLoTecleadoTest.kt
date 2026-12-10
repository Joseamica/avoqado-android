package com.avoqado.pos.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Un campo que pasa lo tecleado por `uppercase()`/`lowercase()` dentro de `onValueChange` se come letras: el teclado compone la
 * palabra y el texto que recibe de vuelta ya no es el suyo (visto en la D3, hz:9520ac8a:D2). Las mayúsculas las pone el teclado
 * (`KeyboardCapitalization.Characters`, sin autocorrector) y el dato se convierte al enviarlo.
 */
class NingunCampoCambiaLoTecleadoTest {
    // ponytail: sólo ve la transformación escrita dentro de la lambda; la hecha en el ViewModel se le escapa.
    private val cambiaLoTecleado = Regex("""onValueChange\s*=\s*\{[^}]*(upper|lower)case\(""")

    @Test fun `ningun campo cambia mayusculas o minusculas mientras se teclea`() {
        val culpables = File("src/main/java").walk()
            .filter { it.extension == "kt" && cambiaLoTecleado.containsMatchIn(it.readText().replace(Regex("//.*"), "")) }
            .map { it.name }
            .sorted()
            .toList()

        assertEquals(emptyList<String>(), culpables)
    }
}
