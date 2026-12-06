package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.areatickets.presentation.areaTicketIssueBlocker
import com.avoqado.pos.payment.presentation.SplitConfig
import com.avoqado.pos.payment.presentation.SplitType
import com.avoqado.pos.pos.presentation.checkout.porProductoAlConfirmar
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.DescuentoCongelado
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.DiscountsResponse
import com.avoqado.pos.pos.data.model.textoDeCompraMinima
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:a3cf9914:D19 · DINERO: en «Cobrar» (ANDROID y WINDOWS) un descuento de cuenta del catálogo con «Compra mínima» se aplicaba aunque
 * la venta no llegara: el carrito nunca leía `minPurchaseAmount`. Ahora, bajo el mínimo, el descuento «duerme»: no rebaja, no viaja
 * (ni su etiqueta ni su PIN) y vuelve solo cuando la venta llega. La base es la del SERVIDOR: lo que queda de los productos tras sus
 * rebajas de renglón y cortesías.
 */
class CompraMinimaDelDescuentoTest {

    private fun linea(pesos: Int, id: String = "l$pesos", cortesia: Boolean = false) =
        CartItem(id = id, type = CartItemType.ProductItem("p-$id"), name = "Producto $pesos", unitPrice = pesos * 100).apply {
            isCortesia = cortesia
        }

    private val arribaDe500 = Discount(id = "cmxd19aaa000001wa5k0e16cr", name = "10 % arriba de $500", value = 10.0, minPurchaseAmount = 500.0)

    private fun venta(vararg lineas: CartItem, descuento: Discount = arribaDe500) = CartState(items = lineas.toList(), orderDiscount = descuento)

    @Test
    fun `P1 una venta de $200 con un descuento de minimo $500 no rebaja nada ni manda la etiqueta`() {
        val v = venta(linea(200))
        assertEquals(0, v.orderDiscountCents)
        assertEquals(20000, v.totalCents)
        assertNull(v.descuentoDeCatalogoQueViaja)
        assertEquals(30000L, v.faltaParaElMinimoDeCuentaCents)
    }

    @Test
    fun `justo en el minimo se aplica y viaja como siempre`() {
        val v = venta(linea(500))
        assertEquals(5000, v.orderDiscountCents)
        assertEquals(45000, v.totalCents)
        assertEquals(arribaDe500.id, v.descuentoDeCatalogoQueViaja)
        assertEquals(0L, v.faltaParaElMinimoDeCuentaCents)
    }

    @Test
    fun `P1 si la venta baja del minimo despues de aplicarlo, se duerme, y vuelve solo al llegar otra vez`() {
        val completa = venta(linea(300, "a"), linea(300, "b"))
        assertEquals(6000, completa.orderDiscountCents)
        val bajo = completa.copy(items = completa.items.take(1))
        assertEquals(0, bajo.orderDiscountCents)
        assertEquals(20000L, bajo.faltaParaElMinimoDeCuentaCents)
        assertEquals(6000, bajo.copy(items = completa.items).orderDiscountCents)
    }

    @Test
    fun `P1 la base es lo que queda tras las cortesias - subtotal de $520 con una cortesia de $40 no llega`() {
        val v = venta(linea(480), linea(40, cortesia = true))
        assertEquals(0, v.orderDiscountCents)
        assertEquals(2000L, v.faltaParaElMinimoDeCuentaCents)
    }

    @Test
    fun `un descuento dormido no pide el PIN del gerente ni el de cuenta`() {
        val v = venta(linea(200), descuento = arribaDe500.copy(requiresApproval = true))
        assertFalse(v.pideAprobacionDeGerente)
        assertFalse(v.descuentoDeCuentaPideGerente(conPermiso = false))
    }

    @Test
    fun `el congelado de una orden ya creada manda sobre el minimo`() {
        val lineas = listOf(linea(200))
        val v = CartState(items = lineas, orderDiscount = arribaDe500, descuentoDeCuentaCongelado = DescuentoCongelado.de(2000, lineas))
        assertEquals(2000, v.orderDiscountCents)
        assertEquals(0L, v.faltaParaElMinimoDeCuentaCents)
    }

