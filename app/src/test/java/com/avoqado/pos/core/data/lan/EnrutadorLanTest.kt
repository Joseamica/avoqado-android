package com.avoqado.pos.core.data.lan

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** El enrutador del transporte único (etapa 3 del KDS, 3.5, D1/D4), sin sockets. Espejo de `EnrutadorLanTests` de iOS. */
class EnrutadorLanTest {

    private val comanda = KdsLanProtocol.encode(
        KdsComanda(
            venueId = "venue-1", deviceId = "tablet-1", sourceKey = "sale:ext-1:st_barra", stationId = "st_barra",
            orderNumber = "1234", orderType = "En tienda", createdAtMillis = 1, items = emptyList(),
        ),
    )
    private val acquire = LeaseProtocol.encode(LeaseRequest(op = LeaseProtocol.OP_ACQUIRE, tableId = "m5", deviceId = "d1", staffId = "s1", staffName = "Juan"))

    private suspend fun responder(
        linea: String,
        hub: ((String) -> LeaseResponse)? = null,
        receptor: (suspend (KdsComanda) -> Boolean)? = null,
        venue: String? = "venue-1",
        estaciones: Set<String> = setOf("st_barra"),
    ) = EnrutadorLan.responder(linea, venue, estaciones, hub, receptor)

    @Test
    fun `P1 sin hub un lease recibe Operacion desconocida y no envenena nada`() = runTest {
        val r = LeaseProtocol.decodeResponse(responder(acquire))
        assertEquals(LeaseProtocol.STATUS_ERROR, r?.status)
        assertEquals("Operación desconocida: acquire", r?.message)
    }

    @Test
    fun `con hub un lease se contesta con el arbitro`() = runTest {
        val server = LeaseServer(nowMillis = { 1_000_000 })
        assertEquals(LeaseProtocol.STATUS_GRANTED, LeaseProtocol.decodeResponse(responder(acquire, hub = server::respondTo))?.status)
    }

    @Test
    fun `P1 sin receptor una comanda no se acusa`() = runTest {
        val r = responder(comanda)
        assertFalse(KdsLanProtocol.esAcuse(r, "sale:ext-1:st_barra"))
        assertEquals("Operación desconocida: comanda", KdsLanProtocol.decodeAck(r)?.message)
    }

    @Test
    fun `P1 la pantalla rechaza venue ajeno y estacion no anunciada, y solo acusa si guardo`() = runTest {
        var llamadas = 0
        val receptor: suspend (KdsComanda) -> Boolean = { llamadas++; true }
        assertFalse(KdsLanProtocol.esAcuse(responder(comanda, receptor = receptor, venue = "venue-2"), "sale:ext-1:st_barra"))
        assertFalse(KdsLanProtocol.esAcuse(responder(comanda, receptor = receptor, estaciones = setOf("st_cocina")), "sale:ext-1:st_barra"))
        assertEquals("una comanda ajena ni se guarda", 0, llamadas)
        assertEquals("Venue ajeno", KdsLanProtocol.decodeAck(responder(comanda, receptor = receptor, venue = "venue-2"))?.message)
        assertEquals("Estación no anunciada", KdsLanProtocol.decodeAck(responder(comanda, receptor = receptor, estaciones = emptySet()))?.message)

        var recibida: KdsComanda? = null
        assertTrue(KdsLanProtocol.esAcuse(responder(comanda, receptor = { recibida = it; true }), "sale:ext-1:st_barra"))
        assertEquals("1234", recibida?.orderNumber)
    }

    @Test
    fun `si el receptor no pudo guardar no se acusa`() = runTest {
        val r = responder(comanda, receptor = { false })
        assertFalse(KdsLanProtocol.esAcuse(r, "sale:ext-1:st_barra"))
        assertEquals("No se pudo guardar", KdsLanProtocol.decodeAck(r)?.message)
    }

