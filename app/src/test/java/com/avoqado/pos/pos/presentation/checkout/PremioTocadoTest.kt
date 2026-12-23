package com.avoqado.pos.pos.presentation.checkout

import com.avoqado.pos.loyalty.data.LecturaDeTarjeta
import com.avoqado.pos.loyalty.data.WalletScanResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** hz:797e1cc9:D2 (Codex código r3 #1): la respuesta de «Leyendo su premio…» sólo llena el aviso que la pidió. */
class PremioTocadoTest {
    private val pedido = PremioTocado("c1", "venta-1")
    private val leida = LecturaDeTarjeta.Leida(WalletScanResponse(found = true))

    @Test
    fun `la respuesta llena el aviso que la pidió`() = assertEquals(leida, pedido.conLectura(pedido, leida)?.lectura)

    @Test
    fun `un aviso ya cerrado no revive con su respuesta`() = assertNull(null.conLectura(pedido, leida))

    @Test
    fun `la respuesta de una clienta o de una venta no llena el aviso de otra`() {
        val otraClienta = PremioTocado("c2", "venta-1")
        val otraVenta = PremioTocado("c1", "venta-2")
        assertEquals(otraClienta, otraClienta.conLectura(pedido, leida))
        assertEquals(otraVenta, otraVenta.conLectura(pedido, leida))
    }
}
