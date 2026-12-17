package com.avoqado.pos.transactions.presentation

import com.avoqado.pos.transactions.data.model.TransactionFilters
import com.avoqado.pos.transactions.presentation.BusquedaConFiltro.Paso
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:db9d6bcf:D2: con un filtro que esconde un bloque entero, la lista sigue buscando sola hasta el tope y luego ofrece más. */
class BusquedaConFiltroTest {
    private val efectivo = TransactionFilters(methods = setOf("CASH"))

    @Test fun `sin filtro no hace nada - manda el cargar mas de siempre`() {
        val b = BusquedaConFiltro(tope = 3)
        assertEquals(Paso.NADA, b.siguiente(TransactionFilters(), visibles = 0, puedeMas = true, conRed = true))
    }

    @Test fun `sin mas paginas o sin red no pide ni ofrece`() {
        val b = BusquedaConFiltro(tope = 3)
        assertEquals(Paso.NADA, b.siguiente(efectivo, visibles = 0, puedeMas = false, conRed = true))
        assertEquals(Paso.NADA, b.siguiente(efectivo, visibles = 0, puedeMas = true, conRed = false))
    }

    @Test fun `P1 bloques enteros escondidos - pide hasta el tope y luego ofrece buscar en anteriores`() {
        val b = BusquedaConFiltro(tope = 3)
        repeat(3) { assertEquals(Paso.PEDIR, b.siguiente(efectivo, visibles = 2, puedeMas = true, conRed = true)) }
        assertEquals(Paso.OFRECER_MAS, b.siguiente(efectivo, visibles = 2, puedeMas = true, conRed = true))
        b.otraTanda()
        assertEquals(Paso.PEDIR, b.siguiente(efectivo, visibles = 2, puedeMas = true, conRed = true))
    }

    @Test fun `aparece algo nuevo o cambia el filtro - empieza otra tanda`() {
        val b = BusquedaConFiltro(tope = 1)
        assertEquals(Paso.PEDIR, b.siguiente(efectivo, visibles = 0, puedeMas = true, conRed = true))
        assertEquals(Paso.OFRECER_MAS, b.siguiente(efectivo, visibles = 0, puedeMas = true, conRed = true))
        assertEquals(Paso.PEDIR, b.siguiente(efectivo, visibles = 1, puedeMas = true, conRed = true))
        assertEquals(Paso.PEDIR, b.siguiente(TransactionFilters(methods = setOf("CARD")), visibles = 1, puedeMas = true, conRed = true))
    }
}
