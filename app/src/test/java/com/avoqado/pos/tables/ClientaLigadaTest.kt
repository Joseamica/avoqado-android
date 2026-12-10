package com.avoqado.pos.tables

import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.clientaLigada
import com.avoqado.pos.tables.data.nombreParaElCobro
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * hz:d8f737a3:D6 (visto en la SAMSUNG, 9-dic): MESERO pone a Ana → la etiqueta de la cuenta se llena sola con «Ana D1QA» → toca
 * «Cambiar cliente» y elige a Beto → el panel seguía diciendo «Ana D1QA» porque pintaba la etiqueta (`customerName`), que no sigue
 * a la clienta. El panel y el cobro ahora enseñan a la clienta LIGADA (`customerId` + `customerDisplayName` del SERVIDOR).
 */
class ClientaLigadaTest {
    private fun cuenta(customerName: String? = null, customerId: String? = null, customerDisplayName: String? = null) =
        OrderDetail(id = "o1", customerName = customerName, customerId = customerId, customerDisplayName = customerDisplayName)

    @Test fun `cambiada de Ana a Beto - el panel dice Beto aunque la etiqueta siga con Ana`() =
        assertEquals("Beto Ruiz", cuenta("Ana D1QA", "beto", "Beto Ruiz").clientaLigada())

    @Test fun `quitada desde el POS o el DASHBOARD - sin clienta aunque la etiqueta siga con Ana`() =
        assertNull(cuenta("Ana D1QA", null, null).clientaLigada())

    @Test fun `etiqueta escrita a mano sin clienta - Sin cliente asignado, la etiqueta no es clienta`() =
        assertNull(cuenta("Cumpleaños", "", null).clientaLigada())

    @Test fun `clienta sin nombre (solo telefono) - Cliente sin nombre, para que Quitar siga a la vista`() {
        assertEquals("Cliente sin nombre", cuenta("Ana D1QA", "tel", null).clientaLigada())
        assertEquals("Cliente sin nombre", cuenta(null, "tel", "  ").clientaLigada())
    }

    @Test fun `cobro con nombre escrito a mano y sin clienta - lo deja como texto, sin Agregar cliente que lo borre (Codex r4)`() {
        val c = cuenta("Cumpleaños", null, null)
        assertNull(c.clientaLigada())
        assertEquals("Cumpleaños", c.nombreParaElCobro())
    }

    @Test fun `cobro - la clienta ligada gana a la etiqueta, y sin nada sale Agregar cliente como siempre`() {
        assertEquals("Beto Ruiz", cuenta("Ana D1QA", "beto", "Beto Ruiz").nombreParaElCobro())
        assertEquals("Cliente sin nombre", cuenta("Ana D1QA", "tel", null).nombreParaElCobro())
        assertNull(cuenta(null, null, null).nombreParaElCobro())
    }

    @Test fun `el detalle del SERVIDOR trae el campo y uno viejo sin el no truena`() {
        val json = Json { ignoreUnknownKeys = true }
        val nuevo = json.decodeFromString<OrderDetailResponse>(
            """{"success":true,"order":{"id":"o1","customerName":"Ana D1QA","customerId":"beto","customerDisplayName":"Beto Ruiz"}}""",
        ).order!!
        assertEquals("Beto Ruiz", nuevo.clientaLigada())
        val viejo = json.decodeFromString<OrderDetailResponse>("""{"success":true,"order":{"id":"o1","customerName":"Ana"}}""").order!!
        assertNull(viejo.clientaLigada())
        // Codex r2: SERVIDOR viejo con Beto ligado (trae customerId, no el campo nuevo) ⇒ «Cliente sin nombre», nunca la etiqueta «Ana».
        val viejoConClienta = json.decodeFromString<OrderDetailResponse>(
            """{"success":true,"order":{"id":"o1","customerName":"Ana D1QA","customerId":"beto"}}""",
        ).order!!
        assertEquals("Cliente sin nombre", viejoConClienta.clientaLigada())
    }
}
