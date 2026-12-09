package com.avoqado.pos.loyalty

import com.avoqado.pos.loyalty.data.ParteDelPremio
import com.avoqado.pos.loyalty.data.PiezaDelPremio
import com.avoqado.pos.loyalty.data.ReglaDeSello
import com.avoqado.pos.loyalty.data.WalletScanResponse
import com.avoqado.pos.loyalty.data.elegirPiezas
import com.avoqado.pos.loyalty.data.textoDeFaltantes
import com.avoqado.pos.loyalty.data.puedeDejarSinSello
import com.avoqado.pos.loyalty.data.ventaCalifica
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        // Sin premio ni descuento, o sin regla de qué da sello, nada que avisar.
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

    // MARK: - Fase 2 (hz:ca384958:D3): el combo, igual que el SERVIDOR

    /** Los casos dorados del SERVIDOR (`partesDelPremio.casos.json`, copia exacta): un renglón del SERVIDOR como renglón del carrito. */
    private fun renglonDorado(r: kotlinx.serialization.json.JsonObject): CartItem {
        fun texto(k: String) = r[k]?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }
        fun entero(k: String) = r.getValue(k).jsonPrimitive.int
        val precio = entero("unitPriceCents")
        val cantidad = entero("cantidad")
        val capacidad = entero("capacidadCents")
        return renglon(
            id = texto("id")!!,
            productId = texto("productId"),
            categoria = texto("categoryIdActual"),
            precio = precio,
            cantidad = cantidad,
            peso = if (r.getValue("porPeso").jsonPrimitive.boolean) 1.0 else null,
            // Lo que el renglón ya no cobra (2x1, descuento de línea, cortesía) es su descuento de línea; los extras no suben la capacidad
            // de la caja más allá de precio × cantidad, igual que en el SERVIDOR la primera unidad vale `min(precio, capacidad)`.
            descuentoFijoPesos = (precio * cantidad - capacidad).takeIf { it > 0 }?.let { it / 100.0 },
        )
    }

    private fun parteDorada(p: kotlinx.serialization.json.JsonObject) = ParteDelPremio(
        tipo = p.getValue("tipo").jsonPrimitive.content,
        productId = p["productId"]?.jsonPrimitive?.content,
        categoryId = p["categoryId"]?.jsonPrimitive?.content,
        nombre = p.getValue("nombre").jsonPrimitive.content,
        productIds = p["productIds"]?.jsonArray?.map { it.jsonPrimitive.content },
    )

    /** Los mismos renglones con los ids en orden inverso y en el otro orden en la lista (como `conIdsAlReves` del SERVIDOR). */
    private fun conIdsAlReves(renglones: List<CartItem>): List<CartItem> {
        val ids = renglones.map { it.id }.sorted()
        val nuevo = ids.mapIndexed { i, id -> id to ids[ids.size - 1 - i] }.toMap()
        return renglones.map { it.copy(id = nuevo.getValue(it.id)) }.reversed()
    }

    @Test
    fun `los casos dorados del servidor dan lo mismo`() {
        val casos = json.parseToJsonElement(javaClass.classLoader!!.getResource("partesDelPremio.casos.json")!!.readText())
            .jsonObject.getValue("casos").jsonArray.map { it.jsonObject }
        assertTrue("se esperaban los 14 casos del plan, llegaron ${casos.size}", casos.size >= 14)
        for (caso in casos) {
            val nombre = caso.getValue("nombre").jsonPrimitive.content
            val partes = caso.getValue("partes").jsonArray.map { parteDorada(it.jsonObject) }
            val renglones = caso.getValue("renglones").jsonArray.map { renglonDorado(it.jsonObject) }
            val esperado = caso.getValue("esperado").jsonObject
            val faltantes = esperado.getValue("faltantes").jsonArray.map { it.jsonPrimitive.int }
            val total = esperado.getValue("totalCents").jsonPrimitive.int

            val r = elegirPiezas(partes, renglones)
            assertEquals("$nombre: faltantes", faltantes, r.faltantes)
            assertEquals("$nombre: total", total, r.totalCents)
            assertEquals("$nombre: nada en duda", emptyList<Int>(), r.dudosas)
            esperado["piezas"]?.jsonArray?.let { piezas ->
                val esperadas = piezas.map { val o = it.jsonObject
                    PiezaDelPremio(o.getValue("parte").jsonPrimitive.int, o.getValue("renglonId").jsonPrimitive.content, o.getValue("centavos").jsonPrimitive.int)
                }
                assertEquals("$nombre: piezas", esperadas, r.piezas)
            }
            val alReves = elegirPiezas(partes, conIdsAlReves(renglones))
            assertEquals("$nombre (ids al revés): faltantes", faltantes, alReves.faltantes)
            assertEquals("$nombre (ids al revés): total", total, alReves.totalCents)
        }
    }

    @Test
    fun `con foto omitida no busca y queda por confirmar`() {
        val pan = ParteDelPremio("PRODUCTO", productId = "p-pan", nombre = "Pan")
        val partes = listOf(cafes.copy(productIds = null), pan)
        val cuenta = listOf(renglon("r1", "p-latte", "c-cafes", precio = 4500), renglon("r2", "p-pan", "c-panes", precio = 2000))
        val r = elegirPiezas(partes, cuenta)
        assertEquals(listOf(0), r.dudosas)
        assertEquals(emptyList<Int>(), r.faltantes)
        val combo = com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1", "Café y pan", "FREE_PRODUCT", null, partes = partes)
        assertEquals("sin estimado: «Se calcula al cobrar»", 0, com.avoqado.pos.loyalty.data.premioEstimadoCents(combo, cuenta, baseCents = 6500))
        assertEquals(com.avoqado.pos.loyalty.data.EstadoDelPremio.POR_CONFIRMAR,
            com.avoqado.pos.loyalty.data.estadoDelPremio(combo, cuenta, baseCents = 6500))
    }

    private val panParte = ParteDelPremio("PRODUCTO", productId = "p-pan", nombre = "Pan")
    private val cafeYPan = com.avoqado.pos.loyalty.data.PremioPorAplicar(
        id = "rw1", etiqueta = "Café y pan", tipo = "FREE_PRODUCT", valor = null, partes = listOf(cafes, panParte),
    )

    @Test
    fun `regaloDelPremio de un combo con empate da los dos escenarios`() {
        // Dos cafés de $45 empatan para la parte «Cafés»: el SERVIDOR desempata por el id de SU renglón.
        val cuenta = listOf(
            renglon("r1", "p-latte", "c-cafes", precio = 4500),
            renglon("r2", "p-americano", "c-cafes", precio = 4500),
            renglon("r3", "p-pan", "c-panes", precio = 2000),
        )
        val escenarios = com.avoqado.pos.loyalty.data.regaloDelPremio(cafeYPan, cuenta)
        assertEquals(setOf(mapOf("r1" to 4500, "r3" to 2000), mapOf("r2" to 4500, "r3" to 2000)), escenarios?.toSet())
        // Y con un café solo, un escenario.
        assertEquals(listOf(mapOf("r1" to 4500, "r3" to 2000)), com.avoqado.pos.loyalty.data.regaloDelPremio(cafeYPan, cuenta - cuenta[1]))
    }

    private val dosCafes = com.avoqado.pos.loyalty.data.PremioPorAplicar(
        id = "rw1", etiqueta = "2 cafés", tipo = "FREE_PRODUCT", valor = null,
        partes = listOf(cafes.copy(productIds = emptyList()), cafes.copy(productIds = emptyList())),
    )

    @Test
    fun `«2 de Cafés» con tres cafes del mismo precio y solo dos que dan sello - incierto (solo el avance), con los ids en los dos ordenes`() {
        val regla = ReglaDeSello(productIds = listOf("p-latte", "p-capuchino"))
        val cuenta = listOf(
            renglon("r1", "p-latte", "c-cafes", precio = 4500),
            renglon("r2", "p-capuchino", "c-cafes", precio = 4500),
            renglon("r3", "p-americano", "c-cafes", precio = 4500),
        )
        // El SERVIDOR puede regalar justo los dos que dan sello (latte y capuchino): no se promete «le suma otro».
        assertTrue(puedeDejarSinSello(regla, cuenta, dosCafes, descuento = null, descuentoCents = 0))
        assertTrue("con los ids al revés, lo mismo", puedeDejarSinSello(regla, conIdsAlReves(cuenta), dosCafes, null, 0))
    }

    @Test
    fun `con 7 renglones iguales que caben en las dos partes (21 pares) no promete el sello - solo el avance`() {
        val regla = ReglaDeSello(productIds = listOf("p-latte"))
        val siete = (1..7).map { renglon("r$it", "p-latte", "c-cafes", precio = 4500) }
        // Ningún par deja en $0 los siete, pero son 21 escenarios: pasa del tope de 20 y la caja no puede asegurarlo.
        assertTrue(puedeDejarSinSello(regla, siete, dosCafes, null, 0))
        // Control: con tres (3 pares, ninguno deja todo en $0) el sello sí se promete.
        assertFalse(puedeDejarSinSello(regla, siete.take(3), dosCafes, null, 0))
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

    // MARK: - Fase 2: «Usar sin …» y el renglón sin categoría (A1 r1)

    @Test
    fun `un renglon sin categoria deja en duda toda parte sin cubrir si el premio tiene una de categoria`() {
        val latte = ParteDelPremio("PRODUCTO", productId = "p-latte-viejo", nombre = "Latte")
        // Un solo latte (de la categoría Cafés) y un renglón sin categoría: si ese renglón fuera un café para el SERVIDOR, el latte
        // quedaría libre para su parte. Ninguna parte sin cubrir se puede afirmar como faltante.
        val cuenta = listOf(renglon("r1", "p-latte-viejo", "c-cafes", precio = 4500), renglon("r2", "p-misterio", null, precio = 3000))
        val r = elegirPiezas(listOf(cafes, latte), cuenta)
        assertEquals(emptyList<Int>(), r.faltantes)
        assertEquals(2, r.piezas.size + r.dudosas.size)
        // Codex r1 #3: un producto exacto que ningún renglón trae falta de seguro, con o sin renglones sin categoría.
        val r3 = elegirPiezas(listOf(cafes.copy(productIds = emptyList()), panParte), listOf(renglon("r1", "p-misterio", null, precio = 3000)))
        assertEquals(listOf(1), r3.faltantes)
        assertEquals(listOf(0), r3.dudosas)
        // Sin parte de categoría, un renglón sin categoría no cambia nada.
        val r2 = elegirPiezas(listOf(cafe, panParte), listOf(renglon("r1", "p-cafe", null, precio = 4500)))
        assertEquals(listOf(1), r2.faltantes)
        assertEquals(emptyList<Int>(), r2.dudosas)
    }

    /**
     * Codex r3 #3: «2 Cafés + 1 de Panadería» con un Café, un Pan y una promoción ajena sin categoría. El segundo Café falta de seguro:
     * ningún renglón sin categoría trae Café y ningún Café está cubriendo una parte de categoría (nada que el SERVIDOR pueda liberar).
     */
    @Test
    fun `Codex r3 3 - una promocion ajena no deja en duda la segunda unidad de un producto repetido`() {
        val panaderia = ParteDelPremio("CATEGORIA", categoryId = "c-panes", nombre = "Panadería", productIds = listOf("p-pan"))
        val cuenta = listOf(
            renglon("r1", "p-cafe", "c-cafes", precio = 4500),
            renglon("r2", "p-pan", "c-panes", precio = 3000),
            renglon("r3", "p-x", null, precio = 100),
        )
        val r = elegirPiezas(listOf(cafe, cafe, panaderia), cuenta)
        assertEquals(1, r.faltantes.size)
        assertEquals(emptyList<Int>(), r.dudosas)
        // Si el Café que hay cubre una parte de CATEGORIA, el SERVIDOR podría cubrirla con el renglón sin categoría y liberar el Café:
        // la parte de producto que queda sin cubrir sí está en duda (el caso de A1 r1).
        val cafesCat = ParteDelPremio("CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = listOf("p-cafe"))
        val libera = elegirPiezas(listOf(cafesCat, cafe), listOf(renglon("r1", "p-cafe", "c-cafes", precio = 4500), renglon("r3", "p-x", null, precio = 100)))
        assertEquals(emptyList<Int>(), libera.faltantes)
        assertEquals(listOf(1), libera.dudosas)
    }

    /**
     * Codex r4 #3: «2 Cafés + 1 de Panadería» con el ÚNICO Café dentro de una promoción (su renglón no trae categoría) y un Pan suelto.
     * Esa unidad ya cubre una parte de Café y no puede cubrir la otra: el segundo Café falta de seguro, no «se calcula al cobrar».
     */
    @Test
    fun `Codex r4 3 - la unica unidad de un producto repetido no cubre dos partes tampoco en la duda`() {
        val panaderia = ParteDelPremio("CATEGORIA", categoryId = "c-panes", nombre = "Panadería", productIds = listOf("p-pan"))
        val pan = renglon("r2", "p-pan", "c-panes", precio = 3000)
        val cafeEnPromo = renglon("r1", "p-cafe", null, precio = 4500).copy(promotionInstanceId = "inst-1", promotionId = "p-2x1")
        val r = elegirPiezas(listOf(cafe, cafe, panaderia), listOf(cafeEnPromo, pan))
        assertEquals(listOf(1), r.faltantes)
        assertEquals(emptyList<Int>(), r.dudosas)
        // Dos unidades de Café en esa línea: las dos partes caben.
        val dos = elegirPiezas(listOf(cafe, cafe, panaderia), listOf(cafeEnPromo.copy(quantity = 2), pan))
        assertEquals(emptyList<Int>(), dos.faltantes)
        assertEquals(3, dos.piezas.size)
        // Tres Cafés pedidos con una sola unidad que aquí cubre una CATEGORIA: el SERVIDOR podría liberar ESA unidad para un Café, no
        // para dos. Una parte queda en duda y la otra falta.
        val cafesCat = ParteDelPremio("CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = listOf("p-cafe"))
        val libera = elegirPiezas(
            listOf(cafesCat, cafe, cafe),
            listOf(renglon("r1", "p-cafe", "c-cafes", precio = 4500), renglon("r3", "p-x", null, precio = 100)),
        )
        assertEquals(listOf(1), libera.dudosas)
        assertEquals(listOf(2), libera.faltantes)
    }

    /**
     * Codex r6 #4: el DUEÑO agrega Americano a «Cafés» después de que nació el premio «1 de Cafés + Latte» (la foto sólo trae el Latte).
     * La caja no sabe la categoría de un renglón (producto que su catálogo no trae): el SERVIDOR mira la categoría de HOY y puede darle
     * Cafés al Americano y la parte Latte al Latte, así que el Latte queda en duda («Se calcula al cobrar»), nunca «Agrega Latte».
     * Con la categoría del renglón (la caja la toma de su catálogo), decide la categoría y el combo completo cabe.
     */
    @Test
    fun `Codex r6 4 - sin categoria es duda, con su categoria decide la categoria`() {
        val cafesFoto = ParteDelPremio("CATEGORIA", categoryId = "c-cafes", nombre = "Cafés", productIds = listOf("p-latte"))
        val latte = ParteDelPremio("PRODUCTO", productId = "p-latte", nombre = "Latte")
        val sinCategoria = elegirPiezas(
            listOf(cafesFoto, latte),
            listOf(renglon("r1", "p-latte", null, precio = 6000), renglon("r2", "p-americano", null, precio = 4000)),
        )
        assertEquals(emptyList<Int>(), sinCategoria.faltantes)
        assertEquals(listOf(1), sinCategoria.dudosas)
        assertEquals("", textoDeFaltantes(listOf(cafesFoto, latte), sinCategoria.faltantes))

        val conCategoria = elegirPiezas(
            listOf(cafesFoto, latte),
            listOf(renglon("r1", "p-latte", "c-cafes", precio = 6000), renglon("r2", "p-americano", "c-cafes", precio = 4000)),
        )
        assertEquals(emptyList<Int>(), conCategoria.faltantes)
        assertEquals(emptyList<Int>(), conCategoria.dudosas)
        assertEquals(10000, conCategoria.totalCents)

        // Codex r5 #3 (Cafés + Flan, con un Pan): sin la categoría del Pan, Cafés se calcula al cobrar; con ella (Panes), Cafés FALTA.
        val flan = ParteDelPremio("PRODUCTO", productId = "p-flan", nombre = "Flan")
        val flanYPan = { categoriaDelPan: String? ->
            elegirPiezas(listOf(cafes, flan), listOf(renglon("r1", "p-flan", "c-postres", precio = 5000), renglon("r2", "p-pan", categoriaDelPan, precio = 3000)))
        }
        assertEquals(listOf(0), flanYPan(null).dudosas)
        assertEquals(emptyList<Int>(), flanYPan(null).faltantes)
        assertEquals(listOf(0), flanYPan("c-panes").faltantes)
        assertEquals("Agrega Cafés para usar el premio", textoDeFaltantes(listOf(cafes, flan), flanYPan("c-panes").faltantes))

        // Un importe libre (sin producto) no es «un renglón sin categoría»: no pone nada en duda.
        val conImporte = elegirPiezas(listOf(cafes, flan), listOf(renglon("r1", "p-flan", "c-postres", precio = 5000), renglon("r2", null, null, precio = 3000)))
        assertEquals(listOf(0), conImporte.faltantes)
        assertEquals(emptyList<Int>(), conImporte.dudosas)
    }

    private val gelParte = ParteDelPremio("PRODUCTO", productId = "p-gel", nombre = "Gel")
    private val limonadaParte = ParteDelPremio("PRODUCTO", productId = "p-limonada", nombre = "Limonada")
    private val gelYLimonada = com.avoqado.pos.loyalty.data.PremioPorAplicar(
        id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null, partes = listOf(gelParte, limonadaParte),
    )

    @Test
    fun `con usar sin vigente el regalo y el sello miran solo lo que queda`() {
        val cuenta = listOf(renglon("r1", "p-gel", "c-geles", precio = 8000), renglon("r2", "p-pan", "c-panes", precio = 10000))
        val elegido = gelYLimonada.copy(sinPartes = listOf(1))
        assertEquals(listOf(mapOf("r1" to 8000)), com.avoqado.pos.loyalty.data.regaloDelPremio(elegido, cuenta))
        // Sin la elección la Limonada falta: el premio no regala nada.
        assertEquals(listOf(emptyMap<String, Int>()), com.avoqado.pos.loyalty.data.regaloDelPremio(gelYLimonada, cuenta))
        val reglaDelGel = ReglaDeSello(productIds = listOf("p-gel"))
        assertTrue("lo único que da sello va regalado", puedeDejarSinSello(reglaDelGel, cuenta, elegido, null, 0))
        assertFalse(puedeDejarSinSello(reglaDelGel, cuenta, gelYLimonada, null, 0))
        // Lo que no está en duda sigue diciéndose: el pan da sello y no se regala.
        assertFalse(puedeDejarSinSello(ReglaDeSello(productIds = listOf("p-pan")), cuenta, elegido, null, 0))
    }
}
