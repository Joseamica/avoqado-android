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

    // hz:bddf63f4:D1: la nota, la cortesía o el motivo a medio escribir no se borran por un disparo (en la mesa ya se frenaba).
    @Test fun `en el telefono un disparo no cierra la ficha con algo a medias`() =
        assertTrue(borraLoEscrito(fichaAMedias = true, isTablet = false, abreLaFicha = false))

    @Test fun `en tableta solo lo borraria otro producto con opciones`() {
        assertTrue(borraLoEscrito(fichaAMedias = true, isTablet = true, abreLaFicha = true))
        assertFalse(borraLoEscrito(fichaAMedias = true, isTablet = true, abreLaFicha = false))
    }

    @Test fun `sin nada a medias el disparo entra como siempre`() {
        assertFalse(borraLoEscrito(fichaAMedias = false, isTablet = false, abreLaFicha = false))
        assertFalse(borraLoEscrito(fichaAMedias = false, isTablet = true, abreLaFicha = true))
    }

    // Codex r3 #4: con «Clientes» o «Crear producto» encima, un disparo no le agrega un PRODUCTO a la venta de atrás (como en la mesa). Lo demás
    // sigue como antes (r4 #3 y #4): la tarjeta del cliente y su «Sin conexión», el vale y su «¡Vale agregado!», «Producto no encontrado».
    @Test fun `P1 con un panel encima un producto no entra`() =
        assertFalse(disparoEntraConPanel(panelEncima = true, esProducto = true))

    @Test fun `P1 con un panel encima lo que no es un producto sigue como antes`() =
        assertTrue(disparoEntraConPanel(panelEncima = true, esProducto = false))

    @Test fun `sin panel entra todo`() {
        assertTrue(disparoEntraConPanel(panelEncima = false, esProducto = true))
        assertTrue(disparoEntraConPanel(panelEncima = false, esProducto = false))
    }
}
