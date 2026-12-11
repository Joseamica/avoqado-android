package com.avoqado.lector4500

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Cuál de los lectores conectados se abre, sin USB de verdad (hz:45c542ef:D1). */
class ElegirRutaTest {
    @Test fun `con dos lectores y una ruta abre ese`() {
        assertEquals("1-4", TransporteUsb.elegirRuta(listOf("1-2", "1-4"), "1-4"))
    }

    @Test fun `con dos y sin ruta dice SinLector`() {
        assertFailsWith<SinLector> { TransporteUsb.elegirRuta(listOf("1-2", "1-4"), null) }
    }

    @Test fun `con uno solo y sin ruta abre ese`() {
        assertEquals("1-2", TransporteUsb.elegirRuta(listOf("1-2"), null))
    }

    @Test fun `una ruta que ya no está dice SinLector`() {
        assertFailsWith<SinLector> { TransporteUsb.elegirRuta(listOf("1-2"), "1-4") }
    }

    @Test fun `sin ningún lector dice SinLector`() {
        assertFailsWith<SinLector> { TransporteUsb.elegirRuta(emptyList(), null) }
    }
}
