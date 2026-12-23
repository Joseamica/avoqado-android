package com.avoqado.pos.loyalty

import com.avoqado.pos.loyalty.data.ParteDelPremio
import com.avoqado.pos.loyalty.data.PiezaDelPremio
import com.avoqado.pos.loyalty.data.ReglaDeSello
import com.avoqado.pos.loyalty.data.WalletScanResponse
import com.avoqado.pos.loyalty.data.elegirPiezas
import com.avoqado.pos.loyalty.data.esCombo
import com.avoqado.pos.loyalty.data.estaCompraAlEscanear
import com.avoqado.pos.loyalty.domain.TextosDelSello
import com.avoqado.pos.loyalty.data.unirNombres
import com.avoqado.pos.loyalty.data.textoDeFaltantes
import com.avoqado.pos.loyalty.data.noCobraNada
import com.avoqado.pos.loyalty.data.puedeDejarSinSello
import com.avoqado.pos.loyalty.data.renglonDelSelloSinRed
import com.avoqado.pos.loyalty.domain.RenglonDelSello
import com.avoqado.pos.loyalty.data.ventaCalifica
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tarjeta de sellos fase 1 (hz:ca384958:D2): la PARTE que regala un premio y la pieza de la cuenta que la cubre. Espejo, caso por
 * caso y con los mismos valores, de `tests/unit/services/wallet/partesDelPremio.test.ts` del SERVIDOR: si uno cambia, cambia el otro.
 */
class PartesDelPremioTest {

    private fun renglon(
        id: String,
        productId: String? = null,
        categoria: String? = null,
        precio: Int = 0,
        cantidad: Int = 1,
        cortesia: Boolean = false,
        peso: Double? = null,
        descuentoFijoPesos: Double? = null,
    ) = CartItem(
        id = id,
        type = productId?.let { CartItemType.ProductItem(it) } ?: CartItemType.CustomAmount,
        name = "Renglón $id",
        unitPrice = precio,
        quantity = cantidad,
        categoryId = categoria,
        isCortesia = cortesia,
        weightKg = peso,
        itemDiscountType = descuentoFijoPesos?.let { "FIXED_AMOUNT" },
        itemDiscountValue = descuentoFijoPesos,
    )

