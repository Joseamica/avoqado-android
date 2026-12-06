package com.avoqado.pos.pos.data.model

import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.model.OrderData
import com.avoqado.pos.pos.presentation.cart.CartState
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🔴 DINERO — «se cobra el precio que vio el cliente» (17-oct-2026), la parte pura de la caja: corregir por identidad de línea,
 * decirlo con las palabras exactas de iOS y no recalcular el descuento de cuenta que ya viajó. Literales idénticos a
 * `PrecioQueVioElClienteTests.swift` (Task 12).
 */
class PrecioQueVioElClienteTest {

    private fun linea(id: String, precio: Int) =
        CartItem(id = id, type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = precio, catalogAt = "2026-10-17T15:00:00.000Z")

    private fun cambio(id: String?, de: Int, a: Int) = CambioDePrecio(id, "p1", "Café", "2026-10-17T15:00:00.000Z", de, a)

    private val diezPorCiento = Discount(id = "d10", name = "Diez", value = 10.0, type = "PERCENTAGE", scope = "ORDER")

    // MARK: - Corregir y decir

    @Test fun `corrige sólo la línea que nombró el servidor`() {
        val items = listOf(linea("e1", 4500), linea("e2", 4500))
        val r = aplicarCambiosDePrecio(items, listOf(cambio("e1", 4500, 5000)))
        assertEquals(listOf(5000, 4500), r.map { it.unitPrice })
        assertEquals(items[1], r[1])
    }

    @Test fun `una línea que no es de producto no se corrige aunque se llame igual`() {
        val importe = CartItem(id = "e1", type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = 4500)
        assertEquals(listOf(importe), aplicarCambiosDePrecio(listOf(importe), listOf(cambio("e1", 4500, 5000))))
    }

    @Test fun `bajó`() = assertEquals("Café bajó de precio: ahora cuesta \$45.00.", avisoDeCambioDePrecio(listOf(cambio("e1", 5000, 4500))))

    @Test fun `bajó con el efectivo ya recibido`() = assertEquals(
        "Café bajó de precio: ahora cuesta \$45.00.\nDevuelve \$5.00 más de cambio.",
        avisoDeCambioDePrecio(listOf(cambio("e1", 5000, 4500)), cambioDeMasCents = 500),
    )

    @Test fun `subió y no se reconoce`() = assertEquals(
        "Café cambió de precio: ahora cuesta \$1,250.00.\nTotal nuevo: \$2,500.00.",
        avisoDeCambioDePrecio(listOf(cambio("e1", 4500, 125000)), totalNuevoCents = 250000),
    )

    @Test fun `dos líneas del mismo cambio se dicen una vez`() =
        assertEquals(1, avisoDeCambioDePrecio(listOf(cambio("e1", 5000, 4500), cambio("e2", 5000, 4500))).lines().size)

    @Test fun `la huella es la misma que en iOS`() =
        assertEquals("1|4500|null|null|null|false", DescuentoCongelado.huella(linea("e1", 4500)))

    // MARK: - El descuento de cuenta que viajó

    @Test fun `el descuento de cuenta del 10 por ciento queda fijo al corregir`() {
        val antes = CartState(items = listOf(linea("e1", 10000)), orderDiscount = diezPorCiento)
        assertEquals(1000, antes.orderDiscountCents)

        val corregido = antes.conPreciosDelServidor(listOf(cambio("e1", 10000, 8000)))

        assertEquals(8000, corregido.items.single().unitPrice)
        assertEquals("el monto que viajó, no el 10 % de 80", 1000, corregido.orderDiscountCents)
        assertEquals(7000, corregido.totalCents)
    }

    @Test fun `sin cambios no se congela nada`() {
        val antes = CartState(items = listOf(linea("e1", 10000)), orderDiscount = diezPorCiento)
        val igual = antes.conPreciosDelServidor(emptyList())
        assertSame(antes, igual)
        val dos = igual.copy(items = listOf(igual.items.single().copy(quantity = 2)))
        assertEquals(2000, dos.orderDiscountCents)
    }

