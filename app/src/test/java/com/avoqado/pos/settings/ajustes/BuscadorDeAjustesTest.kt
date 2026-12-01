package com.avoqado.pos.settings.ajustes

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private fun entrada(
    id: String,
    titulo: String,
    seccion: SeccionDeAjustes = SeccionDeAjustes.HARDWARE,
    palabras: List<String> = emptyList(),
) = EntradaDeAjuste(
    id = id, seccion = seccion, titulo = titulo, descripcion = "",
    icono = Icons.Filled.Info, destino = DestinoDeAjuste.Panel("https://x"), palabras = palabras,
)

class BuscadorDeAjustesTest {

    private val imp = entrada("impresoras", "Impresoras y cajón", palabras = listOf("impresora", "comanda"))

    @Test
    fun `encuentra sin acentos ni mayusculas`() {
        assertEquals(1, buscar(listOf(imp), "CAJON").size)
        assertEquals(1, buscar(listOf(imp), "cajón").size)
    }

    @Test
    fun `encuentra por palabra clave y por seccion`() {
        assertEquals(1, buscar(listOf(imp), "comanda").size)
        assertEquals(1, buscar(listOf(imp), "hardware").size)
    }

    @Test
    fun `vacio o en blanco no devuelve nada`() {
        assertTrue(buscar(listOf(imp), "   ").isEmpty())
        assertTrue(buscar(listOf(imp), "").isEmpty())
    }

    @Test
    fun `sin coincidencias devuelve vacio`() {
        assertTrue(buscar(listOf(imp), "xyz").isEmpty())
    }

    @Test
    fun `varias palabras encuentran si cada una esta en algun texto, en cualquier orden`() {
        assertEquals(1, buscar(listOf(imp), "cajon impresora").size)
        assertEquals(1, buscar(listOf(imp), "impresora  cajón").size)
        assertEquals(1, buscar(listOf(imp), "comanda hardware").size)
    }

    @Test
    fun `una palabra que no esta en ningun texto deja vacio`() {
        assertTrue(buscar(listOf(imp), "cajon xyz").isEmpty())
    }

    @Test
    fun `conserva el orden del catalogo`() {
        val a = entrada("a", "Cajón de efectivo")
        val b = entrada("b", "Zeta")
        val c = entrada("c", "Abrir cajón")
        assertEquals(listOf(a, c), buscar(listOf(a, b, c), "cajon"))
    }

    @Test
    fun `normalizar quita acentos y pasa a minusculas`() {
        assertEquals("canon de impresion", normalizar("Cañón de Impresión"))
        assertEquals("cajon", normalizar("CAJÓN"))
    }
}
