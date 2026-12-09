package com.avoqado.pos.pos.data.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:3f9045b4:D2: un descuento con cupón activo no sale en las listas de la caja (se da con su código). El campo lo manda la lista
 * del SERVIDOR (`soloConCupon`); uno viejo no lo trae y todo se ofrece como antes.
 */
class DescuentoSoloConCuponTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun `la respuesta real del SERVIDOR con soloConCupon se lee y no se ofrece`() {
        val r = json.decodeFromString<DiscountsResponse>(
            """{"success":true,"data":[
              {"id":"a","name":"Cupón 20","value":20,"type":"PERCENTAGE","scope":"ORDER","active":true,"soloConCupon":true,"_count":{"couponCodes":1}},
              {"id":"b","name":"Happy","value":10,"type":"PERCENTAGE","scope":"ORDER","active":true,"soloConCupon":false}
            ]}""",
        )
        assertEquals(listOf("b"), r.data.filter { it.seOfreceEnCaja }.map { it.id })
    }

    @Test fun `servidor viejo sin el campo se ofrece como antes`() {
        val d = json.decodeFromString<Discount>("""{"id":"a","name":"x","value":5,"active":true}""")
        assertFalse(d.soloConCupon)
        assertTrue(d.seOfreceEnCaja)
    }

    @Test fun `apagado tampoco se ofrece`() = assertFalse(Discount(id = "a", name = "x", value = 5.0, active = false).seOfreceEnCaja)
}
