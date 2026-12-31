package com.avoqado.pos.kds.domain

import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import org.junit.Assert.*
import org.junit.Test

class PreparationPeerProgressTest {
    @Test fun `generic peer receipt never suppresses paper without an explicit display receipt`() {
        val generic = """{"v":1,"status":"ok","deliveryId":"action:0","phase":"ACTION"}"""
        assertTrue(PreparationPeerProtocol.acknowledged(generic, command))
        assertFalse(PreparationPeerProtocol.displayed(generic, command))
        val display = """{"v":1,"status":"ok","deliveryId":"action:0","phase":"ACTION","displayStations":["s"]}"""
        assertTrue(PreparationPeerProtocol.displayed(display, command))
        assertFalse(PreparationPeerProtocol.displayed(display.replace("\"s\"", "\"other\""), command))
    }
    @Test fun `peer chunks never mix preparation stations`() {
        val other = row.copy(stationId = "other", externalId = "sync:r:1", sourceKey = "round:r:other")
        val job = preparationDeliveryJob("v1", "staff1", "d1", "action", listOf(row, other), PreparationAction.RELEASE,
            1, null, null, com.avoqado.pos.printing.routing.PrintConfig())
        assertEquals(2, job.commands.size)
        assertTrue(job.commands.all { it.items.map { item -> item.stationId }.distinct().size == 1 })
    }
    private val row = PreparationLine(id = "local:x", externalId = "sync:r:0", sourceKey = "round:r:s", stationId = "s",
        productName = "Café", quantity = 3, serviceCourse = ServiceCourseSnapshot("dessert", "Con el postre", "STANDARD", preparationVersion = 1),
        preparation = PreparationCounts(HELD = 3))
    private val item get() = PreparationPeerItem(row.sourceKey!!, row.externalId!!, row.stationId, row.quantity, row.preparationRevision, row.preparation)
    private val command get() = PreparationPeerProgress(venueId = "v1", deviceId = "d1", staffId = "staff1", deliveryId = "action:0",
        intentId = "action", action = PreparationAction.RELEASE, quantity = 1, items = listOf(item))
    @Test fun `partial peer release keeps course identity and is idempotent`() {
        val once = applyPreparationPeerProgress(PreparationLocalLine(row), item, command)
        val twice = applyPreparationPeerProgress(once, item, command)
        assertEquals(once, twice)
        val projected = twice.projected()
        assertEquals(2, projected.preparation.HELD); assertEquals(1, projected.preparation.PENDING)
        assertEquals(row.serviceCourse, projected.serviceCourse)
        assertEquals(1, projected.preparationRevision); assertEquals(1, twice.effects.size)
    }
    @Test fun `different action same revision gaps foreign identity and malformed counts are rejected`() {
        val changed = applyPreparationPeerProgress(PreparationLocalLine(row), item, command)
        assertNotNull(runCatching { applyPreparationPeerProgress(changed, item, command.copy(intentId = "other")) }.exceptionOrNull())
        assertNotNull(runCatching { applyPreparationPeerProgress(PreparationLocalLine(row), item.copy(expectedRevision = 2), command.copy(items = listOf(item.copy(expectedRevision = 2)))) }.exceptionOrNull())
        assertNotNull(runCatching { applyPreparationPeerProgress(PreparationLocalLine(row), item.copy(externalId = "other"), command.copy(items = listOf(item.copy(externalId = "other")))) }.exceptionOrNull())
        assertNotNull(runCatching { command.copy(items = listOf(item.copy(before = PreparationCounts(HELD = 2)))).validate() }.exceptionOrNull())
        assertNotNull(runCatching { command.copy(items = List(21) { item }).validate() }.exceptionOrNull())
        assertNotNull(runCatching { command.copy(staffId = "").validate() }.exceptionOrNull())
    }
    // QA del conjunto (20-nov): caja y cocina liberan el MISMO tiempo casi a la vez, con la hoja de esa mesa cerrada en la caja.
    private val todo get() = command.copy(quantity = 3, intentId = "otro", deliveryId = "otro:0")
    private fun conPropio(action: PreparationAction = PreparationAction.RELEASE, reason: String? = null) =
        PreparationLocalLine(row, listOf(PreparationEffect("mio", 0, action, 3, null, reason)))