    @Test fun `editar la venta suelta el congelado, pagar una parte no`() {
        val corregido = CartState(items = listOf(linea("e1", 5000), linea("e2", 5000)), orderDiscount = diezPorCiento)
            .conPreciosDelServidor(listOf(cambio("e1", 5000, 4500), cambio("e2", 5000, 4500)))
        assertEquals(1000, corregido.orderDiscountCents)

        val sinE1 = corregido.copy(items = corregido.items.filter { it.id == "e2" })
        assertEquals("pago parcial: lo que queda sigue siendo esa venta", 1000, sinE1.orderDiscountCents)
        assertEquals(3500, sinE1.totalCents)

        val e2Doble = sinE1.copy(items = listOf(sinE1.items.single().copy(quantity = 2)))
        assertEquals("editar vuelve al 10 % del neto", 900, e2Doble.orderDiscountCents)

        val otraLineaCara = corregido.copy(items = corregido.items + linea("e3", 11000))
        assertEquals("una línea nueva vuelve al 10 %", 2000, otraLineaCara.orderDiscountCents)
    }

    @Test fun `un 409 no congela - el 10 por ciento de 100 que sube a 125 cobra 112 con 50`() {
        val corregido = CartState(items = listOf(linea("e1", 10000)), orderDiscount = diezPorCiento)
            .conPreciosDelServidor(listOf(cambio("e1", 10000, 12500)), congelar = false)
        assertNull(corregido.descuentoDeCuentaCongelado)
        assertEquals(1250, corregido.orderDiscountCents)
        assertEquals(11250, corregido.totalCents)
    }

    @Test fun `una cortesía con un 409 sigue en cero`() {
        val cortesia = Discount(id = "cortesia_1", name = "Cortesía", value = 100.0, type = "PERCENTAGE", scope = "ORDER")
        val corregido = CartState(items = listOf(linea("e1", 10000)), orderDiscount = cortesia)
            .conPreciosDelServidor(listOf(cambio("e1", 10000, 12500)), congelar = false)
        assertEquals(12500, corregido.orderDiscountCents)
        assertEquals(0, corregido.totalCents)
    }

    @Test fun `un 201 que baja congela y una segunda corrección vuelve a sellar el mismo monto`() {
        val primera = CartState(items = listOf(linea("e1", 10000)), orderDiscount = diezPorCiento)
            .conPreciosDelServidor(listOf(cambio("e1", 10000, 8000)))
        assertEquals(1000, primera.descuentoDeCuentaCongelado?.cents)

        val segunda = primera.conPreciosDelServidor(listOf(cambio("e1", 8000, 7000)))

        assertEquals(1000, segunda.descuentoDeCuentaCongelado?.cents)
        assertTrue("sellado con las líneas ya corregidas", segunda.descuentoDeCuentaCongelado!!.vigentePara(segunda.items))
        assertEquals(1000, segunda.orderDiscountCents)
        assertEquals(6000, segunda.totalCents)
    }

    @Test fun `quitar el descuento de cuenta no deja el congelado cobrando`() {
        val corregido = CartState(items = listOf(linea("e1", 10000)), orderDiscount = diezPorCiento)
            .conPreciosDelServidor(listOf(cambio("e1", 10000, 8000)))
        assertEquals(0, corregido.copy(orderDiscount = null).orderDiscountCents)
    }

    // MARK: - El renglón del descuento dice lo que se cobra

    @Test fun `el renglón del descuento dice lo que se cobra`() {
        val corregido = CartState(items = listOf(linea("e1", 10000)), orderDiscount = diezPorCiento)
            .conPreciosDelServidor(listOf(cambio("e1", 10000, 8000)))
        assertEquals("\$10.00", corregido.orderDiscountDisplay)
        assertEquals("\$16.00", corregido.copy(items = listOf(corregido.items.single().copy(quantity = 2))).orderDiscountDisplay)
    }

    @Test fun `con descuento de artículo y de cuenta los renglones suman lo descontado`() {
        val conDescuentoDeLinea = linea("e1", 10000).copy(itemDiscountId = "dl", itemDiscountType = "PERCENTAGE", itemDiscountValue = 10.0)
        val corregido = CartState(items = listOf(conDescuentoDeLinea), orderDiscount = diezPorCiento)
            .conPreciosDelServidor(listOf(cambio("e1", 10000, 8000)))

        assertEquals("\$8.00", corregido.itemDiscountDisplay)
        assertEquals("el de cuenta que viajó (10 % de 90)", "\$9.00", corregido.orderDiscountDisplay)
        assertEquals(corregido.subtotalCents - corregido.totalCents, corregido.itemDiscountCents + corregido.orderDiscountCents)
        assertEquals(6300, corregido.totalCents)
    }

