package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.OpenCheckSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class EtiquetaDeMesaTest {
    @Test
    fun `un numero o un codigo lleva Mesa`() {
        assertEquals("Mesa 5", etiquetaDeMesa("5"))
        assertEquals("Mesa A1", etiquetaDeMesa("A1"))
        assertEquals("Mesa 12B", etiquetaDeMesa(" 12B "))
    }

    @Test
    fun `un nombre propio va tal cual (D4)`() {
        assertEquals("Bar 1", etiquetaDeMesa("Bar 1"))
        assertEquals("Terraza 3", etiquetaDeMesa("Terraza 3"))
        assertEquals("Mesada 2", etiquetaDeMesa("Mesada 2"))
    }

    @Test
    fun `nunca Mesa Mesa 1`() {
        assertEquals("Mesa 1", etiquetaDeMesa("Mesa 1"))
        assertEquals("Mesa 3", etiquetaDeMesa("mesa-3"))
        assertEquals("Mesa 2", etiquetaDeMesa("Table 2"))
        assertEquals("Mesa", etiquetaDeMesa("Mesa"))
    }

    /** hz:14c40593:D4 */
    @Test
    fun `la primera cuenta es la mesa y las separadas llevan su lugar`() {
        val cuentas = listOf("o1", "o2", "k3").map { OpenCheckSummary(id = it) }
        fun nombre(cuentas: List<OpenCheckSummary>, vararg ids: String) = etiquetaDeCuenta("Mesa 4", cuentas, ids.toSet())
        assertEquals("una sola", "Mesa 4", nombre(cuentas.take(1), "o1"))
        assertEquals("la primera de dos", "Mesa 4", nombre(cuentas.take(2), "o1"))
        assertEquals("Mesa 4 - 2", nombre(cuentas.take(2), "o2"))
        assertEquals("la tercera acaba de subir y el plano todavía la trae con su id local", "Mesa 4 - 3", nombre(cuentas, "o3", "k3"))
        assertEquals("sin saber su lugar", "Mesa 4", nombre(cuentas, "otra"))
    }

    /** hz:14c40593:D4 (H58) */
    @Test
    fun `al cancelar una cuenta la mesa solo se libera si no le queda otra`() {
        val cuentas = listOf("o1", "k2").map { OpenCheckSummary(id = it) }
        assertEquals("la segunda, que nació aquí sin internet", "Cuenta cancelada — Barra 3 - 2", avisoDeCuentaCancelada("Barra 3", cuentas, setOf("o2", "k2")))
        assertEquals("la primera", "Cuenta cancelada — Barra 3", avisoDeCuentaCancelada("Barra 3", cuentas, setOf("o1")))
        assertEquals("la única", "Cuenta cancelada — Barra 3 liberada", avisoDeCuentaCancelada("Barra 3", cuentas.take(1), setOf("o1")))
    }
}
