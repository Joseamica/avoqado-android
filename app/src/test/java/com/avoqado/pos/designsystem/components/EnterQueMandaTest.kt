package com.avoqado.pos.designsystem.components

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:66afeac5:D4: en «Cambio», Enter del teclado físico mandaba al BAJAR (la acción «Listo» del campo) y el escáner se
 * quitaba; el SOLTAR caía en la X de la pantalla y la cerraba. Las dos mitades se tragan y se manda sólo al soltar.
 */
class EnterQueMandaTest {
    @Test fun `Enter al bajar se traga sin mandar`() {
        assertEquals(TeclaDeMandar.TRAGAR, teclaDeMandar(Key.Enter, KeyEventType.KeyDown))
        assertEquals(TeclaDeMandar.TRAGAR, teclaDeMandar(Key.NumPadEnter, KeyEventType.KeyDown))
        assertEquals(TeclaDeMandar.TRAGAR, teclaDeMandar(Key.Tab, KeyEventType.KeyDown))
    }

    @Test fun `Enter al soltar manda`() {
        assertEquals(TeclaDeMandar.MANDAR, teclaDeMandar(Key.Enter, KeyEventType.KeyUp))
        assertEquals(TeclaDeMandar.MANDAR, teclaDeMandar(Key.NumPadEnter, KeyEventType.KeyUp))
        assertEquals(TeclaDeMandar.MANDAR, teclaDeMandar(Key.Tab, KeyEventType.KeyUp))
    }

    @Test fun `las demas teclas siguen al campo`() {
        assertEquals(TeclaDeMandar.PASAR, teclaDeMandar(Key.A, KeyEventType.KeyDown))
        assertEquals(TeclaDeMandar.PASAR, teclaDeMandar(Key.Backspace, KeyEventType.KeyUp))
    }
}