    private val cafe = ParteDelPremio(tipo = "PRODUCTO", productId = "p-cafe", nombre = "Café")
    private val cafes = ParteDelPremio(tipo = "CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = listOf("p-latte-viejo"))

    // MARK: - elegirPiezas (los mismos casos que el SERVIDOR)

    @Test
    fun `regala el producto exacto aunque haya algo mas caro`() {
        val r = elegirPiezas(
            listOf(cafe),
            listOf(renglon("r1", "p-chilaquiles", precio = 16500), renglon("r2", "p-cafe", precio = 4500)),
        )
        assertEquals(listOf(PiezaDelPremio(parte = 0, renglonId = "r2", centavos = 4500)), r.piezas)
        assertEquals(emptyList<Int>(), r.faltantes)
        assertEquals(4500, r.totalCents)
    }

    @Test
    fun `una categoria regala la pieza mas cara de esa categoria`() {
        val r = elegirPiezas(
            listOf(cafes),
            listOf(
                renglon("r1", "p-latte", "c-cafes", precio = 6000),
                renglon("r2", "p-americano", "c-cafes", precio = 4500),
                renglon("r3", "p-pan", "c-panes", precio = 9000),
            ),
        )
        assertEquals(listOf(PiezaDelPremio(0, "r1", 6000)), r.piezas)
        assertEquals(6000, r.totalCents)
    }

    @Test
    fun `en un 2x1 cubre solo lo que aun cobra`() {
        // Dos cafés de $50 con la mitad de descuento: el renglón sólo cobra $50 en total, así que el premio cubre $50, no $100.
        val r = elegirPiezas(listOf(cafe), listOf(renglon("r1", "p-cafe", precio = 5000, cantidad = 2, descuentoFijoPesos = 50.0)))
        assertEquals(listOf(PiezaDelPremio(0, "r1", 5000)), r.piezas)
        assertEquals(5000, r.totalCents)
    }

    @Test
    fun `una cortesia o una linea por peso no cuentan`() {
        val cortesia = elegirPiezas(listOf(cafe), listOf(renglon("r1", "p-cafe", precio = 4500, cortesia = true)))
        assertEquals(emptyList<PiezaDelPremio>(), cortesia.piezas)
        assertEquals(listOf(0), cortesia.faltantes)
        assertEquals(0, cortesia.totalCents)

        val porPeso = elegirPiezas(listOf(cafe), listOf(renglon("r1", "p-cafe", precio = 4500, peso = 0.5)))
        assertEquals(emptyList<PiezaDelPremio>(), porPeso.piezas)
        assertEquals(listOf(0), porPeso.faltantes)
    }

    @Test
    fun `la foto de la categoria cuenta aunque el producto se haya movido`() {
        // El producto ya no está en la categoría (la de hoy es otra), pero estaba al nacer el premio.
        val r = elegirPiezas(listOf(cafes), listOf(renglon("r1", "p-latte-viejo", "c-otra", precio = 5500)))
        assertEquals(listOf(PiezaDelPremio(0, "r1", 5500)), r.piezas)
    }

    @Test
    fun `sin pieza dice que agregar`() {
        val r = elegirPiezas(listOf(cafes), listOf(renglon("r1", "p-pan", "c-panes", precio = 9000)))
        assertEquals(emptyList<PiezaDelPremio>(), r.piezas)
        assertEquals(listOf(0), r.faltantes)
        assertEquals("Agrega Cafés para usar el premio", textoDeFaltantes(listOf(cafes), r.faltantes))
    }

    @Test
    fun `empate - gana el precio unitario mayor y luego el id menor`() {
        // r1 cubre sólo 3000 de 6000 (le queda un descuento); r2 cubre 3000 de 3000. Mismos centavos: gana el de mayor precio unitario.
        val porPrecio = elegirPiezas(
            listOf(cafe),
            listOf(renglon("r2", "p-cafe", precio = 3000), renglon("r1", "p-cafe", precio = 6000, descuentoFijoPesos = 30.0)),
        )
        assertEquals("r1", porPrecio.piezas[0].renglonId)

        val porId = elegirPiezas(
            listOf(cafe),
            listOf(renglon("rb", "p-cafe", precio = 4000), renglon("ra", "p-cafe", precio = 4000)),
        )
        assertEquals("ra", porId.piezas[0].renglonId)
    }

    @Test
    fun `un renglon sin producto ni categoria no coincide con una categoria y no truena`() {
        val r = elegirPiezas(listOf(cafes), listOf(renglon("r1", precio = 4000)))
        assertEquals(emptyList<PiezaDelPremio>(), r.piezas)
        assertEquals(listOf(0), r.faltantes)
    }

    @Test
    fun `no consume mas unidades de las que tiene el renglon`() {
        val r = elegirPiezas(listOf(cafe, cafe), listOf(renglon("r1", "p-cafe", precio = 4000, cantidad = 1)))
        assertEquals(1, r.piezas.size)
        assertEquals(listOf(1), r.faltantes)
    }

    @Test
    fun `textoDeFaltantes une varios nombres y se calla si no falta nada`() {
        val partes = listOf(cafe, cafes)
        assertEquals("Agrega Café y Cafés para usar el premio", textoDeFaltantes(partes, listOf(0, 1)))
        assertEquals("", textoDeFaltantes(partes, emptyList()))
    }

    // MARK: - Lo que la caja NO puede ver: no declara faltante por su cuenta

    @Test
    fun `con la foto omitida y sin coincidir por categoria la parte queda en duda, no falta`() {
        val sinFoto = cafes.copy(productIds = null)
        val r = elegirPiezas(listOf(sinFoto), listOf(renglon("r1", "p-pan", "c-panes", precio = 9000)))
        assertEquals(emptyList<Int>(), r.faltantes)
        assertEquals(listOf(0), r.dudosas)
        assertEquals(0, r.totalCents)
    }

    @Test
    fun `C5 con la foto omitida un cafe de la categoria no es pieza definitiva - la parte queda en duda`() {
        // El SERVIDOR puede ver otro candidato elegible (de $60) que la caja no ve: estimar $45 daría un 409 de «monto cambiado».
        val sinFoto = cafes.copy(productIds = null)
        val r = elegirPiezas(listOf(sinFoto), listOf(renglon("r1", "p-latte", "c-cafes", precio = 4500)))
        assertEquals(emptyList<PiezaDelPremio>(), r.piezas)
        assertEquals(emptyList<Int>(), r.faltantes)
        assertEquals(listOf(0), r.dudosas)
        assertEquals("sin monto estimado", 0, r.totalCents)
    }

    @Test
    fun `un producto sin categoria en la caja deja la parte de categoria en duda, no falta`() {
        // La caja no sabe de qué categoría es: el SERVIDOR sí (la categoría de hoy). No se declara faltante.
        val r = elegirPiezas(listOf(cafes), listOf(renglon("r1", "p-latte", categoria = null, precio = 6000)))
        assertEquals(emptyList<Int>(), r.faltantes)
        assertEquals(listOf(0), r.dudosas)
    }

    @Test
    fun `un producto exacto no depende de la categoria - sin el producto sigue faltando`() {
        val r = elegirPiezas(listOf(cafe), listOf(renglon("r1", "p-pan", categoria = null, precio = 9000)))
        assertEquals(listOf(0), r.faltantes)
        assertEquals(emptyList<Int>(), r.dudosas)
    }

    @Test
    fun `una cuenta vacia dice que agregar`() {
        val r = elegirPiezas(listOf(cafe), emptyList())
        assertEquals(listOf(0), r.faltantes)
    }

    @Test
    fun `un tipo de parte que esta version no conoce no se declara faltante`() {
        val combo = ParteDelPremio(tipo = "COMBO", nombre = "Combo")
        val r = elegirPiezas(listOf(combo), listOf(renglon("r1", "p-cafe", precio = 4500)))
        assertEquals(emptyList<Int>(), r.faltantes)
        assertEquals(listOf(0), r.dudosas)
    }

    // MARK: - ventaCalifica (qué da sello)

    private val reglaDeCafe = ReglaDeSello(productIds = listOf("p-cafe"), categoryIds = listOf("c-panes"), categoryProductIds = listOf("p-concha"))

    @Test
    fun `sin regla o con la regla vacia toda venta suma`() {
        val venta = listOf(renglon("r1", "p-otra", "c-otra", precio = 1000))
        assertTrue(ventaCalifica(null, venta))
        assertTrue(ventaCalifica(ReglaDeSello(), venta))
    }

    @Test
    fun `con regla suma si algun renglon coincide por producto, categoria o foto`() {
        assertTrue(ventaCalifica(reglaDeCafe, listOf(renglon("r1", "p-cafe", "c-x", precio = 1000))))
        assertTrue(ventaCalifica(reglaDeCafe, listOf(renglon("r1", "p-bolillo", "c-panes", precio = 1000))))
        assertTrue(ventaCalifica(reglaDeCafe, listOf(renglon("r1", "p-concha", "c-movida", precio = 1000))))
    }

    @Test
    fun `con regla que no coincide la venta no suma`() {
        assertFalse(ventaCalifica(reglaDeCafe, listOf(renglon("r1", "p-otra", "c-otra", precio = 1000))))
        // Un importe libre no es producto: no suma.
        assertFalse(ventaCalifica(reglaDeCafe, listOf(renglon("r1", precio = 1000))))
    }

    @Test
    fun `lo que no cobra nada no da sello - una cortesia no cuenta`() {
        assertFalse(ventaCalifica(reglaDeCafe, listOf(renglon("r1", "p-cafe", "c-x", precio = 4500, cortesia = true))))
    }

    @Test
    fun `una cuenta vacia no se decide - se escanea antes de agregar productos`() {
        assertTrue(ventaCalifica(reglaDeCafe, emptyList()))
    }

    @Test
    fun `si la caja no puede ver algo no dice que no suma`() {
        // La foto de las categorías pasó de 500 y se omitió: sin coincidir por los otros campos, no se niega el sello.
        val sinFoto = reglaDeCafe.copy(categoryProductIds = null)
        assertTrue(ventaCalifica(sinFoto, listOf(renglon("r1", "p-otra", "c-otra", precio = 1000))))
        // Un producto sin categoría en la caja podría ser de «c-panes» para el servidor.
        assertTrue(ventaCalifica(reglaDeCafe, listOf(renglon("r1", "p-otra", categoria = null, precio = 1000))))
        // Pero un producto que SÍ coincide por su id sigue sumando aunque la foto falte.
        assertTrue(ventaCalifica(sinFoto, listOf(renglon("r1", "p-cafe", "c-x", precio = 1000))))
    }

    // MARK: - Ronda 1 · C7: no prometer el sello si el premio puede dejar en $0 lo único que da sello

    private val reglaDeCafeSolo = ReglaDeSello(productIds = listOf("p-cafe"))
    private val premioCafeGratis = com.avoqado.pos.loyalty.data.PremioPorAplicar(
        id = "rw1", etiqueta = "Café gratis", tipo = "FREE_PRODUCT", valor = null, partes = listOf(cafe),
    )

    @Test
    fun `C7 el cafe que da sello es el que queda gratis - no se promete el sello`() {
        val cuenta = listOf(renglon("r1", "p-cafe", precio = 4500), renglon("r2", "p-pan", precio = 2000))
        assertTrue(puedeDejarSinSello(reglaDeCafeSolo, cuenta, premioCafeGratis, descuento = null, descuentoCents = 0))
    }

    @Test
    fun `C7 si queda algo que da sello cobrado el sello se sigue prometiendo`() {
        // Dos cafés: uno queda gratis y el otro sigue cobrando.
        val dosCafes = listOf(renglon("r1", "p-cafe", precio = 4500, cantidad = 2), renglon("r2", "p-pan", precio = 2000))
        assertFalse(puedeDejarSinSello(reglaDeCafeSolo, dosCafes, premioCafeGratis, null, 0))
        // El premio regala el pan, no el café que da sello.
        val premioPan = premioCafeGratis.copy(partes = listOf(ParteDelPremio("PRODUCTO", productId = "p-pan", nombre = "Pan")))
        val cuenta = listOf(renglon("r1", "p-cafe", precio = 4500), renglon("r2", "p-pan", precio = 2000))
        assertFalse(puedeDejarSinSello(reglaDeCafeSolo, cuenta, premioPan, null, 0))
        // Sin premio ni descuento nada que avisar; sin regla tampoco mientras el pan siga cobrando (D4).
        assertFalse(puedeDejarSinSello(reglaDeCafeSolo, cuenta, null, null, 0))
        assertFalse(puedeDejarSinSello(null, cuenta, premioCafeGratis, null, 0))
    }

    @Test
    fun `C7 un premio por confirmar sobre una sola pieza que da sello tampoco promete`() {
        // Foto omitida: la caja no sabe qué pieza regalará el SERVIDOR; el único café que da sello podría ser esa.
        val porConfirmar = premioCafeGratis.copy(partes = listOf(ParteDelPremio("CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = null)))
        val cuenta = listOf(renglon("r1", "p-cafe", "c-cafes", precio = 4500), renglon("r2", "p-pan", precio = 2000))
        assertTrue(puedeDejarSinSello(reglaDeCafeSolo, cuenta, porConfirmar, null, 0))
    }

    @Test
    fun `C7 un descuento de la cuenta que cubre todo tambien puede dejar sin sello`() {
        val cuenta = listOf(renglon("r1", "p-cafe", precio = 4500), renglon("r2", "p-pan", precio = 2000))
        val todo = com.avoqado.pos.pos.data.model.Discount(id = "d", name = "100", value = 100.0)
        assertTrue(puedeDejarSinSello(reglaDeCafeSolo, cuenta, null, todo, descuentoCents = 6500))
        val diez = com.avoqado.pos.pos.data.model.Discount(id = "d", name = "10", value = 10.0)
        assertFalse(puedeDejarSinSello(reglaDeCafeSolo, cuenta, null, diez, descuentoCents = 650))
        // Dirigido sólo al café: puede dejarlo en $0.
        val alCafe = com.avoqado.pos.pos.data.model.Discount(id = "d", name = "café", value = 100.0, scope = "ITEM", targetItemIds = listOf("r1"))
        assertTrue(puedeDejarSinSello(reglaDeCafeSolo, cuenta, null, alCafe, descuentoCents = 4500))
    }

    @Test
    fun `D5 en un empate de piezas si una puede dejar sin sello lo unico que lo da no se promete`() {
        // Café y té de $40 empatados para el premio; sólo el café da sello. La caja elegiría uno por su id, pero el SERVIDOR desempata
        // por el id de SU renglón: pudo regalar el café.
        val cuenta = listOf(renglon("r2", "p-cafe", "c-bebidas", precio = 4000), renglon("r1", "p-te", "c-bebidas", precio = 4000))
        val bebidas = com.avoqado.pos.loyalty.data.PremioPorAplicar(
            id = "rw1", etiqueta = "Una bebida", tipo = "FREE_PRODUCT", valor = null,
            partes = listOf(ParteDelPremio("CATEGORIA", categoryId = "c-bebidas", nombre = "Bebidas", productIds = listOf("p-cafe", "p-te"))),
        )
        assertTrue(puedeDejarSinSello(reglaDeCafeSolo, cuenta, bebidas, descuento = null, descuentoCents = 0))
        // Sin partes («lo más caro») con el mismo empate, y el té primero en la lista.
        val generico = bebidas.copy(partes = null)
        val teAntes = listOf(renglon("r1", "p-te", "c-bebidas", precio = 4000), renglon("r2", "p-cafe", "c-bebidas", precio = 4000))
        assertTrue(puedeDejarSinSello(reglaDeCafeSolo, teAntes, generico, null, 0))
        // Sin empate (el té vale más) el regalo es el té y el café que da sello se queda cobrando: el sello se sigue prometiendo.
        val sinEmpate = listOf(renglon("r2", "p-cafe", "c-bebidas", precio = 4000), renglon("r1", "p-te", "c-bebidas", precio = 6000))
        assertFalse(puedeDejarSinSello(reglaDeCafeSolo, sinEmpate, bebidas, null, 0))
    }

    // MARK: - hz:797e1cc9:D4: el SERVIDOR (D3) no sella una venta que no cobra nada, haya o no regla de qué da sello

    private val todaLaCuenta = com.avoqado.pos.pos.data.model.Discount(id = "d", name = "100", value = 100.0)

    @Test
    fun `D4 sin regla un premio o un descuento que dejan la cuenta en 0 no prometen el sello`() {
        assertTrue(puedeDejarSinSello(null, listOf(renglon("r1", "p-cafe", precio = 4500)), premioCafeGratis, null, 0))
        val cuenta = listOf(renglon("r1", "p-cafe", precio = 4500), renglon("r2", "p-pan", precio = 2000))
        assertTrue(puedeDejarSinSello(null, cuenta, null, todaLaCuenta, descuentoCents = 6500))
        assertTrue(puedeDejarSinSello(ReglaDeSello(), cuenta, null, todaLaCuenta, descuentoCents = 6500))
        // Un importe del teclado también cobra: con el descuento que lo cubre, la venta queda en $0.
        assertTrue(puedeDejarSinSello(null, listOf(renglon("r1", precio = 5000)), null, todaLaCuenta, descuentoCents = 5000))
    }

    @Test
    fun `D4 sin regla si algo sigue cobrando el sello se promete`() {
        val cuenta = listOf(renglon("r1", "p-cafe", precio = 4500), renglon("r2", "p-pan", precio = 2000))
        assertFalse(puedeDejarSinSello(null, cuenta, premioCafeGratis, null, 0))
        val diez = com.avoqado.pos.pos.data.model.Discount(id = "d", name = "10", value = 10.0)
        assertFalse(puedeDejarSinSello(null, cuenta, null, diez, descuentoCents = 650))
        assertFalse(puedeDejarSinSello(null, cuenta, null, null, 0))
        // Una cuenta vacía (se escanea antes de agregar productos) no se decide.
        assertFalse(puedeDejarSinSello(null, emptyList(), premioCafeGratis, null, 0))
    }

    @Test
    fun `D4 una cuenta que ya no cobra nada no suma sello, con regla o sin ella`() {
        val cortesia = listOf(renglon("r1", "p-cafe", precio = 4500, cortesia = true))
        assertTrue(noCobraNada(cortesia, totalCents = 0))
        assertTrue(noCobraNada(listOf(renglon("r1", "p-cafe", precio = 4500)), totalCents = 0))
        assertFalse(noCobraNada(listOf(renglon("r1", "p-cafe", precio = 4500)), totalCents = 1))
        // Sin renglones todavía no hay venta que decidir.
        assertFalse(noCobraNada(emptyList(), totalCents = 0))
        assertTrue(puedeDejarSinSello(null, cortesia, null, null, 0))
        assertTrue(puedeDejarSinSello(reglaDeCafeSolo, cortesia, null, null, 0))
    }

    // MARK: - hz:797e1cc9:D4 · Codex r1: la frase del aviso del escaneo

    private val premioCombo = com.avoqado.pos.loyalty.data.PremioPorAplicar(
        id = "rw2", etiqueta = "Café y pan", tipo = "FREE_PRODUCT", valor = null,
        partes = listOf(cafe, ParteDelPremio(tipo = "PRODUCTO", productId = "p-pan", nombre = "Pan")),
    )
    private val premioDe50 = com.avoqado.pos.loyalty.data.PremioPorAplicar(
        id = "rw3", etiqueta = "$50 de descuento", tipo = "FIXED_AMOUNT", valor = 50.0, partes = emptyList(),
    )
    private val elDeLaClienta = com.avoqado.pos.pos.data.model.Discount(
        id = "d-cli", name = "Clienta frecuente", value = 50.0, type = "FIXED",
        source = com.avoqado.pos.pos.presentation.cart.DESCUENTO_DEL_CLIENTE_SOURCE,
    )

    private fun carrito(vararg items: CartItem, descuento: com.avoqado.pos.pos.data.model.Discount? = null) =
        com.avoqado.pos.pos.presentation.cart.CartState(items = items.toList(), orderDiscount = descuento)

    @Test
    fun `D4 r1 1 con un combo la cuenta que ya esta en 0 dice que no suma sello`() {
        val enCero = carrito(renglon("r1", "p-flan", precio = 7000), descuento = todaLaCuenta)
        assertEquals(0, enCero.totalCents)
        assertEquals(TextosDelSello.ESTA_COMPRA_NO_SUMA, estaCompraAlEscanear(null, null, enCero, premioCombo, conCombo = true))
        // Un combo que no la deja en $0: lo sabe el SERVIDOR al cobrar, no se dice nada.
        assertNull(estaCompraAlEscanear(null, null, carrito(renglon("r1", "p-flan", precio = 7000)), premioCombo, conCombo = true))
    }

    @Test
    fun `D4 r1 2 el premio quita el descuento de la clienta - la venta sigue cobrando y se promete el sello`() {
        val cuenta = carrito(renglon("r1", "p-flan", precio = 10000), descuento = elDeLaClienta)
        assertEquals("premisa: el descuento de la clienta es de $50", 5000, cuenta.orderDiscountCents)
        assertEquals(TextosDelSello.ESTA_COMPRA_SUMA, estaCompraAlEscanear(null, null, cuenta, premioDe50, conCombo = false))
        // Un descuento de la cuenta que NO es de la clienta sí se suma con el premio: $50 + $50 dejan en $0.
        val otro = carrito(renglon("r1", "p-flan", precio = 10000), descuento = elDeLaClienta.copy(source = null))
        assertNull(estaCompraAlEscanear(null, null, otro, premioDe50, conCombo = false))
    }

    @Test
    fun `D4 r1 2 un premio no rebaja Otro importe - se promete el sello`() {
        val importe = carrito(renglon("r1", precio = 5000))
        assertEquals(TextosDelSello.ESTA_COMPRA_SUMA, estaCompraAlEscanear(null, null, importe, premioDe50, conCombo = false))
    }

    @Test
    fun `D4 r4 con un premio ya aplicado el aviso no afirma nada que dependa de el`() {
        // El premio aplicado deja la cuenta en $0, pero es un estimado: otra caja, un reembolso o una versión nueva lo cambian.
        val conPremio = com.avoqado.pos.pos.presentation.cart.CartState(
            items = listOf(renglon("r1", "p-cafe", precio = 4500)), pendingStampReward = premioCafeGratis,
        )
        assertEquals("premisa: el premio aplicado deja la cuenta en $0", 0, conPremio.totalCents)
        assertNull(estaCompraAlEscanear(null, null, conPremio, null, conCombo = false))
        // Lo que la cuenta ya no cobra SIN el premio (descuento de toda la cuenta) sí se dice.
        val conDescuento = conPremio.copy(orderDiscount = todaLaCuenta)
        assertEquals(TextosDelSello.ESTA_COMPRA_NO_SUMA, estaCompraAlEscanear(null, null, conDescuento, null, conCombo = false))
        // Si el premio no puede dejarla en $0 (café y pan), se promete como siempre.
        val conPan = conPremio.copy(items = conPremio.items + renglon("r2", "p-pan", precio = 2000))
        assertEquals(TextosDelSello.ESTA_COMPRA_SUMA, estaCompraAlEscanear(null, null, conPan, null, conCombo = false))
    }

    @Test
    fun `D4 r5 1 un premio ofrecido no tapa al cafe gratis ya aplicado`() {
        val conPremio = com.avoqado.pos.pos.presentation.cart.CartState(
            items = listOf(renglon("r1", "p-cafe", precio = 4500)), pendingStampReward = premioCafeGratis,
        )
        val diezPorCiento = premioDe50.copy(id = "rw4", etiqueta = "10 %", tipo = "PERCENTAGE", valor = 10.0)
        assertNull(estaCompraAlEscanear(null, null, conPremio, diezPorCiento, conCombo = false))
        assertNull(estaCompraAlEscanear(null, reglaDeCafeSolo, conPremio, diezPorCiento, conCombo = false))
    }

    @Test
    fun `D4 r5 2 descuento fijo mas cafe gratis aplicado que juntos dejan 0 no prometen nada`() {
        val dosCafes = com.avoqado.pos.pos.presentation.cart.CartState(
            items = listOf(renglon("r1", "p-cafe", precio = 5000), renglon("r2", "p-cafe", precio = 5000)),
            pendingStampReward = premioCafeGratis,
            orderDiscount = elDeLaClienta.copy(source = null),
        )
        assertEquals("premisa: juntos dejan la cuenta en $0", 0, dosCafes.totalCents)
        assertNull(estaCompraAlEscanear(null, reglaDeCafeSolo, dosCafes, null, conCombo = false))
        assertNull(estaCompraAlEscanear(null, null, dosCafes, null, conCombo = false))
    }

    @Test
    fun `D4 r5 3 el 0 del descuento de la clienta no se afirma si el premio ofrecido lo reemplaza`() {
        val cuenta = carrito(renglon("r1", "p-flan", precio = 5000), descuento = elDeLaClienta)
        assertEquals("premisa: el descuento de la clienta la deja en $0", 0, cuenta.totalCents)
        val premioDe10 = premioDe50.copy(etiqueta = "$10 de descuento", valor = 10.0)
        assertNull(estaCompraAlEscanear(null, null, cuenta, premioDe10, conCombo = false))
        // Sin premio que ofrecer, el $0 es de la cuenta y sí se dice.
        assertEquals(TextosDelSello.ESTA_COMPRA_NO_SUMA, estaCompraAlEscanear(null, null, cuenta, null, conCombo = false))
    }

    @Test
    fun `D4 r5 4 sin red el renglon del sello no cree en un premio que el servidor no confirmo`() {
        val cafe = listOf(renglon("r1", "p-cafe", precio = 5000))
        // El SERVIDOR rechazó el premio al crear la orden (0) y la caja cobró $50: no se afirma «no suma».
        assertNull(renglonDelSelloSinRed(cafe, totalCents = 0, premioCents = 5000, premioConfirmadoCents = 0, cobradoCents = 5000))
        // No se sabe (la orden no subió): tampoco.
        assertNull(renglonDelSelloSinRed(cafe, totalCents = 0, premioCents = 5000, premioConfirmadoCents = null, cobradoCents = 0))
        // Confirmado, o sin premio: la cuenta no cobra nada.
        assertEquals(RenglonDelSello.NO_SUMA_SELLO, renglonDelSelloSinRed(cafe, 0, 5000, premioConfirmadoCents = 5000, cobradoCents = 0))
        assertEquals(RenglonDelSello.NO_SUMA_SELLO, renglonDelSelloSinRed(cafe, 0, 0, null, cobradoCents = 0))
        assertEquals(RenglonDelSello.SE_SUMA_AL_SINCRONIZAR, renglonDelSelloSinRed(cafe, 5000, 0, null, cobradoCents = 5000))
    }

    @Test
    fun `D4 r6 1 el premio ofrecido no tapa al aplicado aunque la cuenta siga cobrando`() {
        // Café gratis aplicado; se agrega un pan y el escaneo ofrece «Pan gratis». Si la CAJERA cierra la ventana, el café sale gratis y,
        // con «sólo el café da sello», no hay sello.
        val cuenta = com.avoqado.pos.pos.presentation.cart.CartState(
            items = listOf(renglon("r1", "p-cafe", precio = 5000), renglon("r2", "p-pan", precio = 2000)),
            pendingStampReward = premioCafeGratis,
        )
        val panGratis = premioCafeGratis.copy(id = "rw5", etiqueta = "Pan gratis",
            partes = listOf(ParteDelPremio(tipo = "PRODUCTO", productId = "p-pan", nombre = "Pan")))
        assertNull(estaCompraAlEscanear(null, reglaDeCafeSolo, cuenta, panGratis, conCombo = false))
    }

    @Test
    fun `D4 r6 2 sin red el renglon sale de lo que se encolo y no del carrito`() {
        val producto = listOf(renglon("r1", "p-flan", precio = 10000))
        // El carrito estimó $50 (cupón al 50 %), el SERVIDOR dejó la orden en $0 y se encoló un cobro de $0: no se promete el sello.
        assertNull(renglonDelSelloSinRed(producto, totalCents = 5000, premioCents = 0, premioConfirmadoCents = null, cobradoCents = 0))
    }

    @Test
    fun `D4 r6 3 la cortesia que deja la cuenta en 0 se dice aunque haya descuento de la clienta y premio ofrecido`() {
        val cuenta = carrito(renglon("r1", "p-flan", precio = 5000, cortesia = true), descuento = elDeLaClienta)
        assertEquals("premisa: la cortesía la deja en $0", 0, cuenta.totalCents)
        val premioDe10 = premioDe50.copy(etiqueta = "$10 de descuento", valor = 10.0)
        assertEquals(TextosDelSello.ESTA_COMPRA_NO_SUMA, estaCompraAlEscanear(null, null, cuenta, premioDe10, conCombo = false))
    }

    @Test
    fun `D4 r7 2 el cafe gratis ofrecido y un descuento fijo que juntos dejan 0 no prometen el sello`() {
        val dosCafes = carrito(
            renglon("r1", "p-cafe", precio = 5000), renglon("r2", "p-cafe", precio = 5000),
            descuento = elDeLaClienta.copy(source = null),
        )
        assertEquals("premisa: el descuento fijo deja $50", 5000, dosCafes.totalCents)
        assertNull(estaCompraAlEscanear(null, reglaDeCafeSolo, dosCafes, premioCafeGratis, conCombo = false))
        assertNull(estaCompraAlEscanear(null, null, dosCafes, premioCafeGratis, conCombo = false))
        // Sin el descuento, el otro café sigue cobrando y se promete.
        val sinDescuento = dosCafes.copy(orderDiscount = null)
        assertEquals(TextosDelSello.ESTA_COMPRA_SUMA, estaCompraAlEscanear(null, reglaDeCafeSolo, sinDescuento, premioCafeGratis, conCombo = false))
    }

    @Test
    fun `D4 r8 cafe gratis ofrecido sobre un 2x1 con descuento no promete el sello`() {
        // La caja ve los cafés del 2×1 a $25; el SERVIDOR regala al precio de lista ($50) hasta lo que falte: puede quedar en $0.
        val dosPorUno = carrito(
            renglon("r1", "p-cafe", precio = 2500).copy(promotionInstanceId = "promo-1"),
            renglon("r2", "p-cafe", precio = 2500).copy(promotionInstanceId = "promo-1"),
            descuento = elDeLaClienta.copy(source = null, value = 10.0),
        )
        assertEquals("premisa: quedan $40", 4000, dosPorUno.totalCents)
        assertNull(estaCompraAlEscanear(null, reglaDeCafeSolo, dosPorUno, premioCafeGratis, conCombo = false))
        assertNull(estaCompraAlEscanear(null, null, dosPorUno, premioCafeGratis, conCombo = false))
    }

    @Test
    fun `D4 r9 sin la foto de la categoria la cuenta que puede quedar en 0 tampoco promete el sello`() {
        // La regla da sello por categoría pero su foto pasó de 500 productos (null) y el café se movió a «Temporada»: la caja no lo
        // reconoce, `ventaCalifica` da el beneficio de la duda y el 2×1 con «Café gratis» puede quedar en $0.
        val porCategoria = ReglaDeSello(categoryIds = listOf("c-bebidas"), categoryProductIds = null)
        val dosPorUno = carrito(
            renglon("r1", "p-cafe", "c-temporada", precio = 2500).copy(promotionInstanceId = "promo-1"),
            renglon("r2", "p-cafe", "c-temporada", precio = 2500).copy(promotionInstanceId = "promo-1"),
        )
        assertTrue("premisa: la caja le da el beneficio de la duda", ventaCalifica(porCategoria, dosPorUno.items))
        assertNull(estaCompraAlEscanear(null, porCategoria, dosPorUno, premioCafeGratis, conCombo = false))
    }

    @Test
    fun `D4 el cafe gratis que deja la cuenta en 0 sin regla no promete el sello`() {
        val soloCafe = carrito(renglon("r1", "p-cafe", precio = 4500))
        assertNull(estaCompraAlEscanear(null, null, soloCafe, premioCafeGratis, conCombo = false))
        val conPan = carrito(renglon("r1", "p-cafe", precio = 4500), renglon("r2", "p-pan", precio = 2000))
        assertEquals(TextosDelSello.ESTA_COMPRA_SUMA, estaCompraAlEscanear(null, null, conPan, premioCafeGratis, conCombo = false))
    }

    // MARK: - El contrato del escaneo

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `el escaneo trae las partes, la regla y el total de premios`() {
        val r = json.decodeFromString<WalletScanResponse>(
            """{"found":true,"stampsEarned":2,"stampsRequired":7,
              "rewardsToClaim":[
                {"id":"rw1","rewardLabel":"Café gratis","rewardType":"FREE_PRODUCT","rewardValue":null,
                 "parts":[{"tipo":"PRODUCTO","productId":"p-cafe","nombre":"Café"}]},
                {"id":"rw2","rewardLabel":"Un pan","rewardType":"FREE_PRODUCT","rewardValue":null,
                 "parts":[{"tipo":"CATEGORIA","categoryId":"c-panes","nombre":"Panes","productIds":null}]},
                {"id":"rw3","rewardLabel":"Roto","rewardType":"FREE_PRODUCT","rewardValue":null,"partsUnreadable":true}],
              "pendingRewardsTotal":3,
              "earnRule":{"productIds":["p-cafe"],"categoryIds":[],"categoryProductIds":null}}""",
        )
        assertEquals(ParteDelPremio("PRODUCTO", productId = "p-cafe", nombre = "Café"), r.rewardsToClaim[0].parts!!.single())
        assertNull("foto omitida = null, no lista vacía", r.rewardsToClaim[1].parts!!.single().productIds)
        assertTrue(r.rewardsToClaim[2].partsUnreadable == true)
        assertNull(r.rewardsToClaim[2].parts)
        assertEquals(3, r.pendingRewardsTotal)
        assertEquals(ReglaDeSello(productIds = listOf("p-cafe"), categoryIds = emptyList(), categoryProductIds = null), r.earnRule)
    }

    @Test
    fun `C8 una parte mal formada no tumba el escaneo - ese premio se trata como ilegible y los demas siguen`() {
        val r = json.decodeFromString<WalletScanResponse>(
            """{"found":true,"customer":{"id":"c1","firstName":"Ana"},"stampsEarned":2,"stampsRequired":7,
              "rewardsToClaim":[
                {"id":"rw-roto","rewardLabel":"Roto","rewardType":"FREE_PRODUCT",
                 "parts":[{"tipo":"PRODUCTO","productId":"p-cafe"}]},
                {"id":"rw-ok","rewardLabel":"Café gratis","rewardType":"FREE_PRODUCT",
                 "parts":[{"tipo":"PRODUCTO","productId":"p-cafe","nombre":"Café"}]}]}""",
        )
        assertEquals("Ana", r.customer?.firstName)
        assertEquals(2, r.rewardsToClaim.size)
        val cuenta = listOf(renglon("r1", "p-cafe", precio = 4500))
        assertEquals("rw-ok", com.avoqado.pos.loyalty.data.premioParaOfrecer(r.rewardsToClaim, cuenta)?.id)
        assertNull("si sólo queda el roto, no se ofrece", com.avoqado.pos.loyalty.data.premioParaOfrecer(r.rewardsToClaim.take(1), cuenta))
    }

    @Test
    fun `un servidor sin los campos nuevos se lee como siempre`() {
        val r = json.decodeFromString<WalletScanResponse>(
            """{"found":true,"stampsEarned":2,"stampsRequired":7,
              "rewardsToClaim":[{"id":"rw1","rewardLabel":"Café gratis","rewardType":"FREE_PRODUCT"}]}""",
        )
        assertNull(r.rewardsToClaim.single().parts)
        assertNull(r.rewardsToClaim.single().partsUnreadable)
        assertNull(r.earnRule)
        assertNull(r.pendingRewardsTotal)
    }

    // MARK: - Rumbo A (hz:ca384958:D3): el combo lo cotiza el SERVIDOR; aquí sólo se reconoce y se nombra

    @Test
    fun `esCombo es mas de una parte y unirNombres arma la lista`() {
        val cafe = ParteDelPremio("PRODUCTO", productId = "p-cafe", nombre = "Café")
        assertFalse(esCombo(null))
        assertFalse(esCombo(listOf(cafe)))
        assertTrue(esCombo(listOf(cafe, cafe)))
        assertEquals("", unirNombres(emptyList()))
        assertEquals("Café", unirNombres(listOf("Café")))
        assertEquals("Café y Pan", unirNombres(listOf("Café", "Pan")))
        assertEquals("Té, Café y Pan", unirNombres(listOf("Té", "Café", "Pan")))
    }
}
