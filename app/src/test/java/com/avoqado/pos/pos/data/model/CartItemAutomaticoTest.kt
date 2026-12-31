package com.avoqado.pos.pos.data.model

import com.avoqado.pos.giftcards.domain.FotoDeLaVenta
import com.avoqado.pos.giftcards.domain.aCartState
import com.avoqado.pos.giftcards.domain.aFoto
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** El descuento automático guardado en el renglón (hz:3d4be3d8:D3): cuánto baja, quién lo sustituye y qué nombre se enseña. */
class CartItemAutomaticoTest {

    @get:Rule
    val carpeta = TemporaryFolder()

    private fun auto(porcentaje: Double = 15.0) = AutomaticoDelRenglon("regla-1", "Hora feliz", porcentaje, "firma-1", "2026-12-29T00:30:00Z")

    private fun renglon(precio: Int = 10_000, automatico: AutomaticoDelRenglon? = auto()) = CartItem(
        type = CartItemType.ProductItem("p1"), name = "Limonada", unitPrice = precio, automatico = automatico,
    )

    @Test
    fun `los centavos son los de calculateDiscountCents del servidor`() {
        // Salida de `calculateDiscountCents` del SERVIDOR (corrida, no calculada a mano): base, %, centavos.
        listOf(
            Triple(18_270, 15.0, 2_741), Triple(2_135, 10.0, 214), Triple(375, 9.2, 34), Triple(3_333, 33.33, 1_111),
            Triple(20_000, 12.5, 2_500), Triple(105, 50.0, 53), Triple(5, 10.0, 1), Triple(4, 10.0, 0), Triple(1_000, 0.01, 0),
        ).forEach { (base, porcentaje, centavos) ->
            val item = renglon(base, auto(porcentaje))
            assertEquals("$base x $porcentaje %", centavos, item.itemDiscountCents)
            assertEquals("$base x $porcentaje %", base - centavos, item.totalPrice)
        }
    }

    @Test
    fun `la base es el renglon entero, con sus extras y sus piezas`() {
        val item = renglon(3_500).copy(quantity = 3, selectedModifiers = listOf(SelectedModifier("g", "Leche", "m", "Avena", 1_200)))
        assertEquals(14_100, item.grossPrice)
        assertEquals(2_115, item.itemDiscountCents)
    }

    @Test
    fun `nunca rebaja mas que el renglon`() {
        assertEquals(0, renglon(10_000, auto(150.0)).totalPrice)
    }

    @Test
    fun `una rebaja de cero centavos no ensena nombre`() {
        assertEquals("Hora feliz", renglon(5, auto(10.0)).nombreDelDescuento)
        assertNull(renglon(4, auto(10.0)).nombreDelDescuento)
    }

    @Test
    fun `lo que el cajero pone a mano manda, y al quitarlo vuelve`() {
        val item = renglon()
        assertEquals(1_500, item.itemDiscountCents)
        assertEquals("Hora feliz", item.nombreDelDescuento)

        val cortesia = item.copy(isCortesia = true)
        assertEquals(0, cortesia.itemDiscountCents)
        assertEquals(0, cortesia.totalPrice)
        assertNull(cortesia.nombreDelDescuento)

        val conPrecio = item.copy(priceAdjustment = 9_000)
        assertEquals(9_000, conPrecio.totalPrice)
        assertNull(conPrecio.nombreDelDescuento)

        val conDescuento = item.copy(
            itemDiscountId = "d1", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 5.0, itemDiscountName = "Empleado",
        )
        assertEquals(500, conDescuento.itemDiscountCents)
        assertEquals("Empleado", conDescuento.nombreDelDescuento)

        assertEquals(8_500, cortesia.copy(isCortesia = false).totalPrice)
        assertEquals(8_500, conPrecio.copy(priceAdjustment = null).totalPrice)
    }

