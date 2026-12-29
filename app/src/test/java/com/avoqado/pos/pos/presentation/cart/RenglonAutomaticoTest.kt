package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:3d4be3d8:D3: las palabras del descuento automático en la caja. */
class RenglonAutomaticoTest {

    private fun automatico(nombre: String = "Hora feliz", porcentaje: Double = 20.0) =
        AutomaticoDelRenglon("regla-$nombre", nombre, porcentaje, "firma", "2026-12-29T00:30:00Z")

    @Test
    fun `el nombre lleva su porcentaje sin decimales de sobra y sin repetirlo`() {
        listOf(
            automatico() to "Hora feliz (20 %)",
            automatico(porcentaje = 12.5) to "Hora feliz (12.5 %)",
            automatico(porcentaje = 100.0) to "Hora feliz (100 %)",
            automatico("20% café") to "20% café",
            automatico("Café al 20 %") to "Café al 20 %",
            automatico("12,5% café", 12.5) to "12,5% café",
            // Otro número no es su porcentaje: hay que decirlo.
            automatico("120% café") to "120% café (20 %)",
            automatico("2.20% café") to "2.20% café (20 %)",
            automatico("Combo 20") to "Combo 20 (20 %)",
        ).forEach { (regla, leido) -> assertEquals(leido, regla.etiqueta) }
    }
}
