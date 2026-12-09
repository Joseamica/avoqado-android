package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OrderDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:d8f737a3:D3: el aviso al mesero de qué descuento se quitó al cambiar la clienta de la mesa (D1 del SERVIDOR). */
class DescuentosQuitadosPorCambioDeClientaTest {

    private val premio = AppliedOrderDiscount(id = "od1", name = "Premio de referidos 5 %", amount = 12.5)
    private val cupon = AppliedOrderDiscount(id = "od2", name = "Cliente frecuente", amount = 25.0)
    private val promo = AppliedOrderDiscount(id = "od3", name = "Promo de la casa", amount = 2.5)

    @Test fun `se quitó uno - lo nombra con el total nuevo`() {
        val despues = OrderDetail(id = "o", total = 300.0, discounts = listOf(promo))
        assertEquals(
            "Se quitó el descuento «Premio de referidos 5 %» porque era de la clienta anterior. Nuevo total: $300.00",
            avisoDeDescuentosQuitados(listOf(premio, promo), despues),
        )
    }

    @Test fun `se quitaron varios - los nombra todos`() {
        val despues = OrderDetail(id = "o", total = 1234.5, discounts = listOf(promo))
        assertEquals(
            "Se quitaron los descuentos «Premio de referidos 5 %» y «Cliente frecuente» porque eran de la clienta anterior. Nuevo total: $1,234.50",
            avisoDeDescuentosQuitados(listOf(premio, cupon, promo), despues),
        )
    }

    @Test fun `no se quitó nada - el aviso de siempre`() {
        assertNull(avisoDeDescuentosQuitados(listOf(premio, promo), OrderDetail(id = "o", discounts = listOf(premio, promo))))
        assertNull(avisoDeDescuentosQuitados(emptyList(), OrderDetail(id = "o")))
    }

    @Test fun `un descuento sin nombre no deja el aviso vacío`() {
        val sinNombre = AppliedOrderDiscount(id = "od9", name = "")
        assertEquals(
            "Se quitó el descuento «Descuento» porque era de la clienta anterior. Nuevo total: $0.00",
            avisoDeDescuentosQuitados(listOf(sinNombre), OrderDetail(id = "o")),
        )
    }
}
