package com.avoqado.pos.pos.presentation.checkout

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lo que lee la pistola o la cámara sólo entra a la venta con el cobro cerrado: con el cobro abierto, el carrito se vacía
 * al confirmarlo y lo escaneado se perdía sin cobrarse (pendiente del 19-oct). Igual que iOS (`CheckoutView`, `guard !showPaymentFlow`).
 */
class CodigoEntraALaVentaTest {
    @Test fun `con el cobro cerrado el codigo entra`() = assertTrue(codigoEntraALaVenta(cobroAbierto = false, emitiendoVale = false))

    @Test fun `P1 con el cobro abierto el codigo no entra`() = assertFalse(codigoEntraALaVenta(cobroAbierto = true, emitiendoVale = false))

    @Test fun `mientras se emite un vale el codigo no entra`() = assertFalse(codigoEntraALaVenta(cobroAbierto = false, emitiendoVale = true))

    // D8 (Codex r3 #1): la tarjeta digital leída tarde sólo se liga a la venta para la que se escaneó.
    @Test fun `la tarjeta se liga si la venta y su cliente no cambiaron`() =
        assertTrue(tarjetaLeidaSeAplica(clienteAlEscanear = null, ventaAlEscanear = "v1", clienteAhora = null, ventaAhora = "v1"))

    @Test fun `P1 D8 tras Vaciar la venta nueva sin cliente no recibe la tarjeta de la anterior`() =
        assertFalse(tarjetaLeidaSeAplica(clienteAlEscanear = null, ventaAlEscanear = "v1", clienteAhora = null, ventaAhora = "v2"))

    @Test fun `si eligieron otro cliente mientras se leia, gana su toque`() =
        assertFalse(tarjetaLeidaSeAplica(clienteAlEscanear = null, ventaAlEscanear = "v1", clienteAhora = "beto", ventaAhora = "v1"))
}
