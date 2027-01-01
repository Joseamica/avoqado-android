package com.avoqado.pos.tables.data

import com.avoqado.pos.payment.data.model.AutoDiscountRequest
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.presentation.tresConDiezMenos
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** hz:3d4be3d8:D3 · Cómo viaja el descuento automático en una ronda, y cómo se lee en la cuenta. */
class TableRoundRequestsAutomaticoTest {
    private val hora = AutomaticoDelRenglon("regla-1", "Hora feliz", 20.0, "firma-hora", "2026-12-29T00:30:00Z")
    private val limonada = CartItem(type = CartItemType.ProductItem("limonada"), name = "Limonada", unitPrice = 10000, automatico = hora)
    private fun manda(item: CartItem) = buildTableRoundRequests(listOf(item)).single().autoDiscount

    @Test fun `cada renglon lleva su firma y la hora en que se agrego, tambien por kilo`() {
        val esperado = AutoDiscountRequest("firma-hora", "2026-12-29T00:30:00Z")
        assertEquals(esperado, manda(limonada))
        assertEquals(esperado, manda(limonada.copy(weightKg = 0.537)))
    }

    @Test fun `quitado, de cortesia o en un combo no viaja`() {
        assertEquals(null, manda(limonada.copy(automaticoQuitado = true)))
        assertEquals(null, manda(limonada.copy(isCortesia = true)))
        assertEquals(null, manda(limonada.copy(promotionInstanceId = "i", promotionId = "p", promotionGroupId = "g", promotionOptionId = "o")))
    }

    /** hz:2eb4740a:D14 · El monto no viaja: el SERVIDOR lo saca de la firma y lo multiplica por la cantidad de este mismo renglón. */
    @Test fun `P1 un monto en 3 piezas va con sus 3 piezas y su firma, y si no rebaja nada no viaja`() {
        val pedido = buildTableRoundRequests(listOf(tresConDiezMenos)).single()
        assertEquals(3 to AutoDiscountRequest("firma-diez", "2026-12-29T00:30:00Z"), pedido.quantity to pedido.autoDiscount)
        assertEquals(null, manda(tresConDiezMenos.copy(unitPrice = 0)))
    }

    /** hz:2eb4740a:D14 · Con esto el SERVIDOR decide otra vez lo enviado si cambia el cliente: va fuera del descuento, lleve o no. */
    @Test fun `todo producto dice cuando se agrego y los que se le quitaron a mano`() {
        fun pedido(item: CartItem) = buildTableRoundRequests(listOf(item)).single().let { Triple(it.addedAt, it.removedAutoDiscounts, it.autoDiscount?.firma) }
        val agregada = limonada.copy(agregadoEn = "2026-12-29T00:30:00Z")
        assertEquals(Triple("2026-12-29T00:30:00Z", null, "firma-hora"), pedido(agregada))
        assertEquals(Triple("2026-12-29T00:30:00Z", null, null), pedido(agregada.copy(automatico = null)))
        assertEquals(Triple("2026-12-29T00:30:00Z", listOf("regla-1"), null), pedido(agregada.copy(automaticoQuitado = true)))
        assertEquals("el quitado antes de cambiar de cliente", Triple("2026-12-29T00:30:00Z", listOf("regla-0"), "firma-hora"), pedido(agregada.copy(automaticosQuitados = setOf("regla-0"))))
        assertEquals("de cortesía también", Triple("2026-12-29T00:30:00Z", null, null), pedido(agregada.copy(isCortesia = true)))
    }

    /** Como Retrofit, que manda los nulos explícitos: un SERVIDOR anterior recibe el mismo cuerpo de siempre. */
    @Test fun `sin descuento automatico el cuerpo no cambia`() {
        val comoRetrofit = Json { encodeDefaults = true }
        val cuerpo = comoRetrofit.encodeToString(buildTableRoundRequests(listOf(limonada.copy(automatico = null))))
        listOf("autoDiscount", "addedAt", "removedAutoDiscounts").forEach { assertFalse(it, it in cuerpo) }
    }

    @Test fun `el descuento de la cuenta dice de que renglon es, y uno de un SERVIDOR anterior se lee igual`() {
        val lector = Json { ignoreUnknownKeys = true }
        val nuevo = lector.decodeFromString<AppliedOrderDiscount>("""{"id":"d1","name":"Hora feliz","amount":20,"itemId":"i1","isAutomatic":true}""")
        assertEquals("i1", nuevo.itemId)
        val viejo = lector.decodeFromString<AppliedOrderDiscount>("""{"id":"d1","name":"Hora feliz","amount":20}""")
        assertEquals(null, viejo.itemId)
    }
}
