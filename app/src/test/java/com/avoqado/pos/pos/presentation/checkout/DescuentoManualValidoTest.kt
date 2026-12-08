package com.avoqado.pos.pos.presentation.checkout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Codex D21 r4 #2: el formulario «Descuento manual» (Cobrar y Mesas) aceptaba 1000 %: el GERENTE ponía su PIN bien y el teclado se
 * quedaba en «Formato de operación inválido», porque la llave del PIN no admite ese valor (y Mesas lo rechaza con «El porcentaje no
 * puede ser mayor a 100»). Se dice en el formulario, antes de pedir el PIN.
 */
class DescuentoManualValidoTest {

    @Test
    fun `P1 un porcentaje mayor a 100 se dice en el formulario`() {
        assertEquals("El porcentaje no puede ser mayor a 100", errorDelDescuentoManual("1000", esPorcentaje = true))
        assertEquals("El porcentaje no puede ser mayor a 100", errorDelDescuentoManual("100.01", esPorcentaje = true))
        assertNull(errorDelDescuentoManual("100", esPorcentaje = true))
        assertNull(errorDelDescuentoManual("12.5", esPorcentaje = true))
    }

    @Test
    fun `P1 un monto arriba del tope del teclado se dice en el formulario`() {
        // Codex D21 r7: el SERVIDOR guarda el valor en Decimal(10,4): $1,000,000.00 ya no cabe (truena con un error suelto).
        assertEquals("El monto no puede ser mayor a $999,999.99", errorDelDescuentoManual("1000000", esPorcentaje = false))
        assertEquals("El monto no puede ser mayor a $999,999.99", errorDelDescuentoManual("999999.995", esPorcentaje = false))
        assertEquals("El monto no puede ser mayor a $999,999.99", errorDelDescuentoManual("99999999999999", esPorcentaje = false))
        assertNull(errorDelDescuentoManual("999999.99", esPorcentaje = false))
        assertNull(errorDelDescuentoManual("15", esPorcentaje = false))
        // 1000 como MONTO es válido ($1,000).
        assertNull(errorDelDescuentoManual("1000", esPorcentaje = false))
    }

    @Test
    fun `P2 vacio, letras o cero no muestran error (el boton simplemente no aplica, como antes)`() {
        assertNull(errorDelDescuentoManual("", esPorcentaje = true))
        assertNull(errorDelDescuentoManual("abc", esPorcentaje = false))
        assertNull(errorDelDescuentoManual("0", esPorcentaje = true))
    }

    @Test
    fun `P1 Codex r5 4 pegado con espacios se revisa igual que lo que se aplica`() {
        assertEquals("El porcentaje no puede ser mayor a 100", errorDelDescuentoManual(" 1000 ", esPorcentaje = true))
        assertNull(valorDelDescuentoManual(" 1000 ", esPorcentaje = true))
        assertEquals(12.5, valorDelDescuentoManual(" 12.5 ", esPorcentaje = true)!!, 0.0)
        assertEquals(150.0, valorDelDescuentoManual("150", esPorcentaje = false)!!, 0.0)
    }

    @Test
    fun `P1 lo que no es un numero normal no se aplica (Infinity, NaN, 10f, hex)`() {
        listOf("Infinity", "NaN", "10f", "0x10", "", "abc", "0", "-5").forEach {
            assertNull(it, valorDelDescuentoManual(it, esPorcentaje = true))
            assertNull(it, valorDelDescuentoManual(it, esPorcentaje = false))
        }
    }

    @Test
    fun `P1 Codex r8 1 la notacion cientifica pegada de una hoja no se aplica ni se revisa`() {
        listOf("1.25E+1", "1e2", "1E2", "+5", "1,5").forEach {
            assertNull(it, valorDelDescuentoManual(it, esPorcentaje = true))
            assertNull(it, valorDelDescuentoManual(it, esPorcentaje = false))
            assertNull(it, errorDelDescuentoManual(it, esPorcentaje = true))
        }
        assertEquals(0.5, valorDelDescuentoManual(".5", esPorcentaje = true)!!, 0.0)
        assertEquals(10.0, valorDelDescuentoManual("10.", esPorcentaje = false)!!, 0.0)
    }

    /** Las pruebas corren en la JVM, como WINDOWS: ahí `\d` sólo es 0-9 y ANDROID acepta cualquier dígito. Las dos leen igual. */
    @Test
    fun `P1 Codex r9 1 los digitos de ancho completo se leen igual en WINDOWS que en ANDROID`() {
        assertEquals(15.0, valorDelDescuentoManual("１５", esPorcentaje = true)!!, 0.0)
        assertEquals(12.5, valorDelDescuentoManual("１２.５", esPorcentaje = false)!!, 0.0)
        assertEquals("El porcentaje no puede ser mayor a 100", errorDelDescuentoManual("１５０", esPorcentaje = true))
    }
}
