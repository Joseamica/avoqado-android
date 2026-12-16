package com.avoqado.pos.inventory

import com.avoqado.pos.inventory.data.model.PurchaseOrdersResponse
import com.avoqado.pos.inventory.data.model.cantidadLegible
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * hz:99a60f18:D1: el SERVIDOR guarda cantidades con decimales (2.5 kg desde el panel) y la tablet las leía como `Int`: la lista
 * entera de órdenes dejaba de cargar. Ahora se leen como número con decimales, con los totales que ya manda el SERVIDOR.
 */
class PurchaseOrderModelsTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private fun orden(renglon: String, cabecera: String = "") = """
        {"success":true,"data":[{"id":"po-1","venueId":"v-1","supplierName":"Proveedor","status":"DRAFT",
         "createdAt":"2026-12-09T18:00:00.000Z","createdByName":""$cabecera,"items":[$renglon]}]}
    """.trimIndent()

    @Test
    fun `una cantidad con decimales del panel no tumba la lista y se lee tal cual`() {
        val leida = json.decodeFromString<PurchaseOrdersResponse>(
            orden("""{"id":"i-1","rawMaterialId":"rm-1","quantityOrdered":2.5,"quantityReceived":0.75,"unitCost":40}"""),
        ).resolved.single()

        assertEquals(2.5, leida.items.single().orderedQuantity, 0.0)
        assertEquals(0.75, leida.items.single().receivedQuantity, 0.0)
        assertEquals(2.5, leida.totalItems, 0.0)
    }

    @Test
    fun `los totales, la unidad, el tipo y el IVA del SERVIDOR se leen`() {
        val leida = json.decodeFromString<PurchaseOrdersResponse>(
            orden(
                """{"id":"i-1","productId":"p-1","itemKind":"PRODUCT","quantityOrdered":6,"quantityReceived":0,"unitCost":12,
                   "unit":"PIECE","ivaCompra":"IVA_16","total":7200}""",
                ""","orderNumber":"OC-007","subtotal":7200,"taxAmount":1152,"total":8352""",
            ),
        ).resolved.single()

        assertEquals("OC-007", leida.orderNumber)
        assertEquals(listOf(7200L, 1152L, 8352L), listOf(leida.subtotal, leida.taxAmount, leida.total))
        val renglon = leida.items.single()
        assertEquals("PIECE", renglon.unit)
        assertEquals("PRODUCT", renglon.itemKind)
        assertEquals("IVA_16", renglon.ivaCompra)
        assertEquals(7200L, renglon.total)
    }

    @Test
    fun `regresion - una orden vieja sin los campos nuevos sigue leyendose`() {
        val leida = json.decodeFromString<PurchaseOrdersResponse>(
            orden("""{"id":"i-1","rawMaterialId":"rm-1","rawMaterialName":"Harina","quantityOrdered":10,"quantityReceived":2}"""),
        ).resolved.single()

        assertEquals(10.0, leida.items.single().orderedQuantity, 0.0)
        assertNull(leida.total)
        assertNull(leida.items.single().unit)
        assertEquals("Harina", leida.items.single().productName)
    }

    @Test
    fun `cantidadLegible enseña enteros sin punto y hasta 3 decimales`() {
        assertEquals("10", cantidadLegible(10.0))
        assertEquals("2.5", cantidadLegible(2.5))
        assertEquals("1.125", cantidadLegible(1.125))
        assertEquals("0.333", cantidadLegible(1.0 / 3))
    }
}
