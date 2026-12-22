package com.avoqado.pos.transactions.presentation

import org.junit.Assert.assertEquals
import org.junit.Test

class TextoDelReabastoTest {
    @Test
    fun `lo vendido por peso dice sus kilos y lo demas su cantidad`() {
        assertEquals("Regresan 0.400 kg", textoDelReabasto(kilos = 0.4, piezas = 1))
        assertEquals("Cantidad seleccionada: 3", textoDelReabasto(kilos = null, piezas = 3))
    }
}
