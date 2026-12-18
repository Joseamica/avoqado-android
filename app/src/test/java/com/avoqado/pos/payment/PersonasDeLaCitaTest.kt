package com.avoqado.pos.payment

import com.avoqado.pos.giftcards.domain.aCartState
import com.avoqado.pos.giftcards.domain.aFoto
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.pos.data.model.pedidoDelAlta
import com.avoqado.pos.pos.presentation.cart.CartState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * hz:539f3754:D1: el carrito de una clase recuerda con cuántas personas se armó y lo manda al SERVIDOR, que lo compara con la reserva de
 * hoy. Sin el dato (carritos viejos) el cuerpo queda como antes.
 */
class PersonasDeLaCitaTest {

    private val yoga = CartItem(id = "l1", type = CartItemType.ProductItem("p-yoga"), name = "Yoga", unitPrice = 20000)
    private val agua = CartItem(id = "l2", type = CartItemType.ProductItem("p-agua"), name = "Agua", unitPrice = 2000, quantity = 3)
    private val semilla = ClassCheckoutSeed.Seed(productId = "p-yoga", quantity = 1, reservationId = "res-1", persona = null, venueId = "v")

    private fun cuerpo(c: CartState) =
        Json.parseToJsonElement(OrderRepository.buildCreateOrderPayload(request = c.pedidoDelAlta(totalCents = 0), staffId = "s")).jsonObject

    @Test
    fun `P1 la clase sembrada guarda su producto y las personas, y los lugares se cuentan sin otros productos`() {
        val c = CartState(items = listOf(yoga.copy(quantity = 2), agua)).conLaCita("res-1", semilla)
        assertEquals("res-1", c.reservationId)
        assertEquals("p-yoga", c.productoDeLaCita)
        assertEquals(1, c.personasDeLaCita)
        assertEquals(2, c.lugaresDeLaCita)
    }

    @Test
    fun `P1 las personas viajan en el alta junto con la reserva`() {
        val c = CartState(items = listOf(yoga)).conLaCita("res-1", semilla)
        assertEquals(1, c.pedidoDelAlta(totalCents = 0).personasDeLaCita)
        assertEquals("1", cuerpo(c)["personasDeLaCita"]?.jsonPrimitive?.content)
    }

    @Test
    fun `sin reserva o en un carrito viejo no viaja nada`() {
        assertNull(CartState(items = listOf(yoga), personasDeLaCita = 1).pedidoDelAlta(totalCents = 0).personasDeLaCita)
        assertFalse("personasDeLaCita" in cuerpo(CartState(items = listOf(yoga), reservationId = "res-1")))
    }

    @Test
    fun `al quitar todos los renglones se sueltan la reserva y sus personas`() {
        val vacio = CartState(items = listOf(yoga)).conLaCita("res-1", semilla).conRenglones(emptyList())
        assertNull(vacio.reservationId)
        assertNull(vacio.productoDeLaCita)
        assertNull(vacio.personasDeLaCita)
    }

    @Test
    fun `con la clase dentro de un combo no viajan las personas (el SERVIDOR no podria contar sus lugares)`() {
        val enCombo = yoga.copy(promotionInstanceId = "i1")
        val c = CartState(items = listOf(enCombo)).conLaCita("res-1", semilla)
        assertNull(c.personasQueViajan)
        assertNull(c.pedidoDelAlta(totalCents = 0).personasDeLaCita)
    }

    @Test
    fun `la foto de la venta (saldo de tarjeta de regalo) conserva el producto y las personas`() {
        val c = CartState(items = listOf(yoga)).conLaCita("res-1", semilla)
        val vuelta = c.aFoto(null).aCartState()
        assertEquals("p-yoga", vuelta.productoDeLaCita)
        assertEquals(1, vuelta.personasDeLaCita)
    }

    @Test
    fun `un carrito guardado antes de este cambio se lee sin personas`() {
        val viejo = Json { ignoreUnknownKeys = true }.decodeFromString(
            SavedCart.serializer(),
            """{"id":"c1","name":"Ana","items":[],"reservationId":"res-1"}""",
        )
        assertNull(viejo.personasDeLaCita)
        assertNull(viejo.productoDeLaCita)
    }
}