    // MARK: - Lo que dice el servidor

    @Test fun `el 409 estructurado trae los cambios, un 409 cualquiera no`() {
        val cambios = """{"externalId":"e1","productId":"p1","productName":"Café","catalogAt":"2026-10-17T15:00:00.000Z",
            "displayedUnitPriceCents":4500,"unitPriceCents":5000}"""
        val estructurado = """{"message":"El precio de algunos productos cambió.","code":"ORDER_PRICE_CHANGED",
            "details":{"priceChanges":[$cambios,{"externalId":"e2","productName":"Sin producto"}]}}"""

        assertEquals(listOf(cambio("e1", 4500, 5000)), OrderRepository.leerCambiosDePrecio(estructurado))
        assertEquals(emptyList<CambioDePrecio>(), OrderRepository.leerCambiosDePrecio("""{"code":"ORDER_CANCELLED","details":{"priceChanges":[$cambios]}}"""))
        assertEquals(emptyList<CambioDePrecio>(), OrderRepository.leerCambiosDePrecio("""{"message":"Conflicto"}"""))
        assertEquals(emptyList<CambioDePrecio>(), OrderRepository.leerCambiosDePrecio("<html>proxy</html>"))
    }

    @Test fun `el 201 trae los cambios en la orden`() {
        val json = """{"id":"order-1","total":90,"priceChanges":[{"externalId":"e1","productId":"p1","productName":"Café",
            "catalogAt":null,"displayedUnitPriceCents":5000,"unitPriceCents":4500}]}"""
        val orden = Json { ignoreUnknownKeys = true }.decodeFromString(OrderData.serializer(), json)
        assertEquals(listOf(CambioDePrecio("e1", "p1", "Café", null, 5000, 4500)), orden.priceChanges)
        assertEquals(emptyList<CambioDePrecio>(), Json { ignoreUnknownKeys = true }.decodeFromString(OrderData.serializer(), """{"id":"o"}""").priceChanges)
    }

    // MARK: - Varias correcciones de la misma venta

    @Test fun `si el 409 y el 201 corrigen la misma línea se dice sólo el último`() {
        val acumulados = acumularCambiosDePrecio(acumularCambiosDePrecio(emptyList(), listOf(cambio("e1", 4500, 5000))), listOf(cambio("e1", 5000, 4800)))
        assertEquals(listOf(cambio("e1", 4500, 4800)), acumulados)
        assertEquals(
            "Café cambió de precio: ahora cuesta \$48.00.\nTotal nuevo: \$48.00.",
            avisoDePrecioDeLaCreacion(acumulados, totalNuevoCents = 4800, totalAntesCents = 4500),
        )
    }

    @Test fun `un cambio que se deshizo no se dice`() {
        val acumulados = acumularCambiosDePrecio(listOf(cambio("e1", 4500, 5000)), listOf(cambio("e1", 5000, 4500)))
        assertNull(avisoDePrecioDeLaCreacion(acumulados, totalNuevoCents = 4500, totalAntesCents = 4500))
    }

    @Test fun `un cambio que se deshizo con 10 por ciento de cuenta sólo dice el total nuevo`() {
        val inicio = CartState(items = listOf(linea("e1", 4500)), orderDiscount = diezPorCiento)
        assertEquals(4050, inicio.totalCents)
        val tras409 = inicio.conPreciosDelServidor(listOf(cambio("e1", 4500, 5000)), congelar = false)
        val tras201 = tras409.conPreciosDelServidor(listOf(cambio("e1", 5000, 4500)))
        assertEquals("el 201 congela el 10 % de 50 que viajó en el reintento", 4000, tras201.totalCents)

        val acumulados = acumularCambiosDePrecio(listOf(cambio("e1", 4500, 5000)), listOf(cambio("e1", 5000, 4500)))
        assertEquals("Total nuevo: \$40.00.", avisoDePrecioDeLaCreacion(acumulados, totalNuevoCents = tras201.totalCents, totalAntesCents = inicio.totalCents))
    }

