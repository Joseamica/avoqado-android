package com.avoqado.pos.loyalty

import com.avoqado.pos.loyalty.data.CotizacionDelCombo
import com.avoqado.pos.loyalty.data.DesgloseDelCombo
import com.avoqado.pos.loyalty.data.ParteDelPremio
import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.loyalty.data.RespuestaDeCotizacion
import com.avoqado.pos.loyalty.data.ResultadoDeCotizacion
import com.avoqado.pos.loyalty.data.huellaDelCombo
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Discount
import com.avoqado.pos.pos.presentation.cart.CartState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El carrito con la cotización vigente del SERVIDOR (rumbo A, hz:ca384958:D3): el combo regala [rewardCents] y el total es el de la caja
 * menos eso, o lo que diga [respuesta]. Para las pruebas del cobro, que reciben la venta ya cotizada.
 */
internal fun CartState.cotizado(rewardCents: Int, respuesta: RespuestaDeCotizacion? = null, usarSin: Boolean = false): CartState {
    val premio = requireNotNull(pendingStampReward)
    val r = respuesta ?: RespuestaDeCotizacion(
        rewardId = premio.id, aplica = true,
        desglose = DesgloseDelCombo(subtotalCents, 0, rewardCents, (totalCents - rewardCents).coerceAtLeast(0)),
    )
    return copy(cotizacionDelCombo = CotizacionDelCombo(huellaDelCombo(this), identidadDeVenta, premio.id, 0L, r, usarSinAceptado = usarSin))
}

class CotizacionDelComboTest {

    // MARK: - Cómo se lee la respuesta (OrderRepository.leerCotizacion)

    private fun leer(code: Int, body: String, contentType: String? = "application/json") =
        OrderRepository.leerCotizacion(code, contentType, null, body)

    @Test
    fun `200 trae la cotizacion del SERVIDOR`() {
        val r = leer(200, """{"success":true,"quote":{"rewardId":"rw1","version":"v1","aplica":true,"campoNuevo":1,
            "desglose":{"subtotalCents":21500,"otrosDescuentosCents":0,"rewardCents":11500,"totalCents":10000},
            "regala":[{"parte":0,"nombreDeLaParte":"Gel","producto":"Gel","cents":8000}],"faltantes":[],"usarSin":null}}""")
        val q = (r as ResultadoDeCotizacion.Lista).respuesta
        assertTrue(q.aplica)
        assertEquals(DesgloseDelCombo(21500, 0, 11500, 10000), q.desglose)
        assertEquals("Gel", q.regala.single().producto)
    }

    /** Codex rumbo A r1 #8: los precios que el SERVIDOR usó y la caja no tenía, con el formato del 201 del alta (`priceChanges`). */
    @Test
    fun `200 con priceChanges los lee dentro de la cotizacion o junto a ella, y sin ellos la lista va vacia`() {
        val cambio = """{"externalId":"l-gel","productId":"p-gel","productName":"Gel","catalogAt":null,"displayedUnitPriceCents":10000,"unitPriceCents":8000}"""
        val dentro = leer(200, """{"success":true,"quote":{"rewardId":"rw1","aplica":true,"priceChanges":[$cambio]}}""")
        val junto = leer(200, """{"success":true,"quote":{"rewardId":"rw1","aplica":true},"priceChanges":[$cambio]}""")
        val sin = leer(200, """{"success":true,"quote":{"rewardId":"rw1","aplica":true}}""")

        for (r in listOf(dentro, junto)) assertEquals(8000, (r as ResultadoDeCotizacion.Lista).respuesta.priceChanges.single().unitPriceCents)
        assertEquals(emptyList<Any>(), (sin as ResultadoDeCotizacion.Lista).respuesta.priceChanges)
    }

    @Test
    fun `P1 sin respuesta del SERVIDOR - 503 ocupado, 5xx, 429 o basura - es Reintentar, nunca un no`() {
        assertEquals(ResultadoDeCotizacion.SinRespuesta(false), leer(503, """{"code":"STAMP_QUOTE_BUSY","message":"Ocupado"}"""))
        assertEquals(ResultadoDeCotizacion.SinRespuesta(false), leer(500, """{"message":"boom"}"""))
        assertEquals(ResultadoDeCotizacion.SinRespuesta(false), leer(429, """{"code":"RATE_LIMITED"}"""))
        assertEquals(ResultadoDeCotizacion.SinRespuesta(false), leer(200, "<html>proxy</html>", "text/html"))
        assertEquals(ResultadoDeCotizacion.SinRespuesta(false), leer(404, "<html>no</html>", "text/html"))
        assertEquals("el intermediario no llegó al SERVIDOR", ResultadoDeCotizacion.SinRespuesta(true), leer(502, ""))
        assertEquals(ResultadoDeCotizacion.SinRespuesta(true), leer(504, ""))
    }

