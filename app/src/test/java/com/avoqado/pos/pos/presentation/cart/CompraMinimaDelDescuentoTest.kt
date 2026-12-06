package com.avoqado.pos.pos.presentation.cart

import com.avoqado.pos.areatickets.presentation.areaTicketIssueBlocker
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.DescuentoCongelado
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.data.model.DiscountsResponse
import com.avoqado.pos.pos.data.descuentosDelCatalogo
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

    // MARK: - Rumbo A' (6-dic) y Codex r3 #3, #5 y #6

    @Test
    fun `P1 rumbo A - la marca compraMinimaRevisada sale solo si el carrito conocia el minimo del descuento que viaja`() {
        assertTrue(venta(linea(500)).compraMinimaRevisada)
        assertTrue(venta(linea(800)).compraMinimaRevisada)
        // Dormido: no viaja la etiqueta, no hay nada que avisar.
        assertFalse(venta(linea(200)).compraMinimaRevisada)
        // Sin mínimo conocido en el carrito: sin la marca, el SERVIDOR revisa con SU catálogo (nada si de verdad no tiene).
        assertFalse(venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = null)).compraMinimaRevisada)
        // El del cliente no viaja como etiqueta del catálogo.
        val delCliente = arribaDe500.copy(minPurchaseAmount = null, source = DESCUENTO_DEL_CLIENTE_SOURCE)
        assertFalse(venta(linea(800), descuento = delCliente).compraMinimaRevisada)
        assertFalse(CartState(items = listOf(linea(800))).compraMinimaRevisada)
    }

    @Test
    fun `P1 Codex r3 3 - un carrito guardado antes de actualizar y cobrado antes de que llegue el catalogo va SIN la marca`() {
        // La app de antes no guardaba el mínimo: el carrito no lo conoce, rebaja, y el SERVIDOR lo frena en esa venta.
        val viejo = venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = null))
        assertEquals(2000, viejo.orderDiscountCents)
        assertEquals(arribaDe500.id, viejo.descuentoDeCatalogoQueViaja)
        assertFalse(viejo.compraMinimaRevisada)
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

    // MARK: - Codex r4 (6-dic)

    @Test
    fun `P1 Codex r4 3 - un descuento cuyo catalogo dice sin minimo lleva la marca y el catalogo de despues no lo cambia`() {
        val sinMinimoLeido = arribaDe500.copy(minPurchaseAmount = null, minimoLeido = true)
        val v = venta(linea(200), descuento = sinMinimoLeido)
        assertEquals(2000, v.orderDiscountCents)
        assertTrue(v.compraMinimaRevisada)
        // El DUEÑO le pone $500 de mínimo con la venta abierta: se cobra lo que vio la CAJERA (sin 400 del SERVIDOR).
        assertTrue(v.conMinimoDelCatalogo(listOf(arribaDe500)) === v)
        // Un carrito viejo cuyo descuento no tiene mínimo en el catálogo queda leído (y con la marca).
        val viejo = venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = null))
        val alDia = viejo.conMinimoDelCatalogo(listOf(sinMinimoLeido))
        assertTrue(alDia.orderDiscount!!.minimoLeido)
        assertEquals(2000, alDia.orderDiscountCents)
        assertTrue(alDia.compraMinimaRevisada)
    }

    @Test
    fun `P1 Codex r4 3 - el catalogo que baja del SERVIDOR marca el minimo como leido y un carrito guardado de antes no`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val respuesta = json.decodeFromString<DiscountsResponse>(
            """{"data":[{"id":"cmxd19aaa000001wa5k0e16cr","name":"10 %","value":10,"minPurchaseAmount":null},""" +
                """{"id":"cmxd19aaa000002wa5k0e16cr","name":"Apagado","value":5,"active":false}]}""",
        )
        val catalogo = descuentosDelCatalogo(respuesta.data)
        assertEquals(1, catalogo.size)
        assertTrue(catalogo.single().minimoLeido)
        val guardadoDeAntes = json.decodeFromString<Discount>("""{"id":"cmxd19aaa000001wa5k0e16cr","name":"10 %","value":10}""")
        assertFalse(guardadoDeAntes.minimoLeido)
        assertFalse(guardadoDeAntes.conoceSuMinimo)
        // Lo que guarda la app nueva vuelve con la marca.
        assertTrue(json.decodeFromString<Discount>(json.encodeToString(Discount.serializer(), catalogo.single())).minimoLeido)
    }

    @Test
    fun `P1 Codex r4 1 - con el minimo sin revisar la venta de puros importes no puede ir por fast`() {
        val viejo = venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = null))
        assertTrue(viejo.descuentoDeCatalogoSinMinimoRevisado)
        assertFalse(venta(linea(800)).descuentoDeCatalogoSinMinimoRevisado)
        assertFalse(venta(linea(200), descuento = arribaDe500.copy(minPurchaseAmount = null, minimoLeido = true)).descuentoDeCatalogoSinMinimoRevisado)
        assertFalse(CartState(items = listOf(linea(800))).descuentoDeCatalogoSinMinimoRevisado)
    }
}
