package com.avoqado.pos.transactions.presentation

import com.avoqado.pos.transactions.data.model.TransactionFilters
import com.avoqado.pos.transactions.presentation.BusquedaConFiltro.Paso
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:db9d6bcf:D2: con un filtro que esconde un bloque entero, la lista sigue buscando sola hasta el tope y luego ofrece más. */
class BusquedaConFiltroTest {
    private val efectivo = TransactionFilters(methods = setOf("CASH"))

    private fun BusquedaConFiltro.paso(
        visibles: Int, paginas: Int, filtros: TransactionFilters = efectivo, busqueda: String = "",
        puedeMas: Boolean = true, conRed: Boolean = true,
    ) = siguiente(filtros, filtros to busqueda, visibles, paginas, puedeMas, conRed)

    @Test fun `sin filtro no hace nada - manda el cargar mas de siempre`() {
        assertEquals(Paso.NADA, BusquedaConFiltro(tope = 3).paso(0, 1, filtros = TransactionFilters()))
    }

    @Test fun `sin mas paginas o sin red no pide ni ofrece`() {
        val b = BusquedaConFiltro(tope = 3)
        assertEquals(Paso.NADA, b.paso(0, 1, puedeMas = false))
        assertEquals(Paso.NADA, b.paso(0, 1, conRed = false))
    }

    @Test fun `P1 bloques enteros escondidos - pide hasta el tope de paginas llegadas y luego ofrece`() {
        val b = BusquedaConFiltro(tope = 3)
        (1..3).forEach { assertEquals(Paso.PEDIR, b.paso(visibles = 2, paginas = it)) }
        assertEquals(Paso.OFRECER_MAS, b.paso(visibles = 2, paginas = 4))
        b.otraTanda(paginas = 4)
        assertEquals(Paso.PEDIR, b.paso(visibles = 2, paginas = 4))
    }

    @Test fun `un pedido que falla no gasta la tanda`() {
        val b = BusquedaConFiltro(tope = 2)
        repeat(5) { assertEquals(Paso.PEDIR, b.paso(visibles = 0, paginas = 1)) }
    }

    @Test fun `Codex r3 - una pagina que falla detiene la tanda hasta el boton, otra consulta o una recarga`() {
        val b = BusquedaConFiltro(tope = 5)
        assertEquals(Paso.PEDIR, b.paso(visibles = 0, paginas = 1))
        b.falloLaPagina()
        // con red (un 500, una respuesta cortada) no repite la misma página
        repeat(3) { assertEquals(Paso.OFRECER_MAS, b.paso(visibles = 0, paginas = 1)) }
        // sin red o al volver la red, igual: el botón es el reintento
        assertEquals(Paso.OFRECER_MAS, b.paso(visibles = 0, paginas = 1, conRed = false))
        b.otraTanda(paginas = 1)
        assertEquals(Paso.PEDIR, b.paso(visibles = 0, paginas = 1))

        b.falloLaPagina()
        assertEquals("otra búsqueda no hereda el fallo", Paso.PEDIR, b.paso(visibles = 0, paginas = 1, busqueda = "x"))
        b.falloLaPagina()
        assertEquals("volver a la original tampoco", Paso.PEDIR, b.paso(visibles = 0, paginas = 1))
        b.falloLaPagina()
        b.reiniciar()
        assertEquals("jalar la lista lo borra", Paso.PEDIR, b.paso(visibles = 0, paginas = 1))
        b.falloLaPagina()
        assertEquals("sin más páginas no ofrece", Paso.NADA, b.paso(visibles = 0, paginas = 1, puedeMas = false))
    }

    @Test fun `aparece algo nuevo, cambia el filtro o la busqueda, o se recarga la pagina 1 - empieza otra tanda`() {
        val b = BusquedaConFiltro(tope = 1)
        assertEquals(Paso.PEDIR, b.paso(0, 1))
        assertEquals(Paso.OFRECER_MAS, b.paso(0, 2))
        assertEquals(Paso.PEDIR, b.paso(1, 2))
        assertEquals(Paso.OFRECER_MAS, b.paso(1, 3))
        assertEquals(Paso.PEDIR, b.paso(1, 3, filtros = TransactionFilters(methods = setOf("CARD"))))
        assertEquals(Paso.OFRECER_MAS, b.paso(1, 4, filtros = TransactionFilters(methods = setOf("CARD"))))
        assertEquals(Paso.PEDIR, b.paso(1, 4, filtros = TransactionFilters(methods = setOf("CARD")), busqueda = "ana"))
        assertEquals(Paso.OFRECER_MAS, b.paso(1, 5, filtros = TransactionFilters(methods = setOf("CARD")), busqueda = "ana"))
        assertEquals("recarga a la página 1 con el mismo conteo", Paso.PEDIR,
            b.paso(1, 1, filtros = TransactionFilters(methods = setOf("CARD")), busqueda = "ana"))
    }
}
