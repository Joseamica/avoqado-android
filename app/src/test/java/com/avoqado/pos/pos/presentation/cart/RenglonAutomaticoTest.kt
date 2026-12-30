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
        ).forEach { (regla, leido) -> assertEquals(leido, regla.etiqueta(porKilo = false)) }
        assertEquals("un % se lee igual por peso", "Hora feliz (20 %)", automatico().etiqueta(porKilo = true))
    }

    /** hz:2eb4740a:D14 */
    @Test
    fun `un monto dice si es por pieza o por kilo, sin centavos de sobra y sin repetirlo`() {
        fun leido(nombre: String, montoCents: Int, porKilo: Boolean = false) =
            AutomaticoDelRenglon("regla", nombre, firma = "firma", agregadoEn = "2026-12-29T00:30:00Z", montoCents = montoCents).etiqueta(porKilo)

        assertEquals("Cafés ($10 c/u)", leido("Cafés", 1_000))
        assertEquals("Cremas ($10/kg)", leido("Cremas", 1_000, porKilo = true))
        assertEquals("Cafés ($10.50 c/u)", leido("Cafés", 1_050))
        assertEquals("Cafés ($1,500 c/u)", leido("Cafés", 150_000))
        assertEquals("Cafés ($1,500.50 c/u)", leido("Cafés", 150_050))
        assertEquals("Cafés ($1,500/kg)", leido("Cafés", 150_000, porKilo = true))

        listOf(
            "$10 menos en cafés" to 1_000, "Cafés a $10.00 menos" to 1_000, "Menos $10, sólo hoy" to 1_000, "$10.50 menos" to 1_050,
            "$1,500 menos" to 150_000, "$1500 menos" to 150_000, "$1,500.50 menos" to 150_050,
        ).forEach { (nombre, monto) -> assertEquals(nombre, leido(nombre, monto)) }

        // Otro importe no es el suyo: hay que decirlo.
        listOf("$100 en cafés", "$10.50 en cafés", "$10,000 en cafés", "Mesa 10", "10% en cafés")
            .forEach { assertEquals("$it ($10 c/u)", leido(it, 1_000)) }
    }
}