    @Test fun `el mismo liberar completo de otro aparato converge sin rechazo ni cambio`() {
        val propio = conPropio()
        assertEquals(propio, applyPreparationPeerProgress(propio, item, todo))
        assertEquals(PreparationCounts(PENDING = 3), propio.projected().preparation)
    }
    @Test fun `Codex r5 #3 su ACKED adelanta la copia, y si despues se rechaza el avance propio sigue lo confirmado`() {
        val adelantada = applyPreparationPeerProgress(conPropio(), item, todo.copy(phase = "ACKED"))
        assertEquals(1, adelantada.base.preparationRevision)
        assertEquals(PreparationCounts(PENDING = 3), adelantada.projected().preparation)
        val sinElPropio = adelantada.copy(effects = adelantada.effects.filterNot { it.intentId == "mio" }) // su REJECTED
        assertEquals(PreparationCounts(PENDING = 3), sinElPropio.projected().preparation)
    }
    @Test fun `Codex r5 #2 un avance igual desde otro estado con el mismo numero de revision no converge`() {
        val dos = row.copy(quantity = 2, preparation = PreparationCounts(PENDING = 1, PREPARING = 1))
        val propio = PreparationLocalLine(dos, listOf(PreparationEffect("mio", 0, PreparationAction.READY, 1)))
        val otroAntes = PreparationCounts(PREPARING = 1, READY = 1) // el otro aparato estaba en otro estado en «su» revisión 0
        val ajeno = PreparationPeerItem(dos.sourceKey!!, dos.externalId!!, dos.stationId, 2, 0, otroAntes)
        val listo = PreparationPeerProgress(venueId = "v1", deviceId = "d2", staffId = "staff2", deliveryId = "otro:0",
            intentId = "otro", action = PreparationAction.READY, quantity = 1, items = listOf(ajeno))
        assertNotNull(runCatching { applyPreparationPeerProgress(propio, ajeno, listo) }.exceptionOrNull())
    }
    @Test fun `un avance distinto sigue chocando, pero su ACKED adelanta la copia vieja en vez de rechazarla en cada pasada`() {
        val propio = conPropio(PreparationAction.CANCEL, "Se fue")
        assertNotNull(runCatching { applyPreparationPeerProgress(propio, item, todo) }.exceptionOrNull())
        val adelantada = applyPreparationPeerProgress(propio, item, todo.copy(phase = "ACKED"))
        assertEquals(1, adelantada.base.preparationRevision)
        assertEquals(PreparationCounts(PENDING = 3), adelantada.projected().preparation) // lo confirmado por el servidor
    }
    @Test fun `liberar parcial igual desde la misma revision no converge (como en el servidor)`() {
        val parcial = PreparationLocalLine(row, listOf(PreparationEffect("mio", 0, PreparationAction.RELEASE, 1)))
        assertNotNull(runCatching { applyPreparationPeerProgress(parcial, item, command.copy(intentId = "otro", deliveryId = "otro:0")) }.exceptionOrNull())
    }
    @Test fun `business rejection removes only the matching projection and ack waits for canonical baseline`() {
        val applied = applyPreparationPeerProgress(PreparationLocalLine(row), item, command)
        assertEquals(applied, applyPreparationPeerProgress(applied, item, command.copy(phase = "ACKED")))
        val rejected = applyPreparationPeerProgress(applied, item, command.copy(phase = "REJECTED"))
        assertEquals(row, rejected.projected())
        assertTrue(rejected.effects.isEmpty())
    }
    @Test fun `strict ack distinguishes phase delivery and legacy messages`() {
        fun ack(id: String = "action:0", phase: String = "ACTION", status: String = "ok") = """{"v":1,"status":"$status","deliveryId":"$id","phase":"$phase"}"""
        assertTrue(PreparationPeerProtocol.acknowledged(ack(), command))
        assertFalse(PreparationPeerProtocol.acknowledged(ack(phase = "ACKED"), command))
        assertFalse(PreparationPeerProtocol.acknowledged(ack(id = "other"), command))
        assertFalse(PreparationPeerProtocol.acknowledged(ack(status = "error"), command))
        assertFalse(PreparationPeerProtocol.acknowledged("""{"v":1,"status":"ok","sourceKey":"round:r:s"}""", command))
    }
    @Test fun `swift omitted nulls and unicode stable identity decode exactly`() {
        val raw = """{"v":1,"op":"preparation_progress","venueId":"v1","deviceId":"d1","staffId":"staff1","deliveryId":"action:0","intentId":"action","phase":"ACTION","action":"RELEASE","quantity":1,"items":[{"sourceKey":"round:☕:🍮","externalId":"sync:r:0","quantity":3,"expectedRevision":0,"before":{"HELD":3,"PENDING":0,"PREPARING":0,"READY":0,"DELIVERED":0,"CANCELLED":0}}]}"""
        val decoded = PreparationPeerProtocol.json.decodeFromString<PreparationPeerProgress>(raw)
        decoded.validate(); assertEquals("10:round:☕:🍮:8:sync:r:0:", decoded.items.single().stableKey)
    }
    @Test fun `release paper prints selected units and preserves separate combo components`() {
        val other = row.copy(id = "local:y", externalId = "sync:r:0:g:dessert", orderPromotionId = "combo", quantity = 2,
            preparation = PreparationCounts(HELD = 2))
        val paper = preparationReleasePaper(listOf(row, other), 1, com.avoqado.pos.printing.routing.PrintConfig(), "v1")!!
        assertEquals(2, paper.planes.single().lines.size)
        assertEquals(listOf(1, 1), paper.planes.single().lines.map { it.quantity })
        assertEquals(listOf(row.externalId, other.externalId), paper.planes.single().lines.map { it.externalId })
        assertEquals("s", paper.planes.single().stationId)
        assertTrue(paper.planes.single().lines.all { it.serviceCourse == row.serviceCourse })
        assertTrue(paper.orderType.startsWith("LIBERAR"))
        assertNotNull(runCatching { preparationReleasePaper(listOf(other), 3, com.avoqado.pos.printing.routing.PrintConfig(), "v1") }.exceptionOrNull())
    }
    @Test fun `one action makes bounded peer messages and retains immutable staff and original quantity`() {
        val rows = (0..44).map { row.copy(externalId = "sync:r:$it", id = "local:$it") }
        val job = preparationDeliveryJob("v1", "staff1", "d1", "action", rows, PreparationAction.RELEASE, 1, null, null,
            com.avoqado.pos.printing.routing.PrintConfig())
        assertEquals(listOf(20, 20, 5), job.commands.map { it.items.size })
        assertEquals(45, job.commands.flatMap { it.items }.map { it.stableKey }.distinct().size)
        assertTrue(job.commands.all { it.staffId == "staff1" && it.intentId == "action" && it.items.all { item -> item.quantity == 3 } })
        assertEquals("QUEUED", job.paperState)
        assertEquals(45, job.paper!!.planes.single().lines.size)
    }

