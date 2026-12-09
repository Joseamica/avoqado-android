package com.avoqado.pos.tables.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:d8f737a3:D3: el aviso al mesero de qué descuento quitó el SERVIDOR al cambiar la clienta de la mesa (D1). */
class DescuentosQuitadosPorCambioDeClientaTest {

    @Test fun `se quitó uno - lo nombra`() {
        assertEquals(
            "Se quitó el descuento «Premio de referidos 5 %» porque era del cliente anterior.",
            avisoDeDescuentosQuitados(listOf("Premio de referidos 5 %")),
        )
    }

    @Test fun `se quitaron varios - los nombra todos`() {
        assertEquals(
            "Se quitaron los descuentos «Premio de referidos 5 %», «Canje de puntos» y «Cliente frecuente» porque eran del cliente anterior.",
            avisoDeDescuentosQuitados(listOf("Premio de referidos 5 %", "Canje de puntos", "Cliente frecuente")),
        )
    }

    @Test fun `no se quitó nada - el aviso de siempre`() {
        assertNull(avisoDeDescuentosQuitados(emptyList()))
    }

    @Test fun `el aviso de lo quitado dura 5 s; los demás éxitos, 1_6 s (visto en la SAMSUNG)`() {
        val aviso = avisoDeDescuentosQuitados(listOf("Recompensas — 2000 puntos"))!!
        assertEquals(5_000L, com.avoqado.pos.tables.presentation.TableOrderViewModel.duracionDelAvisoDeExito(aviso))
        assertEquals(5_000L, com.avoqado.pos.tables.presentation.TableOrderViewModel.duracionDelAvisoDeExito(avisoDeDescuentosQuitados(listOf("A", "B"))!!))
        assertEquals(1_600L, com.avoqado.pos.tables.presentation.TableOrderViewModel.duracionDelAvisoDeExito("Cuenta actualizada"))
    }

    @Test fun `un descuento sin nombre no deja el aviso vacío`() {
        assertEquals("Se quitó el descuento «Descuento» porque era del cliente anterior.", avisoDeDescuentosQuitados(listOf("")))
    }
}