    @Test
    fun `un no de NUESTRA API trae su mensaje y los precios nuevos si cambiaron`() {
        val noEsCombo = leer(400, """{"code":"STAMP_REWARD_NOT_COMBO","message":"Ese premio no es un combo"}""")
        assertEquals(ResultadoDeCotizacion.Rechazo("Ese premio no es un combo", emptyList()), noEsCombo)

        val precio = leer(409, """{"code":"ORDER_PRICE_CHANGED","message":"El precio cambió","details":{"priceChanges":[
            {"externalId":"l-gel","productId":"p-gel","productName":"Gel","displayedUnitPriceCents":8000,"unitPriceCents":9000}]}}""")
        precio as ResultadoDeCotizacion.Rechazo
        assertEquals("El precio cambió", precio.mensaje)
        assertEquals(9000, precio.cambiosDePrecio.single().unitPriceCents)
    }

    // MARK: - La huella (A2): cambia con lo que el SERVIDOR valora, no con lo demás

    private val combo = PremioPorAplicar(
        id = "rw1", etiqueta = "Gel y limonada", tipo = "FREE_PRODUCT", valor = null, version = "v1",
        partes = listOf(ParteDelPremio("PRODUCTO", productId = "p-gel", nombre = "Gel"), ParteDelPremio("PRODUCTO", productId = "p-lim", nombre = "Limonada")),
    )
    private val gel = CartItem(id = "l-gel", type = CartItemType.ProductItem("p-gel"), name = "Gel", unitPrice = 8000, catalogAt = "2026-12-14T10:00:00.000Z")
    private val venta = CartState(items = listOf(gel), pendingStampReward = combo)

    @Test
    fun `la huella cambia con cantidad, precio, descuento de cuenta, vendedor y version, y no con la nota ni la cotizacion`() {
        val h = huellaDelCombo(venta)
        assertEquals(h, huellaDelCombo(venta.copy(items = listOf(gel.copy(itemNote = "sin hielo")))))
        assertEquals("adoptar la cotización no la cambia", h, venta.cotizado(8000).huellaDeLaCotizacion)
        assertEquals("y el total es el del SERVIDOR", 0, venta.cotizado(8000).totalCents)

        assertNotEquals(h, huellaDelCombo(venta.copy(items = listOf(gel.copy(quantity = 2)))))
        assertNotEquals(h, huellaDelCombo(venta.copy(items = listOf(gel.copy(unitPrice = 9000)))))
        assertNotEquals(h, huellaDelCombo(venta.copy(orderDiscount = Discount(id = "d", name = "10", value = 10.0, type = "PERCENTAGE", scope = "ORDER"))))
        assertNotEquals(h, huellaDelCombo(venta.copy(selectedStaffId = "otra")))
        assertNotEquals(h, huellaDelCombo(venta.copy(pendingStampReward = combo.copy(version = "v2"))))
    }

    /** hz:3d4be3d8:D3: el automático mueve el total del combo; una rebaja de $0.00 no viaja, así que no mueve nada. */
    @Test
    fun `P1 quitar o poner el descuento automatico vence la cotizacion`() {
        val auto = AutomaticoDelRenglon("regla-1", "Hora feliz", 15.0, "firma-1", "2026-12-29T00:30:00Z")
        val con = venta.copy(items = listOf(gel.copy(automatico = auto)))
        val sin = con.copy(items = listOf(gel.copy(automatico = auto, automaticoQuitado = true)))

        assertNotEquals(huellaDelCombo(con), huellaDelCombo(sin))
        assertEquals("sin él, la huella es la de siempre", huellaDelCombo(venta.copy(items = listOf(gel))), huellaDelCombo(sin))
        assertNull("la cotización de antes ya no vale", con.cotizado(8000).copy(items = sin.items).desgloseDelCombo)
        assertNull(sin.cotizado(8000).copy(items = con.items).desgloseDelCombo)

        val barato = gel.copy(unitPrice = 1)
        assertEquals(
            huellaDelCombo(venta.copy(items = listOf(barato))),
            huellaDelCombo(venta.copy(items = listOf(barato.copy(automatico = auto)))),
        )
    }
}