    @Test
    fun `regresion - sin minimo o con minimo $0 se aplica como siempre`() {
        assertEquals(2000, venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = null)).orderDiscountCents)
        assertEquals(2000, venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = 0.0)).orderDiscountCents)
    }

    @Test
    fun `el selector sabe cuanto le falta a cada descuento con la venta de ahora`() {
        val v = CartState(items = listOf(linea(200)))
        assertEquals(30000L, v.faltaParaElMinimoCents(arribaDe500))
        assertEquals(0L, v.faltaParaElMinimoCents(arribaDe500.copy(minPurchaseAmount = null)))
        assertEquals("Compra mínima $500.00 · faltan $300.00", textoDeCompraMinima(arribaDe500, 30000L))
    }

    @Test
    fun `P1 Codex r1 5 - un carrito guardado sin el minimo lo toma del catalogo en cuanto llega`() {
        val viejo = venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = null))
        assertEquals(2000, viejo.orderDiscountCents)
        val alDia = viejo.conMinimoDelCatalogo(listOf(arribaDe500))
        assertEquals(0, alDia.orderDiscountCents)
        assertTrue(alDia.descuentoDeCuentaDormido)
        // Sin cambio o sin ese descuento en el catálogo, el carrito queda igual.
        assertTrue(alDia.conMinimoDelCatalogo(listOf(arribaDe500)) === alDia)
        assertTrue(viejo.conMinimoDelCatalogo(emptyList()) === viejo)
    }

    @Test
    fun `P1 Codex r2 5, 6 y 7 - el catalogo nunca despierta un descuento dormido ni toca el del cliente`() {
        val dormido = venta(linea(200))
        val sinMinimo = arribaDe500.copy(minPurchaseAmount = null)
        assertTrue(dormido.conMinimoDelCatalogo(listOf(sinMinimo)) === dormido)
        assertEquals(0, dormido.conMinimoDelCatalogo(listOf(sinMinimo)).orderDiscountCents)
        val delCliente = venta(linea(200), descuento = sinMinimo.copy(source = DESCUENTO_DEL_CLIENTE_SOURCE))
        assertEquals(2000, delCliente.orderDiscountCents)
        assertTrue(delCliente.conMinimoDelCatalogo(listOf(arribaDe500)) === delCliente)
    }

    @Test
    fun `Codex r1 7 - dormido no estorba al vale ni a Por producto, puesto y activo si`() {
        val dormido = venta(linea(200))
        assertNull(areaTicketIssueBlocker(dormido))
        assertNotNull(areaTicketIssueBlocker(venta(linea(500))))
        val combo = linea(200, "c").copy(promotionInstanceId = "inst-1")
        val otra = linea(100, "d")
        assertNull(venta(combo, otra).razonSinPorProducto)
        val comboGrande = linea(600, "c").copy(promotionInstanceId = "inst-1")
        assertNotNull(venta(comboGrande, otra).razonSinPorProducto)
    }

    @Test
    fun `la lista del servidor trae el minimo, y un carrito guardado sin el campo sigue cargando`() {
        val json = Json { ignoreUnknownKeys = true }
        val lista = json.decodeFromString<DiscountsResponse>(
            """{"data":[{"id":"d1","name":"A","value":10,"minPurchaseAmount":500},{"id":"d2","name":"B","value":5,"minPurchaseAmount":null}]}""",
        ).data
        assertEquals(500.0, lista[0].minPurchaseAmount)
        assertNull(lista[1].minPurchaseAmount)
        assertNull(json.decodeFromString<Discount>("""{"id":"d3","name":"C","value":5}""").minPurchaseAmount)
    }

    // MARK: - Rumbo C (6-dic, founder «c») y Codex r3 #3, #5 y #6

    @Test
    fun `limite aceptado Codex r3 3 - un carrito guardado antes de actualizar rebaja hasta que llega el catalogo`() {
        // La app de antes no guardaba el mínimo: el carrito no lo conoce y rebaja, como hoy en producción. Al llegar el catálogo, se duerme.
        val viejo = venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = null))
        assertEquals(2000, viejo.orderDiscountCents)
        assertEquals(0, viejo.conMinimoDelCatalogo(listOf(arribaDe500)).orderDiscountCents)
    }

    @Test
    fun `P1 Codex r3 5 - al restaurar, el descuento del cliente no toma el minimo del catalogo, el del catalogo si`() {
        val sinMinimo = arribaDe500.copy(minPurchaseAmount = null)
        val catalogo = mapOf(arribaDe500.id to arribaDe500)
        val delCliente = descuentoDeCuentaRestaurado(sinMinimo.copy(source = DESCUENTO_DEL_CLIENTE_SOURCE), catalogo)
        assertNull(delCliente?.minPurchaseAmount)
        assertEquals(DESCUENTO_DEL_CLIENTE_SOURCE, delCliente?.source)
        assertEquals(2000, venta(linea(200), descuento = delCliente!!).orderDiscountCents)
        // Regresión D13: el del catálogo se refresca con el vivo (también su mínimo).
        assertEquals(500.0, descuentoDeCuentaRestaurado(sinMinimo, catalogo)?.minPurchaseAmount)
        // Sin catálogo cargado se queda lo guardado; un referido no vuelve.
        assertTrue(descuentoDeCuentaRestaurado(sinMinimo, emptyMap()) === sinMinimo)
        assertNull(descuentoDeCuentaRestaurado(sinMinimo.copy(source = REFERRAL_DISCOUNT_SOURCE), catalogo))
        assertNull(descuentoDeCuentaRestaurado(null, catalogo))
    }

    @Test
    fun `P1 Codex r3 6 - un minimo enorme no se desborda y el descuento sigue dormido`() {
        val enorme = arribaDe500.copy(minPurchaseAmount = 25_000_000.0)
        val v = venta(linea(200), descuento = enorme)
        assertEquals(2_499_980_000L, v.faltaParaElMinimoDeCuentaCents)
        assertEquals(0, v.orderDiscountCents)
        assertTrue(v.descuentoDeCuentaDormido)
        assertEquals("Compra mínima $25,000,000.00 · faltan $24,999,800.00", textoDeCompraMinima(enorme, 2_499_980_000L))
    }

    @Test
    fun `P1 Codex r6 1 - Por producto se revisa al confirmar si un producto que llego desperto el descuento`() {
        val combo = linea(300, "c").copy(promotionInstanceId = "inst-1")
        val alAbrir = venta(combo, linea(100, "d"))
        val porProducto = SplitConfig(type = SplitType.BY_PRODUCT, selectedItemIds = listOf("c"))
        assertNull(porProductoAlConfirmar(porProducto, alAbrir))
        // Con la hoja abierta, el lector mete $150: el descuento despierta y, con la promoción, ya no se puede por producto.
        val alConfirmar = alAbrir.copy(items = alAbrir.items + linea(150, "e"))
        assertEquals(POR_PRODUCTO_CON_PROMOCION, porProductoAlConfirmar(porProducto, alConfirmar))
        // Regresión: por monto o en partes iguales sigue igual.
        assertNull(porProductoAlConfirmar(SplitConfig(type = SplitType.EQUAL_PARTS), alConfirmar))
        assertNull(porProductoAlConfirmar(SplitConfig(type = SplitType.CUSTOM_AMOUNT, customAmountCents = 10000), alConfirmar))
    }
}