    @Test fun `delivery persistence cannot replace original actor or intent`() {
        fun photo(key: String, value: String) = com.avoqado.pos.core.data.local.database.CachedPayloadEntity(key, "v1", value, 100)
        val row = photo("preparation:v1:line", "{}")
        for ((actor, intent) in listOf("other" to "action", "staff1" to "another")) {
            val job = PreparationDeliveryJob(intentId = intent, venueId = "v1", staffId = actor, deviceId = "d1", commands = emptyList())
            val delivery = photo("preparation:v1:delivery:action", PreparationPeerProtocol.json.encodeToString(PreparationDeliveryJob.serializer(), job))
            assertNotNull(runCatching { validatePreparationSnapshots("action", "v1", "staff1", listOf(row, delivery)) }.exceptionOrNull())
        }
    }
    @Test fun `delivery record is additive to the hundred product action limit`() {
        val rows = (0..<100).map { com.avoqado.pos.core.data.local.database.CachedPayloadEntity("preparation:v1:line:$it", "v1", "{}", 100) }
        val job = PreparationDeliveryJob(intentId = "action", venueId = "v1", staffId = "staff1", deviceId = "d1", commands = emptyList())
        val delivery = com.avoqado.pos.core.data.local.database.CachedPayloadEntity("preparation:v1:delivery:action", "v1",
            PreparationPeerProtocol.json.encodeToString(PreparationDeliveryJob.serializer(), job), 100)
        validatePreparationSnapshots("action", "v1", "staff1", rows + delivery)
    }
    @Test fun `transaction predecessor prevents stale selection from overwriting another peer`() {
        val job = preparationDeliveryJob("v1", "staff1", "d1", "action", listOf(row), PreparationAction.RELEASE,
            1, null, null, com.avoqado.pos.printing.routing.PrintConfig())
        fun photo(local: PreparationLocalLine) = com.avoqado.pos.core.data.local.database.CachedPayloadEntity(
            "preparation:v1:${row.stableKey}", "v1", PreparationPeerProtocol.json.encodeToString(PreparationLocalLine.serializer(), local), 100)
        val next = photo(PreparationLocalLine(row, listOf(PreparationEffect("action", 0, PreparationAction.RELEASE, 1))))
        validatePreparationPredecessors(job, listOf(next), listOf(photo(PreparationLocalLine(row))))
        val other = photo(PreparationLocalLine(row, listOf(PreparationEffect("another", 0, PreparationAction.RELEASE, 1))))
        assertNotNull(runCatching { validatePreparationPredecessors(job, listOf(next), listOf(other)) }.exceptionOrNull())
        assertNotNull(runCatching { validatePreparationPredecessors(job, listOf(next), emptyList()) }.exceptionOrNull())
    }
    @Test fun `rejected predecessor keeps later kitchen work visible as a review requirement`() {
        val released = applyPreparationPeerProgress(PreparationLocalLine(row), item, command)
        val started = released.copy(effects = released.effects + PreparationEffect("cooking", 1, PreparationAction.START, 1))
        val rejected = applyPreparationPeerProgress(started, item, command.copy(phase = "REJECTED"))
        assertEquals(listOf("cooking"), rejected.effects.map { it.intentId })
        assertNotNull(runCatching { rejected.projected() }.exceptionOrNull())
    }