    @Test
    fun `quitado no cuenta ni ensena nombre`() {
        val item = renglon().copy(automaticoQuitado = true)
        assertNull(item.automaticoVigente)
        assertEquals(10_000, item.totalPrice)
        assertNull(item.nombreDelDescuento)
    }

    @Test
    fun `un combo y un vale nunca lo llevan`() {
        assertNull(renglon().copy(promotionInstanceId = "combo-1").automaticoVigente)
        assertNull(renglon().copy(areaTicketId = "vale-1").automaticoVigente)
        assertNull(renglon().copy(areaTicketLineId = "linea-1").automaticoVigente)
        assertNull(renglon().copy(locked = true).automaticoVigente)
    }

    @Test
    fun `no es una personalizacion del cajero`() {
        assertFalse(renglon().hasCustomizations)
    }

    @Test
    fun `el descuento de cuenta congelado deja de valer si el automatico se quita`() {
        val con = renglon()
        val congelado = DescuentoCongelado.de(500, listOf(con))
        assertEquals(true, congelado.vigentePara(listOf(con)))
        assertEquals(false, congelado.vigentePara(listOf(con.copy(automaticoQuitado = true))))
        // Sin automático, la huella es la de siempre: una venta congelada por la versión anterior sigue valiendo.
        assertEquals("1|10000|null|null|null|false", DescuentoCongelado.huella(renglon(automatico = null)))
    }

    @Test
    fun `un carrito guardado sin los campos abre igual`() {
        val json = Json { ignoreUnknownKeys = true }
        val guardado = json.decodeFromString(
            SavedCartItem.serializer(), """{"productId":"p1","name":"Limonada","unitPrice":10000,"quantity":2}""",
        )
        assertNull(guardado.automatico)
        assertFalse(guardado.automaticoQuitado)
        // Lo mismo en la foto de la venta, que guarda el renglón entero.
        val deLaFoto = json.decodeFromString(
            CartItem.serializer(),
            """{"id":"r1","type":{"type":"com.avoqado.pos.pos.data.model.CartItemType.ProductItem","productId":"p1"},"name":"Limonada","unitPrice":10000}""",
        )
        assertNull(deLaFoto.automaticoVigente)
        assertEquals(10_000, deLaFoto.totalPrice)
    }

    @Test
    fun `el renglon guardado vuelve con su automatico`() {
        val item = renglon()
        assertEquals(item, Json.decodeFromString(CartItem.serializer(), Json.encodeToString(CartItem.serializer(), item)))
    }

    // MARK: - Un monto por pieza o por kilo (hz:2eb4740a:D14)

    private fun menos(montoCents: Int = 1_000) =
        AutomaticoDelRenglon("regla-1", "Martes de corte", firma = "firma-2", agregadoEn = "2026-12-29T00:30:00Z", montoCents = montoCents)

    private fun corte(precio: Int, piezas: Int = 1) = renglon(precio, menos()).copy(quantity = piezas)

    /** La misma tabla que corren el SERVIDOR y la terminal. */
    @Test
    fun `lo que rebaja es lo de la tabla del SERVIDOR`() {
        val casos = Json.parseToJsonElement(File("src/test/resources/rebajaDelAutomatico.json").readText()).jsonObject.getValue("rebaja").jsonArray
        assertTrue("La tabla llegó con ${casos.size} casos", casos.size >= 12)
        casos.forEach { caso ->
            val (regla, base, piezas, gramos, rebaja) = caso.jsonArray
            val valor = regla.jsonObject["value"]?.jsonPrimitive?.double
            val automatico = AutomaticoDelRenglon("r", "Regla", valor ?: 0.0, "firma", "2026-12-29T00:30:00Z", regla.jsonObject["montoCents"]?.jsonPrimitive?.int)
            assertEquals(
                "$caso", rebaja.jsonPrimitive.int,
                automatico.rebajaCents(base.jsonPrimitive.int, piezas.jsonPrimitive.int, gramos.jsonPrimitive.intOrNull),
            )
        }
    }