    @Test fun `sin un 409 no hay total nuevo`() = assertEquals(
        "Café bajó de precio: ahora cuesta \$45.00.",
        avisoDePrecioDeLaCreacion(listOf(cambio("e1", 5000, 4500)), totalNuevoCents = 4500, totalAntesCents = null),
    )

    // MARK: - D7 B (hz:ca384958:D7): el 409 `ORDER_TOTAL_CHANGED` de una venta con premio

    private val totalCambiadoJson = """{"success":false,"message":"El total de la venta cambió.","code":"ORDER_TOTAL_CHANGED",
        "details":{"amountDue":40,"expectedTotal":50,"stampReward":{"applied":true,"discount":45},
        "discounts":[{"id":"d-pan","name":"Pan del día","type":"FIXED_AMOUNT","value":20,"maxDiscountAmount":null},{"id":"roto"}],
        "priceChanges":[{"externalId":"e1","productId":"p1","productName":"Café","displayedUnitPriceCents":5000,"unitPriceCents":4500}]}}"""

    @Test fun `D7 B se lee el 409 del total cambiado, en centavos`() {
        val t = OrderRepository.leerTotalCambiado(totalCambiadoJson)!!
        assertEquals(4000, t.amountDueCents)
        assertTrue(t.premioAplicado)
        assertEquals(4500, t.premioCents)
        assertNull(t.motivoDelPremio)
        assertEquals(listOf(DescuentoVigente("d-pan", "Pan del día", "FIXED_AMOUNT", 20.0, null)), t.descuentos)
        assertEquals(listOf(CambioDePrecio("e1", "p1", "Café", null, 5000, 4500)), t.cambiosDePrecio)
    }

    @Test fun `D7 B el premio que ya no aplica trae su motivo y no su monto`() {
        val t = OrderRepository.leerTotalCambiado(
            """{"code":"ORDER_TOTAL_CHANGED","details":{"amountDue":85.5,"stampReward":{"applied":false,"reason":"Este premio ya venció.","code":"X"}}}""",
        )!!
        assertEquals(8550, t.amountDueCents)
        assertEquals(false, t.premioAplicado)
        assertNull(t.premioCents)
        assertEquals("Este premio ya venció.", t.motivoDelPremio)
        assertEquals(emptyList<DescuentoVigente>(), t.descuentos)
    }

    @Test fun `D7 B otro código, un proxy o números ilegibles no son el 409 del total`() {
        assertNull(OrderRepository.leerTotalCambiado(totalCambiadoJson.replace("ORDER_TOTAL_CHANGED", "ORDER_PRICE_CHANGED")))
        assertNull(OrderRepository.leerTotalCambiado("<html>proxy</html>"))
        assertNull(OrderRepository.leerTotalCambiado("""{"code":"ORDER_TOTAL_CHANGED","details":{"stampReward":{"applied":true,"discount":45}}}"""))
        assertNull(OrderRepository.leerTotalCambiado("""{"code":"ORDER_TOTAL_CHANGED","details":{"amountDue":40}}"""))
        assertNull(OrderRepository.leerTotalCambiado("""{"code":"ORDER_TOTAL_CHANGED","details":{"amountDue":40,"stampReward":{"applied":true}}}"""))
        // El 409 del precio sigue leyéndose sólo como precio.
        assertEquals(emptyList<CambioDePrecio>(), OrderRepository.leerCambiosDePrecio(totalCambiadoJson))
    }

    @Test fun `D7 B el pedido con premio lleva el total que vio el cliente y sin premio nunca`() {
        fun cuerpo(premio: String?, total: Int?, cola: Boolean = false) = Json.parseToJsonElement(
            OrderRepository.buildCreateOrderPayload(
                request = com.avoqado.pos.payment.data.model.CreateOrderRequest(
                    items = emptyList(), subtotal = 0, total = 0, paymentMethod = "CASH", stampRewardExpectedTotal = total,
                ),
                staffId = "s1",
                stampRewardId = premio,
                stampRewardExpectedDiscount = 4500,
                isOfflineReplay = cola,
            ),
        ) as kotlinx.serialization.json.JsonObject
        assertEquals("5000", cuerpo("rw1", 5000)["stampRewardExpectedTotal"].toString())
        assertEquals("0", cuerpo("rw1", 0)["stampRewardExpectedTotal"].toString())
        assertNull(cuerpo("rw1", null)["stampRewardExpectedTotal"])
        assertNull(cuerpo(null, 5000)["stampRewardExpectedTotal"])
        assertNull("la venta que ya ocurrió (la cola) nunca se rechaza por total", cuerpo("rw1", 5000, cola = true)["stampRewardExpectedTotal"])
    }

