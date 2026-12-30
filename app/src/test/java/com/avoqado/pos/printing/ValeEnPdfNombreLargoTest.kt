package com.avoqado.pos.printing

import android.graphics.Paint
import com.avoqado.pos.printing.data.AreaTicketPdfGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** PDF del vale: ningún renglón del nombre se sale de su columna (después va el importe). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // letras de verdad: sin esto cada carácter mide 1
@Config(sdk = [34], application = android.app.Application::class)
class ValeEnPdfNombreLargoTest {
    private val paint = Paint().apply { textSize = 9f }
    private val ancho = 112f

    private fun lineas(texto: String, ancho: Float = this.ancho) = AreaTicketPdfGenerator().wrapText(texto, paint, ancho)

    @Test
    fun `una referencia larga sin espacios se parte y no pierde ni un caracter`() {
        val nombre = "REF-2025/QUESO-OAXACA-ARTESANAL-PIEZA-GRANDE-EMPACADA-AL-VACIO"

        val lineas = lineas(nombre)

        assertTrue(lineas.toString(), lineas.size > 1 && lineas.all { paint.measureText(it) <= ancho })
        assertEquals(nombre, lineas.joinToString(""))
    }

    @Test
    fun `la palabra larga en medio tambien se parte y lo demas sigue por palabras`() {
        val lineas = lineas("Queso REF-2025/OAXACA-ARTESANAL-PIEZA-GRANDE al vacío")

        assertTrue(lineas.toString(), lineas.all { paint.measureText(it) <= ancho })
        assertEquals("Queso", lineas.first())
        assertEquals("QuesoREF-2025/OAXACA-ARTESANAL-PIEZA-GRANDEalvacío", lineas.joinToString("").replace(" ", ""))
    }

    @Test
    fun `un nombre normal sale igual que siempre`() {
        assertEquals(listOf("QA Crema"), lineas("QA Crema"))
        assertEquals(
            "Queso Oaxaca artesanal de la casa en pieza grande",
            lineas("Queso Oaxaca artesanal de la casa en pieza grande").joinToString(" "),
        )
    }

    @Test
    fun `una columna mas angosta que una letra no se queda dando vueltas`() {
        assertEquals("ABC", lineas("ABC", ancho = 0.5f).joinToString(""))
    }
}