    @Test
    fun `un monto baja por cada pieza, con los extras en la base y nunca de cero`() {
        assertEquals("$50 x 3 con $10 menos", 12_000, corte(5_000, piezas = 3).totalPrice)
        assertEquals("a uno de $8 no le queda a deber", 0, corte(800).totalPrice)
        val conExtra = corte(800).copy(selectedModifiers = listOf(SelectedModifier("g", "Extras", "m", "Barba", 500)))
        assertEquals("$8 con un extra de $5", 300, conExtra.totalPrice)
        assertEquals("con dos piezas, los dos extras", 600, conExtra.copy(quantity = 2).totalPrice)
        assertEquals("Martes de corte", corte(800).nombreDelDescuento)
    }

    @Test
    fun `por peso, el monto es por kilo y los gramos se redondean`() {
        fun crema(kilos: Double, montoCents: Int = 1_000) = renglon(18_000, menos(montoCents)).copy(weightKg = kilos)
        assertEquals("0.500 kg a $180/kg", 8_500, crema(0.5).totalPrice)
        // 1.005 × 1000 da 1004.99…: cortado serían 1,004 g, 502 centavos, y la caja quedaría a un centavo del SERVIDOR.
        with(crema(1.005, montoCents = 500)) {
            assertEquals(Triple(18_090, 503, 17_587), Triple(lineBeforeDiscountCents, itemDiscountCents, totalPrice))
        }
        assertNull("un gramo con $1/kg no rebaja ni un centavo", crema(0.001, montoCents = 100).nombreDelDescuento)
    }

    @Test
    fun `P1 un monto guardado vuelve igual en el carrito, en la mesa y en el cobro con saldo`() {
        val conTodoEscrito = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        listOf(corte(5_000, piezas = 3) to 12_000, renglon(18_000, menos()).copy(weightKg = 0.5) to 8_500).forEach { (item, cents) ->
            val delCarrito = Json.decodeFromString(CartItem.serializer(), Json.encodeToString(CartItem.serializer(), item))
            val foto = CartState(items = listOf(item)).aFoto(null)
            val delSaldo = conTodoEscrito.decodeFromString(FotoDeLaVenta.serializer(), conTodoEscrito.encodeToString(FotoDeLaVenta.serializer(), foto))
            val disco = carpeta.newFolder()
            TableRoundDraftStore(disco).save("venue-1", "mesa-1", listOf(PendingLine(item, null)), emptyMap())
            // Otra instancia: la app murió y volvió a leer el archivo.
            val deLaMesa = TableRoundDraftStore(disco).load("venue-1", "mesa-1").pending.single().item

            listOf(delCarrito, delSaldo.aCartState().items.single(), deLaMesa).forEach {
                assertEquals(item, it)
                assertEquals(cents, it.totalPrice)
            }
        }
    }

    @Test
    fun `P1 un porcentaje se escribe y se lee letra por letra como en la version anterior`() {
        val deAntes = """{"id":"regla-1","nombre":"Hora feliz","porcentaje":15.0,"firma":"firma-1","agregadoEn":"2026-12-29T00:30:00Z"}"""
        assertEquals(deAntes, Json.encodeToString(AutomaticoDelRenglon.serializer(), auto()))
        assertEquals(auto(), Json.decodeFromString(AutomaticoDelRenglon.serializer(), deAntes))
    }

    @Test
    fun `la huella de un porcentaje es la de siempre, y la de un monto cambia con el monto`() {
        assertEquals("1|10000|null|null|null|false|regla-1|15.0", DescuentoCongelado.huella(renglon()))

        val diez = corte(5_000)
        val congelado = DescuentoCongelado.de(500, listOf(diez))
        assertTrue(congelado.vigentePara(listOf(diez)))
        assertFalse("ahora son $15", congelado.vigentePara(listOf(diez.copy(automatico = menos(1_500)))))
        assertFalse("ahora es un %", congelado.vigentePara(listOf(diez.copy(automatico = menos().copy(montoCents = null, porcentaje = 10.0)))))
    }
}