    @Test
    fun `una comanda con otra version se rechaza y la basura contesta Peticion ilegible`() = runTest {
        val v2 = comanda.replace("\"v\":1", "\"v\":2")
        assertEquals(LeaseProtocol.ERROR_VERSION_MISMATCH, KdsLanProtocol.decodeAck(responder(v2, receptor = { true }))?.message)
        assertEquals("Petición ilegible", LeaseProtocol.decodeResponse(responder("<<basura>>"))?.message)
    }
    @Test fun `preparation only acknowledges correct venue and durable receiver success`() = runTest {
        val item = com.avoqado.pos.kds.domain.PreparationPeerItem("round:r:s", "sync:r:0", "s", 1, 0,
            com.avoqado.pos.kds.domain.PreparationCounts(HELD = 1))
        val command = com.avoqado.pos.kds.domain.PreparationPeerProgress(venueId = "venue-1", deviceId = "d", staffId = "staff",
            deliveryId = "a:0", intentId = "a", action = com.avoqado.pos.kds.domain.PreparationAction.RELEASE, quantity = 1, items = listOf(item))
        val protocol = com.avoqado.pos.kds.domain.PreparationPeerProtocol
        val encoded = protocol.json.encodeToString(com.avoqado.pos.kds.domain.PreparationPeerProgress.serializer(), command)
        var calls = 0
        assertFalse(protocol.acknowledged(EnrutadorLan.responder(encoded, "other", emptySet(), null, null, { calls++; true }), command))
        assertEquals(0, calls)
        assertFalse(protocol.acknowledged(EnrutadorLan.responder(encoded, "venue-1", emptySet(), null, null, { false }), command))
        assertFalse(protocol.acknowledged(EnrutadorLan.responder(encoded, "venue-1", emptySet(), null, null), command))
        assertTrue(protocol.acknowledged(EnrutadorLan.responder(encoded, "venue-1", emptySet(), null, null, { true }), command))
        assertFalse(protocol.displayed(EnrutadorLan.responder(encoded, "venue-1", setOf("s"), null, null, { true }), command))
        assertTrue(protocol.displayed(EnrutadorLan.responder(encoded, "venue-1", setOf("s"), null, { true }, { true }, { setOf("s") }), command))
        assertFalse(protocol.displayed(EnrutadorLan.responder(encoded, "venue-1", emptySet(), null, null, { true }, { setOf("s") }), command))
    }

    /** hz:15ec4b14:D25 (Codex, código r1): la pantalla dice que la enseña sólo si es la MISMA; sin nota contesta como siempre, sin el campo. */
    @Test fun `la pantalla contesta la nota solo si es la que ensena`() = runTest {
        val protocol = com.avoqado.pos.kds.domain.PreparationPeerProtocol
        val serial = com.avoqado.pos.kds.domain.PreparationPeerProgress.serializer()
        val command = com.avoqado.pos.kds.domain.PreparationPeerProgress(venueId = "venue-1", deviceId = "d", staffId = "staff",
            deliveryId = "a:0", intentId = "a", action = com.avoqado.pos.kds.domain.PreparationAction.RELEASE, quantity = 1, items = listOf(
                com.avoqado.pos.kds.domain.PreparationPeerItem("round:r:s", "sync:r:0", "s", 1, 0, com.avoqado.pos.kds.domain.PreparationCounts(HELD = 1))))
        suspend fun contesta(nota: String?, ensena: String?, recibe: Boolean = true) = EnrutadorLan.responder(
            protocol.json.encodeToString(serial, command.copy(nota = nota)), "venue-1", setOf("s"), null, null, { recibe }, { setOf("s") },
            preparationNota = { it.nota == ensena })
        assertTrue("\"nota\":true" in contesta("sin nuez", ensena = "sin nuez"))
        assertFalse("enseña la de antes", "nota" in contesta("sin nuez", ensena = "sin leche"))
        assertFalse("no la recibió", "nota" in contesta("sin nuez", ensena = "sin nuez", recibe = false))
        assertFalse("sin nota no se dice nada nuevo", "nota" in contesta(null, ensena = null))
        assertFalse("nota" in protocol.json.encodeToString(serial, command))
    }

    /** D12 · tubería (hz:e5ee98bc:D4): `quien` contesta el TXT del anuncio; sin él (una app vieja) es «Operación desconocida». */
    @Test fun `quien contesta el TXT del anuncio y una app vieja contesta error`() = runTest {
        val linea = LeaseProtocol.encode(LeaseRequest(op = LeaseProtocol.OP_QUIEN))
        val txt = LanTxt.construir("tablet-1", "venue-1", false, 1_000, emptySet(), hub = true, cajaConD = "Caja 1")
        val r = LeaseProtocol.decodeResponse(EnrutadorLan.responder(linea, "venue-1", emptySet(), null, null, quien = txt))
        assertEquals(LeaseProtocol.STATUS_OK, r?.status)
        assertEquals(txt, r?.txt)
        val vieja = LeaseProtocol.decodeResponse(EnrutadorLan.responder(linea, "venue-1", emptySet(), LeaseServer()::respondTo, null))
        assertEquals(LeaseProtocol.STATUS_ERROR, vieja?.status)
    }
}