    @Test fun `urgency is exact per component with variable held units and a versioned receipt`() {
        val sibling = row.copy(id = "dessert", externalId = "sync:r:0:g:dessert", orderPromotionId = "combo",
            quantity = 2, preparation = PreparationCounts(HELD = 2))
        assertEquals(listOf(sibling), selectUrgentProducts(listOf(row, sibling), setOf(sibling.urgencyProductKey)))
        val urgent = preparationDeliveryJob("v1", "staff1", "d1", "urgent", listOf(row, sibling), PreparationAction.URGENT,
            1, null, null, com.avoqado.pos.printing.routing.PrintConfig())
        assertEquals(listOf(3, 2), urgent.paper!!.planes.single().lines.map { it.quantity })
        assertTrue(urgent.paper!!.orderType.startsWith("URGENTE"))
        val wire = urgent.commands.single()
        assertEquals(2, wire.version)
        assertFalse(PreparationPeerProtocol.acknowledged("""{"v":1,"status":"ok","deliveryId":"urgent:0","phase":"ACTION"}""", wire))
        assertTrue(PreparationPeerProtocol.acknowledged("""{"v":2,"status":"ok","deliveryId":"urgent:0","phase":"ACTION"}""", wire))
    }
    @Test fun `urgent selection requires all stations and excludes ready station without touching siblings`() {
        val first = row.copy(stationCount = 2)
        val second = first.copy(stationId = "bar", sourceKey = "round:r:bar", preparation = PreparationCounts(READY = 3))
        assertNotNull(runCatching { selectUrgentProducts(listOf(first), setOf(first.urgencyProductKey)) }.exceptionOrNull())
        assertEquals(listOf(first), selectUrgentProducts(listOf(first, second), setOf(first.urgencyProductKey)))
    }
    @Test fun `legacy state transition preserves a known urgency at the same revision`() {
        val counts = PreparationCounts(PENDING = 3, urgency = PreparationUrgency("urgent"))
        val base = row.copy(preparation = counts, preparationRevision = 1)
        val legacy = item.copy(before = PreparationCounts(PENDING = 3), expectedRevision = 1)
        val move = command.copy(intentId = "start", action = PreparationAction.START, items = listOf(legacy))
        val updated = applyPreparationPeerProgress(PreparationLocalLine(base), legacy, move).projected()
        assertEquals(1, updated.preparation.PREPARING)
        assertEquals(counts.urgency, updated.preparation.urgency)
        assertNotNull(runCatching { applyPreparationPeerProgress(PreparationLocalLine(base), legacy,
            move.copy(version = 2)) }.exceptionOrNull())
    }