    private fun conPremio(vararg items: CartItem) = CartState(
        items = items.toList(),
        pendingStampReward = com.avoqado.pos.loyalty.data.PremioPorAplicar(id = "rw1", etiqueta = "Café gratis", tipo = "FIXED_AMOUNT", valor = 5.0),
    )

    @Test fun `D7 el total viaja sólo con premio estimado, cobrado en el mostrador, sin promoción, con catalogAt y una vez por venta`() {
        assertEquals(10000, totalQueVioElCliente(conPremio(linea("cafe", 4500), linea("pan", 6000)), cobradoPorFuera = false))
        assertNull("«Ya pagó de otra forma» o un tipo que no abre el cajón", totalQueVioElCliente(conPremio(linea("cafe", 4500)), cobradoPorFuera = true))
        assertNull("sin premio", totalQueVioElCliente(CartState(items = listOf(linea("cafe", 4500))), cobradoPorFuera = false))
        val delCombo = linea("cafe", 4500).copy(promotionInstanceId = "pi1")
        assertNull("r7 #4: el combo o la promoción se queda como hoy", totalQueVioElCliente(conPremio(delCombo, linea("pan", 6000)), cobradoPorFuera = false))
        assertNull("r8 #5: un producto sin la hora del catálogo", totalQueVioElCliente(conPremio(linea("cafe", 4500).copy(catalogAt = null)), cobradoPorFuera = false))
        // Una sola revisión por venta (v13): mientras le quede un renglón del 409, no viaja; con otros renglones nada más, sí (r12 #4).
        val revisada = conPremio(linea("cafe", 4500), linea("pan", 6000)).copy(renglonesRevisados = setOf("cafe", "pan"))
        assertNull(totalQueVioElCliente(revisada, cobradoPorFuera = false))
        assertNull("quitar uno no la des-revisa", totalQueVioElCliente(revisada.copy(items = listOf(linea("pan", 6000), linea("te", 3000))), cobradoPorFuera = false))
        assertEquals("té $30 − premio $5", 2500, totalQueVioElCliente(revisada.copy(items = listOf(linea("te", 3000))), cobradoPorFuera = false))
    }

    private fun pan(descuento: String? = "d-pan", tipo: String = "FIXED_AMOUNT", valor: Double = 10.0) = CartItem(
        id = "pan", type = CartItemType.ProductItem("p-pan"), name = "Pan", unitPrice = 6000,
        itemDiscountId = descuento, itemDiscountType = tipo, itemDiscountValue = valor, itemDiscountName = "Pan del día",
    )

    @Test fun `D7 B cada renglón toma la definición vigente de su descuento y se dice qué producto cambió`() {
        val cafe = linea("cafe", 4500)
        val (items, cambiados) = conDescuentosVigentes(listOf(cafe, pan()), listOf(DescuentoVigente("d-pan", "Pan del día", "FIXED_AMOUNT", 20.0, null)))
        assertSame(cafe, items[0])
        assertEquals(2000, items[1].itemDiscountCents)
        assertEquals(listOf("Pan"), cambiados)
        // La misma definición: no cambió nada que decir.
        val (_, igual) = conDescuentosVigentes(listOf(pan()), listOf(DescuentoVigente("d-pan", null, "FIXED_AMOUNT", 10.0, null)))
        assertEquals(emptyList<String>(), igual)
    }

    @Test fun `D7 el aviso nombra precios y descuentos, el premio sólo si se revisa, y el total del carrito`() {
        assertEquals("El descuento de Pan cambió.\nTotal nuevo: \$40.00.", avisoDelTotalNuevo(emptyList(), listOf("Pan"), false, 5000, 4000))
        assertEquals(
            "Cambiaron los descuentos de Pan, Café y Té.\nTotal nuevo: \$40.00.",
            avisoDelTotalNuevo(emptyList(), listOf("Pan", "Café", "Té"), false, 5000, 4000),
        )
        assertEquals(
            "Café bajó de precio: ahora cuesta \$45.00.\nEl premio se revisa al cobrar.\nTotal nuevo: \$55.00.",
            avisoDelTotalNuevo(listOf(cambio("e1", 5000, 4500)), emptyList(), true, 6000, 5500),
        )
        // Sólo cambió el premio (vencido, otra categoría): el carrito no se mueve y el SERVIDOR lo decide al cobrar.
        assertEquals("El premio se revisa al cobrar.\nTotal: \$50.00.", avisoDelTotalNuevo(emptyList(), emptyList(), false, 5000, 5000))
    }

