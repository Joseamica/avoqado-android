package com.avoqado.pos.pos.presentation.product

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** D20 (WINDOWS 2.25.57, 22-nov): la nota del artículo es de una línea y sus notas rápidas se prenden y se apagan. */
class NotaDelArticuloTest {

    @Test
    fun `P2 una nota rapida que ya esta se quita, no se repite`() {
        assertEquals("", notaConNotaRapida("Sin cebolla", "Sin cebolla", 200))
        assertEquals("Sin hielo", notaConNotaRapida("Sin cebolla, Sin hielo", "Sin cebolla", 200))
        assertEquals("bien cocida, Sin hielo", notaConNotaRapida("bien cocida, sin cebolla, Sin hielo", "Sin cebolla", 200))
        // Lo que la persona escribió con otras palabras no cuenta como la nota rápida: se agrega.
        assertEquals("sin cebolla morada, Sin cebolla", notaConNotaRapida("sin cebolla morada", "Sin cebolla", 200))
    }

    @Test
    fun `P2 Enter no mete un salto y el cursor se queda donde iba`() {
        // «ab|» + Enter = «ab\n|»: queda «ab|».
        assertEquals(TextFieldValue("ab", TextRange(2)), sinSaltos(TextFieldValue("ab\n", TextRange(3))))
        // Pegado en medio: «a\r\nb|c» → «ab|c».
        assertEquals(TextFieldValue("abc", TextRange(2)), sinSaltos(TextFieldValue("a\r\nbc", TextRange(4))))
        // Sin saltos pasa el mismo valor (con la composición del teclado en pantalla).
        val sinCambio = TextFieldValue("hola", TextRange(4), composition = TextRange(0, 4))
        assertSame(sinCambio, sinSaltos(sinCambio))
    }

    // MARK: - hz:0dc01bdd:D3 · «Para llevar» en un solo producto

    /** Un toque en la pastilla: lo que ofrece y cómo queda la nota. */
    private fun tocar(nota: String, tipo: String = "DINE_IN"): String? = notaConEntrega(nota, notaDeEntrega(nota, tipo)!!, MAX_DE_LA_NOTA)

    @Test
    fun `D3 ofrece Para llevar en una cuenta del local, o la nota que el producto ya trae`() {
        assertEquals("Para llevar", notaDeEntrega(null, "DINE_IN"))
        listOf("TAKEOUT", "DELIVERY", "PICKUP").forEach { assertEquals(it, null, notaDeEntrega("", it)) } // «En el local» en cada renglón contradecía a la cuenta
        assertEquals("Para llevar", notaDeEntrega("Sin cebolla, Para llevar", "TAKEOUT"))
        assertEquals("En el local", notaDeEntrega("en el local", "DINE_IN"))
    }

    @Test
    fun `D3 un toque la pone y otro la quita, sin tocar lo que ya decia`() {
        assertEquals("Para llevar", tocar(""))
        assertEquals("", tocar("Para llevar"))
        assertEquals("Sin cebolla, Para llevar", tocar("Sin cebolla"))
        assertEquals("Sin cebolla", tocar("Sin cebolla, Para llevar"))
        assertEquals("Sin cebolla, Sin hielo", tocar("Sin cebolla, Para llevar, Sin hielo"))
        assertEquals("Sin hielo", tocar("para llevar, Sin hielo"))
    }

    /** Codex r1 #9: las notas rápidas rehacen las comas; ésta no puede cambiar un peso que la cocina va a leer. */
    @Test
    fun `D3 una coma del mesero se queda igual de ida y de vuelta`() {
        assertEquals("1,5 kg, Para llevar", tocar("1,5 kg"))
        assertEquals("1,5 kg", tocar("1,5 kg, Para llevar"))
        assertEquals("1,5 kg,sin sal", tocar("1,5 kg,sin sal, Para llevar"))
    }

    /** Codex r1 #9: con 195 letras, `notaConNotaRapida` dejaba «…, Par» y la cocina no leía nada. */
    @Test
    fun `D3 si no cabe completa no se pone a medias`() {
        val larga = "x".repeat(195)
        assertNull(tocar(larga))
        assertEquals("x".repeat(187) + ", Para llevar", tocar("x".repeat(187))) // justo 200
        assertNull(tocar("x".repeat(188)))
        assertEquals("quitarla siempre cabe", "x".repeat(187), tocar("x".repeat(187) + ", Para llevar"))
    }

    @Test
    fun `D3 Para llevar y En el local nunca van juntas`() {
        assertEquals("Sin sal, Para llevar", notaConEntrega("En el local, Sin sal", "Para llevar", MAX_DE_LA_NOTA))
        assertEquals("Sin sal, En el local", notaConEntrega("Sin sal, Para llevar", "En el local", MAX_DE_LA_NOTA))
        assertEquals("quita las dos si una nota vieja las traía", "Sin sal", notaConEntrega("Para llevar, En el local, Sin sal", "Para llevar", MAX_DE_LA_NOTA))
    }
}