    /** hz:9a3fa1e1:D2: decía «LIBERAR · Postres» sin mesa y cocina tenía que buscar la comanda por folio. */
    @Test fun `la hoja de liberar y la de urgente dicen la mesa, y sin saberla quedan como antes`() {
        val config = com.avoqado.pos.printing.routing.PrintConfig()
        fun tipo(accion: PreparationAction, etiqueta: String?) = preparationDeliveryJob("v1", "staff1", "d1", "a1", listOf(row), accion,
            1, null, null, config, letrero = LetreroDeCocina(etiqueta, nota = null)).paper!!.orderType
        assertEquals("Mesa M4 · LIBERAR · Con el postre", tipo(PreparationAction.RELEASE, "Mesa M4"))
        assertEquals("Juan · URGENTE · Con el postre", tipo(PreparationAction.URGENT, "Juan"))
        for (sinSaberla in listOf(null, " ")) assertEquals("LIBERAR · Con el postre", tipo(PreparationAction.RELEASE, sinSaberla))
    }

    @Test fun `hz15ec4b14 D25 la hoja de liberar y la de urgente llevan la nota de la cuenta, y sin nota quedan igual`() {
        val config = com.avoqado.pos.printing.routing.PrintConfig()
        fun encabezado(accion: PreparationAction, nota: String?) = preparationDeliveryJob("v1", "staff1", "d1", "a1", listOf(row), accion,
            1, null, null, config, letrero = LetreroDeCocina(null, nota)).paper!!.encabezado
        for (accion in listOf(PreparationAction.RELEASE, PreparationAction.URGENT)) {
            assertEquals(com.avoqado.pos.core.domain.printing.lineasDeNota("alérgico a la nuez"), encabezado(accion, " alérgico a\nla nuez "))
            assertEquals(null, encabezado(accion, null))
            assertEquals(null, encabezado(accion, "  "))
        }
    }

    @Test fun `D17 la cocina que libera desde su pantalla no manda el papel LIBERAR, la caja si`() {
        val config = com.avoqado.pos.printing.routing.PrintConfig()
        val caja = preparationDeliveryJob("v1", "staff1", "d1", "a1", listOf(row), PreparationAction.RELEASE, 1, null, null, config)
        val cocina = preparationDeliveryJob("v1", "staff1", "d1", "a2", listOf(row), PreparationAction.RELEASE, 1, null, null, config,
            withPaper = false)
        assertNotNull(caja.paper)
        assertEquals(null, cocina.paper)
        assertEquals("NONE", cocina.paperState)
        assertEquals(caja.commands.size, cocina.commands.size) // las otras pantallas se enteran igual por el WiFi
    }

    /**
     * hz:6ee38407:D2 «un solo jefe»: la caja encola dos «Liberar» y la cocina termina antes de que lleguen. El SERVIDOR acusa los DOS
     * (un «Liberar» sobre una fila sin nada retenido es «ya estaba»), así que la pantalla por WiFi no queda con un hueco.
     */
    @Test fun `D2 dos liberar encolados de la caja que el SERVIDOR acusa los dos no dejan hueco`() {
        val conPrimero = applyPreparationPeerProgress(PreparationLocalLine(row), item, command)
        val item2 = item.copy(expectedRevision = 1, before = PreparationCounts(HELD = 2, PENDING = 1))
        val segundo = command.copy(intentId = "dos", deliveryId = "dos:0", quantity = 2, items = listOf(item2))
        val conAmbos = applyPreparationPeerProgress(conPrimero, item2, segundo)

        val primeroAcusado = applyPreparationPeerProgress(conAmbos, item, command.copy(phase = "ACKED"))
        val ambosAcusados = applyPreparationPeerProgress(primeroAcusado, item2, segundo.copy(phase = "ACKED"))

        assertEquals(2, ambosAcusados.projected().preparationRevision)
        assertEquals(PreparationCounts(PENDING = 3), ambosAcusados.projected().preparation)
    }