    // MARK: - D7 (hz:ca384958:D7): el cambio de precio de un EXTRA (`modifierId`), en su origen

    private fun cafeConExtras(cantidad: Int = 1) = linea("e1", 4500).copy(
        quantity = cantidad,
        selectedModifiers = listOf(
            SelectedModifier("g1", "Leche", "m-avena", "Avena", 100),
            SelectedModifier("g2", "Extra", "m-shot", "Shot", 1500),
        ),
    )

    private fun cambioDeExtra(id: String?, modifierId: String, de: Int, a: Int) =
        CambioDePrecio(id, "p1", "Café", "2026-10-17T15:00:00.000Z", de, a, modifierId = modifierId)

    @Test fun `D7 el cambio de un extra cambia ESE extra y no el precio del renglón`() {
        val r = aplicarCambiosDePrecio(listOf(cafeConExtras(cantidad = 2)), listOf(cambioDeExtra("e1", "m-avena", 100, 50)))
        assertEquals(4500, r[0].unitPrice)
        assertEquals(listOf(50, 1500), r[0].selectedModifiers.map { it.priceInCents })
        assertEquals((4500 + 50 + 1500) * 2, r[0].lineBeforeDiscountCents)
    }

    @Test fun `D7 el producto y un extra del mismo renglón se corrigen los dos, en cualquier orden`() {
        val cambios = listOf(cambioDeExtra("e1", "m-shot", 1500, 1000), cambio("e1", 4500, 4000))
        for (orden in listOf(cambios, cambios.reversed())) {
            val r = aplicarCambiosDePrecio(listOf(cafeConExtras()), orden)
            assertEquals(4000, r[0].unitPrice)
            assertEquals(listOf(100, 1000), r[0].selectedModifiers.map { it.priceInCents })
        }
    }

    @Test fun `D7 el aviso del extra no dice que cambió el producto`() = assertEquals(
        "Un extra de Café bajó de precio: ahora cuesta \$0.50.\nCafé cambió de precio: ahora cuesta \$50.00.",
        avisoDeCambioDePrecio(listOf(cambioDeExtra("e1", "m-avena", 100, 50), cambio("e1", 4500, 5000))),
    )

    @Test fun `D7 acumular conserva el cambio del producto y el del extra del mismo renglón`() {
        assertEquals(
            listOf(cambio("e1", 4500, 4000), cambioDeExtra("e1", "m-avena", 100, 50)),
            acumularCambiosDePrecio(listOf(cambio("e1", 4500, 4000)), listOf(cambioDeExtra("e1", "m-avena", 100, 50))),
        )
        // El mismo extra dos veces: el primer precio mostrado y el último cobrado.
        assertEquals(
            listOf(cambioDeExtra("e1", "m-avena", 100, 50)),
            acumularCambiosDePrecio(listOf(cambioDeExtra("e1", "m-avena", 100, 80)), listOf(cambioDeExtra("e1", "m-avena", 80, 50))),
        )
    }

    @Test fun `D7 el 409 de precio y el del total traen el modifierId del extra`() {
        val cuerpo = """{"code":"ORDER_PRICE_CHANGED","details":{"priceChanges":[{"externalId":"e1","productId":"p1","productName":"Café",
            "modifierId":"m-avena","displayedUnitPriceCents":100,"unitPriceCents":50}]}}"""
        assertEquals("m-avena", OrderRepository.leerCambiosDePrecio(cuerpo).single().modifierId)
        val total = OrderRepository.leerTotalCambiado(cuerpo.replace("ORDER_PRICE_CHANGED", "ORDER_TOTAL_CHANGED")
            .replace("\"details\":{", "\"details\":{\"amountDue\":45.5,\"stampReward\":{\"applied\":false,\"reason\":\"x\"},"))!!
        assertEquals("m-avena", total.cambiosDePrecio.single().modifierId)
    }
}