    // hz:74e85c6b:D2: el avance pudo llegar antes que la comanda, o en desorden. `conciliar` lo aplica cuando embona y nunca lanza.
    private fun liberaUno(id: String, revision: Int, antes: PreparationCounts, fase: String = "ACTION") = PreparationPeerProgress(
        venueId = "v1", deviceId = "d2", staffId = "staff2", deliveryId = "$id:0", intentId = id, phase = fase,
        action = PreparationAction.RELEASE, quantity = 1,
        items = listOf(PreparationPeerItem(row.sourceKey!!, row.externalId!!, row.stationId, 2, revision, antes)))
    private val dosRetenidos = PreparationLocalLine(row.copy(quantity = 2, preparation = PreparationCounts(HELD = 2)))
    private val primera get() = liberaUno("a", 0, PreparationCounts(HELD = 2))
    private val segunda get() = liberaUno("b", 1, PreparationCounts(HELD = 1, PENDING = 1))

    @Test fun `conciliar dos liberar en desorden deja las dos liberadas`() {
        val hecha = conciliar(dosRetenidos, listOf(segunda, primera)).projected()
        assertEquals(PreparationCounts(PENDING = 2), hecha.preparation); assertEquals(2, hecha.preparationRevision)
    }
    @Test fun `conciliar dos veces da lo mismo`() {
        val una = conciliar(dosRetenidos, listOf(segunda, primera))
        assertEquals(una, conciliar(una, listOf(segunda, primera)))
    }
    @Test fun `conciliar deja esperando el avance adelantado al que le falta su anterior`() {
        assertEquals(dosRetenidos, conciliar(dosRetenidos, listOf(segunda)))
    }
    @Test fun `conciliar salta un avance que contradice el estado y sigue con los demas`() {
        val contradice = liberaUno("x", 0, PreparationCounts(HELD = 1, PREPARING = 1))
        assertEquals(PreparationCounts(HELD = 1, PENDING = 1), conciliar(dosRetenidos, listOf(contradice, primera)).projected().preparation)
    }
    @Test fun `conciliar quita el efecto de un recibo rechazado y no lo vuelve a poner`() {
        val con = conciliar(dosRetenidos, listOf(primera))
        assertEquals(1, con.effects.size)
        assertEquals(dosRetenidos, conciliar(con, listOf(primera.copy(phase = "REJECTED"))))
    }
    @Test fun `conciliar no toca lo que ya trae el SERVIDOR ni los avances de otro producto`() {
        val yaListo = PreparationLocalLine(dosRetenidos.base.copy(preparationRevision = 5, preparation = PreparationCounts(READY = 2)))
        assertEquals(yaListo, conciliar(yaListo, listOf(primera, segunda, primera.copy(phase = "ACKED"))))
        val ajeno = primera.copy(items = primera.items.map { it.copy(externalId = "otro") })
        assertEquals(dosRetenidos, conciliar(dosRetenidos, listOf(ajeno)))
    }
    @Test fun `conciliar con una linea cuya proyeccion no cuadra la regresa igual`() {
        val rota = dosRetenidos.copy(effects = listOf(PreparationEffect("z", 3, PreparationAction.RELEASE, 1)))
        assertEquals(rota, conciliar(rota, listOf(primera)))
        assertEquals("y si lo que sobraba era lo rechazado, vuelve a cuadrar", dosRetenidos,
            conciliar(rota, listOf(liberaUno("z", 3, PreparationCounts(HELD = 2), fase = "REJECTED"))))
    }
}
