package com.avoqado.pos.kds.data

import com.avoqado.pos.core.data.lan.*
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.*
import com.avoqado.pos.kds.domain.*
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.printing.data.*
import com.avoqado.pos.printing.routing.*
import io.mockk.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PreparationDeliveryServiceTest {
    private val json = PreparationPeerProtocol.json
    private val row = PreparationLine("local:x", orderId = "order", externalId = "sync:r:0", sourceKey = "round:r:s", stationId = "s",
        orderNumber = "24", productName = "Café", quantity = 3,
        serviceCourse = ServiceCourseSnapshot("dessert", "Con el postre", "STANDARD", preparationVersion = 1), preparation = PreparationCounts(HELD = 3))
    private val config = PrintConfig(stations = listOf(StationInfo("s", "Cocina", hasKitchenDisplay = true)))
    private class Fixture(val service: PreparationDeliveryService, val printer: ReintentoDeComanda,
        val client: ClienteDeComandas, val records: MutableMap<String, CachedPayloadEntity>, val origins: MutableMap<String, SyncIntentEntity>,
        val setVenue: (String) -> Unit, val setAllowed: (Boolean) -> Unit, val cache: CachedPayloadDao,
        val setConnected: (Boolean) -> Unit = {}, val restart: () -> PreparationDeliveryService = { service },
        val acks: MutableSharedFlow<com.avoqado.pos.core.data.sync.SyncAck> = MutableSharedFlow(extraBufferCapacity = 8),
        val transport: TransporteLan? = null, val storageVenue: (String) -> Unit = {},
        /** D16 (Codex r3 #3): se llama DESPUÉS de cada lectura del estado de la cola, con su número; sirve para intercalar un ACK. */
        val afterStatusRead: Array<((Int) -> Unit)?> = arrayOf(null),
        /** hz:nube0000:na45839e: la cola y los avisos de papel que recibió. */
        val outbox: com.avoqado.pos.core.data.sync.SyncOutbox, val marcas: List<JsonObject>,
        /** hz:fb02e3e1:D5: la configuración de impresoras de HOY (la que el dueño corrige), aparte de la que se congeló al liberar. */
        val setVigente: (PrintConfig) -> Unit = {}) {
        fun job(): PreparationDeliveryJob = PreparationPeerProtocol.json.decodeFromString(records.getValue("preparation:v1:delivery:a").json)
    }
    private fun fixture(scope: kotlinx.coroutines.CoroutineScope, paperState: String = "QUEUED", phase: String = "PENDING", urgent: Boolean = false, urgencyPeer: Boolean = false,
        /** D16: estaciones que el SERVIDOR confirma como pantalla; `null` = el servicio se arma sin el estado (como antes). */
        screensFromServer: Set<String>? = null, connected: Boolean = true, ageMs: Long = 0, manualPaper: Boolean = false,
        urgentHeld: Boolean = false, urgentMixed: Boolean = false, stations: PrintConfig = config): Fixture {
        val db = mockk<AvoqadoDatabase>()
        val cache = mockk<CachedPayloadDao>()
        val intents = mockk<SyncIntentDao>()
        val storage = mockk<SecureStorage>()
        val transport = mockk<TransporteLan>(relaxed = true)
        val printer = mockk<ReintentoDeComanda>()
        val configRepo = mockk<PrintConfigRepository>()
        var descargada = stations; var enElPanel = stations
        coEvery { configRepo.refreshConTope(any(), any()) } answers { descargada = enElPanel }
        coEvery { configRepo.savedConfig(any()) } answers { descargada }
        val client = mockk<ClienteDeComandas>()
        val roles = mockk<com.avoqado.pos.core.domain.RoleManager>()
        var allowed = true
        every { roles.hasVenuePermission(any()) } answers { allowed }
        var venue = "v1"
        every { storage.venueId } answers { venue }; every { storage.userId } returns "current-waiter"
        every { db.cachedPayloadDao() } returns cache; every { db.syncIntentDao() } returns intents
        every { transport.deviceId } returns "d1"
        every { transport.peers } returns MutableStateFlow(listOf(LanPeer("kds", "10.0.0.2", 9000, kdsStations = setOf("s"), preparationVersion = 1, urgencyVersion = if (urgencyPeer) 1 else 0)))
        val action = if (urgent || urgentHeld || urgentMixed) PreparationAction.URGENT else PreparationAction.RELEASE
        val selected = when {
            urgent -> row.copy(preparation = PreparationCounts(PENDING = row.quantity))
            urgentMixed -> row.copy(preparation = PreparationCounts(HELD = 2, PENDING = 1))
            else -> row
        }
        val job = preparationDeliveryJob("v1", "original-waiter", "d1", "a", listOf(selected), action, 1, null, null, stations).copy(paperState = paperState,
            manualPaper = manualPaper, createdAtMillis = System.currentTimeMillis() - ageMs)
        val records = mutableMapOf(
            "preparation_capabilities:v1" to CachedPayloadEntity("preparation_capabilities:v1", "v1", """{"version":1,"enabled":true,"urgencyVersion":1}""", 100),
            "preparation:v1:delivery:a" to CachedPayloadEntity("preparation:v1:delivery:a", "v1", json.encodeToString(PreparationDeliveryJob.serializer(), job), 100),
            "preparation:v1:${row.stableKey}" to CachedPayloadEntity("preparation:v1:${row.stableKey}", "v1", json.encodeToString(PreparationLocalLine.serializer(),
                PreparationLocalLine(selected, listOf(PreparationEffect("a", 0, action, 1)))), 100))
        val origins = mutableMapOf("a" to SyncIntentEntity("a", "v1", "original-waiter", 1, "KDS_ITEM_PROGRESS", "{}", status = phase))
        coEvery { cache.get(any()) } coAnswers { records[firstArg()] }
        coEvery { cache.preparationDeliveries(any(), any(), any()) } coAnswers {
            records.values.filter { it.cacheKey.startsWith(secondArg<String>()) && it.cacheKey > thirdArg<String>() &&
                !json.decodeFromString<PreparationDeliveryJob>(it.json).done }.take(50)
        }
        coEvery { cache.preparationSnapshots(any(), any()) } coAnswers { secondArg<List<String>>().mapNotNull { records[it] } }
        coEvery { cache.upsert(any()) } coAnswers { val value = firstArg<CachedPayloadEntity>(); records[value.cacheKey] = value }
        coEvery { cache.preparationPaperCount(any(), any()) } coAnswers {
            records.values.count { it.venueId == firstArg<String>() && it.cacheKey.startsWith(secondArg<String>()) &&
                json.decodeFromString<PreparationDeliveryJob>(it.json).paperState in setOf("QUEUED", "PRINTING", "FAILED", "UNCERTAIN", "REVIEW") }
        }
        coEvery { cache.preparationPaperPage(any(), any(), any()) } coAnswers {
            records.values.filter { it.venueId == firstArg<String>() && it.cacheKey.startsWith(secondArg<String>()) &&
                it.cacheKey > thirdArg<String>() && json.decodeFromString<PreparationDeliveryJob>(it.json).paperState in
                setOf("QUEUED", "PRINTING", "FAILED", "UNCERTAIN", "REVIEW") }.sortedBy { it.cacheKey }.take(21)
        }
        val afterStatusRead = arrayOf<((Int) -> Unit)?>(null)
        var statusReads = 0
        coEvery { intents.preparationStatuses(any(), any()) } coAnswers {
            secondArg<List<String>>().mapNotNull { origins[it] }.also { afterStatusRead[0]?.invoke(++statusReads) }
        }
        coEvery { printer.reintentar(any(), any(), any()) } returns EstadoDeComanda.Salio
        coEvery { client.enviar(any(), any(), any()) } coAnswers {
            val command = json.decodeFromString<PreparationPeerProgress>(secondArg())
            json.encodeToString(PreparationPeerAck.serializer(), PreparationPeerAck(status = "ok", deliveryId = command.deliveryId, phase = command.phase))
        }
        val screens = screensFromServer?.let { set -> mockk<EstadoDePantallasDeCocina>().also { every { it.esPantallaDelServidor(any()) } answers { firstArg<String>() in set } } }
        var online = connected
        val monitor = mockk<com.avoqado.pos.core.util.ConnectivityMonitor>().also { every { it.isFullyConnected } answers { online } }
        val acks = MutableSharedFlow<com.avoqado.pos.core.data.sync.SyncAck>(extraBufferCapacity = 8)
        val marcas = mutableListOf<JsonObject>()
        val outbox = mockk<com.avoqado.pos.core.data.sync.SyncOutbox>().also { every { it.acks } returns acks }
        coEvery { outbox.enqueue("v1", "KDS_TICKET_MARK", capture(marcas), any(), false) } returns "m"
        fun build() = PreparationDeliveryService(db, storage, transport, printer, configRepo, client, roles, screens, monitor, outbox).also { it.useScopeForTest(scope) }
        return Fixture(build(), printer, client, records, origins, { venue = it }, { allowed = it }, cache, { online = it }, ::build, acks, transport,
            afterStatusRead = afterStatusRead, outbox = outbox, marcas = marcas, setVigente = { enElPanel = it })
    }


    @Test fun `urgency retries durable receipt until the kitchen actually displays it`() = runTest {
        val f = fixture(backgroundScope, paperState = "NONE", phase = "ACKED", urgent = true, urgencyPeer = true)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("REVIEW", f.job().paperState)
            coEvery { f.client.enviar(any(), any(), any()) } coAnswers {
                val command = json.decodeFromString<PreparationPeerProgress>(secondArg())
                json.encodeToString(PreparationPeerAck.serializer(), PreparationPeerAck(version = 2, status = "ok", deliveryId = command.deliveryId,
                    phase = command.phase, displayStations = listOf("s")))
            }
            f.service.pass("v1")
            assertEquals("NONE", f.job().paperState); assertTrue(f.job().done)
            assertNull(f.service.notice.value)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `compatible urgent display receipt confirms priority without reprinting active products`() = runTest {
        val f = fixture(backgroundScope, paperState = "NONE", phase = "ACKED", urgent = true, urgencyPeer = true)
        coEvery { f.client.enviar(any(), any(), any()) } coAnswers {
            val command = json.decodeFromString<PreparationPeerProgress>(secondArg())
            json.encodeToString(PreparationPeerAck.serializer(), PreparationPeerAck(version = 2, status = "ok", deliveryId = command.deliveryId,
                phase = command.phase, displayStations = listOf("s")))
        }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("NONE", f.job().paperState); assertTrue(f.job().done)
            assertEquals(setOf("a:0"), f.job().screenReceipts)
            assertEquals(3, json.decodeFromString<PreparationLocalLine>(f.records.getValue("preparation:v1:${row.stableKey}").json).projected().preparation.PENDING)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `active urgency without compatible display stays visible and never repeats cooking paper`() = runTest {
        val f = fixture(backgroundScope, paperState = "NONE", phase = "ACKED", urgent = true)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("REVIEW", f.job().paperState); assertFalse(f.job().done)
            assertTrue(f.job().message!!.contains("avisa a cocina"))
            val issue = f.service.paperPage("v1").items.single()
            assertFalse(issue.canRetry)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
            coVerify(exactly = 0) { f.client.enviar(any(), any(), any()) }
            f.service.resolvePaper("v1", "a", false); f.service.pass("v1")
            assertEquals("CONFIRMED", f.job().paperState)
            assertEquals("current-waiter", f.job().resolvedByStaffId)
        } finally { f.service.stop() }
    }
    @Test fun `stale retry cannot reprint mixed urgent release after it becomes a screen warning`() = runTest {
        val f = fixture(backgroundScope, paperState = "REVIEW", phase = "ACKED")
        val original = f.records.getValue("preparation:v1:delivery:a")
        // A mixed urgency can retain its released-food ticket after printing, but REVIEW
        // now asks for a kitchen acknowledgement, not another copy of that ticket.
        f.records[original.cacheKey] = original.copy(json = json.encodeToString(PreparationDeliveryJob.serializer(),
            f.job().copy(urgencyNeedsScreen = true)))
        try {
            f.service.start("v1")
            assertNotNull(f.job().paper)
            assertFalse(f.service.paperPage("v1").items.single().canRetry)
            assertNotNull(runCatching { f.service.resolvePaper("v1", "a", true) }.exceptionOrNull())
            assertEquals("REVIEW", f.job().paperState); assertNull(f.job().resolvedByStaffId)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
            f.service.resolvePaper("v1", "a", false)
            assertEquals("CONFIRMED", f.job().paperState)
        } finally { f.service.stop() }
    }
    @Test fun `generic POS ack keeps selected release paper and never prints it twice`() = runTest {
        val f = fixture(backgroundScope)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertFalse(f.job().done)
            coVerify(exactly = 1) { f.printer.reintentar(match { it.planes.single().lines.single().quantity == 1 && it.config.stations.single().respaldoLocal }, 1, any()) }
            f.service.pass("v1")
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
            assertEquals("original-waiter", f.job().staffId)
            assertEquals(listOf("a"), f.origins.keys.toList())
        } finally { f.service.stop() }
    }
    @Test fun `only a durable display receipt may suppress screen-only release paper`() = runTest {
        val f = fixture(backgroundScope)
        coEvery { f.client.enviar(any(), any(), any()) } coAnswers {
            val command = json.decodeFromString<PreparationPeerProgress>(secondArg())
            json.encodeToString(PreparationPeerAck.serializer(), PreparationPeerAck(status = "ok", deliveryId = command.deliveryId, phase = command.phase, displayStations = listOf("s")))
        }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertEquals(setOf("a:0"), f.job().screenReceipts)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `process death during printing becomes visible uncertainty and does not repeat paper`() = runTest {
        val f = fixture(backgroundScope, paperState = "PRINTING")
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("UNCERTAIN", f.job().paperState); assertTrue(f.job().message!!.contains("Revisa el ticket"))
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `business rejection cancels unsent paper and propagates correction with original actor`() = runTest {
        val f = fixture(backgroundScope, phase = "REJECTED")
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("REJECTED", f.job().phase); assertEquals("CANCELLED", f.job().paperState)
            coVerify { f.client.enviar(any(), match { json.decodeFromString<PreparationPeerProgress>(it).let { c -> c.phase == "REJECTED" && c.staffId == "original-waiter" } }, any()) }
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `venue change after socket response suspends paper without dropping original job`() = runTest {
        val f = fixture(backgroundScope)
        coEvery { f.client.enviar(any(), any(), any()) } coAnswers { f.setVenue("v2"); null }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState); assertEquals("v1", f.job().venueId)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `failed release paper preserves remaining copies for explicit retry`() = runTest {
        val f = fixture(backgroundScope)
        coEvery { f.printer.reintentar(any(), any(), any()) } coAnswers {
            val work = firstArg<TrabajoPendiente>().copy(copiasPendientes = mapOf("s" to 1))
            EstadoDeComanda.NoSalio(listOf("Cocina"), "Sin papel", "24", work)
        }
        try {
            f.service.start("v1"); f.service.pass("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState); assertEquals(1, f.job().paper!!.copiasPendientes["s"])
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `known peer without receipt cannot finish terminal delivery`() = runTest {
        val f = fixture(backgroundScope, phase = "ACKED")
        coEvery { f.client.enviar(any(), any(), any()) } returns null
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertFalse(f.job().done)
        } finally { f.service.stop() }
    }
    @Test fun `role revoked cannot resolve uncertain paper or adopt original actor`() = runTest {
        val f = fixture(backgroundScope, paperState = "UNCERTAIN")
        try {
            f.service.start("v1"); f.setAllowed(false)
            assertNotNull(runCatching { f.service.resolvePaper("v1", "a", true) }.exceptionOrNull())
            assertEquals("UNCERTAIN", f.job().paperState); assertNull(f.job().resolvedByStaffId)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `role revoked during saved job read cannot resolve or print paper`() = runTest {
        val f = fixture(backgroundScope, paperState = "UNCERTAIN")
        coEvery { f.cache.get("preparation:v1:delivery:a") } coAnswers {
            f.setAllowed(false); f.records["preparation:v1:delivery:a"]
        }
        try {
            f.service.start("v1")
            assertNotNull(runCatching { f.service.resolvePaper("v1", "a", true) }.exceptionOrNull())
            assertEquals("UNCERTAIN", f.job().paperState); assertNull(f.job().resolvedByStaffId)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `paper review paginates every ticket with total and venue scope`() = runTest {
        val f = fixture(backgroundScope)
        val original = f.job()
        for (index in 1..46) {
            val id = "a-" + index.toString().padStart(3, '0')
            val key = "preparation:v1:delivery:$id"
            f.records[key] = CachedPayloadEntity(key, "v1", json.encodeToString(PreparationDeliveryJob.serializer(),
                original.copy(intentId = id, paperState = "FAILED")), 100)
        }
        f.records["preparation:v2:delivery:foreign"] = CachedPayloadEntity("preparation:v2:delivery:foreign", "v2",
            json.encodeToString(PreparationDeliveryJob.serializer(), original.copy(venueId = "v2")), 100)
        try {
            f.service.start("v1")
            val ids = mutableListOf<String>(); var cursor: String? = null
            do {
                val page = f.service.paperPage("v1", cursor)
                assertEquals(47, page.total); assertTrue(page.items.size <= 20)
                ids += page.items.map { it.intentId }
                if (!page.hasMore) break
                cursor = page.cursor; assertNotNull(cursor)
            } while (true)
            assertEquals(47, ids.size); assertEquals(47, ids.toSet().size); assertFalse("foreign" in ids)
        } finally { f.service.stop() }
    }

    // D16 de Flautas (20-nov): liberar un tiempo a una cocina de SOLO pantalla y sin impresora. Con internet, la caja espera el
    // «sí» del servidor antes de decidir el papel y, con él, no avisa «Esa estación no tiene impresora». En duda, avisa.
    private fun withoutPrinter(f: Fixture) {
        coEvery { f.printer.reintentar(any(), any(), any()) } coAnswers {
            EstadoDeComanda.NoSalio(listOf("Cocina"), ReintentoDeComanda.CAUSA_SIN_IMPRESORA, "24")
                .also { it.saltados = firstArg<TrabajoPendiente>().planes }
        }
    }
    private fun acked(f: Fixture) { f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_ACKED) }

    @Test fun `D16 con internet espera el si del servidor y no avisa que falta impresora`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("sin el si del servidor no se decide el papel", "QUEUED", f.job().paperState)
            assertNull(f.job().message); assertNull(f.service.notice.value)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
            acked(f); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertNull(f.job().message); assertNull(f.service.notice.value)
            assertTrue(f.job().done)
            assertTrue("no entra a los papeles por revisar", f.service.paperPage("v1").items.isEmpty())
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 el si de su intent la despierta sin esperar al reloj`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        try {
            // Sólo el reloj de 30 s y el ACK: la primera pasada la deja esperando; el siguiente turno del reloj es a los 30 s.
            f.service.start("v1"); runCurrent()
            assertEquals("QUEUED", f.job().paperState)
            acked(f); f.acks.emit(com.avoqado.pos.core.data.sync.SyncAck("a", "ACKED")); runCurrent()
            assertEquals("DONE", f.job().paperState); assertNull(f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 el rechazo de su intent la despierta y sale como rechazo`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        try {
            f.service.start("v1"); runCurrent()
            f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_REJECTED, message = "Otro aparato cambió el producto")
            f.acks.emit(com.avoqado.pos.core.data.sync.SyncAck("a", "REJECTED")); runCurrent()
            assertEquals("CANCELLED", f.job().paperState); assertTrue(f.service.notice.value!!.contains("no fue aceptada"))
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 sin internet avisa en el acto como hoy`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), connected = false); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D2 sin en que imprimir la liberacion queda por revisar hasta que su pantalla la ensena`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), connected = false); withoutPrinter(f)
        try {
            f.contesta { null } // apagada
            f.service.start("v1"); f.service.pass("v1")
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.notice.value)
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.paperPage("v1").items.single().message)
            // Se prendió y la recibió, pero la comanda de ese producto todavía va en camino (o su versión de la app la tiró): no la enseña.
            f.contesta { it.recibido() }
            f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            f.contesta { it.recibido(ensena = listOf("s")) }
            f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertNull(f.job().message)
            assertNull(f.service.notice.value); assertTrue(f.service.paperPage("v1").items.isEmpty())
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    /**
     * Codex código r1 #5: un producto que va a la barra (sólo pantalla, «s») y a la parrilla (sólo impresora, «p») se libera de un toque:
     * una tarea con DOS avisos y dos hojas. La de la parrilla sale en su impresora; la barra no tiene en qué imprimir.
     */
    private val dosEstaciones = PrintConfig(stations = config.stations + StationInfo("p", "Parrilla", printerId = "p1"))
    private fun enDosEstaciones(f: Fixture) {
        f.libera(row, row.copy(id = "local:y", sourceKey = "round:r:p", stationId = "p"), en = dosEstaciones)
        coEvery { f.printer.reintentar(any(), any(), any()) } coAnswers {
            EstadoDeComanda.NoSalio(listOf("Cocina"), ReintentoDeComanda.CAUSA_SIN_IMPRESORA, "24")
                .also { it.saltados = firstArg<TrabajoPendiente>().planes.filter { plan -> plan.stationId == "s" } }
        }
    }
    private fun Fixture.libera(vararg renglones: PreparationLine, en: PrintConfig = config, accion: PreparationAction = PreparationAction.RELEASE,
        letrero: com.avoqado.pos.core.domain.printing.LetreroDeCocina? = null) {
        val tarea = preparationDeliveryJob("v1", "original-waiter", "d1", "a", renglones.toList(), accion, 1, null, null, en, letrero = letrero)
        records["preparation:v1:delivery:a"] = CachedPayloadEntity("preparation:v1:delivery:a", "v1", json.encodeToString(PreparationDeliveryJob.serializer(), tarea), 100)
        for (r in renglones) records["preparation:v1:${r.stableKey}"] = CachedPayloadEntity("preparation:v1:${r.stableKey}", "v1", json.encodeToString(
            PreparationLocalLine.serializer(), PreparationLocalLine(r, listOf(PreparationEffect("a", 0, accion, 1)))), 100)
    }
    private fun Fixture.contesta(ack: (PreparationPeerProgress) -> PreparationPeerAck?) = coEvery { client.enviar(any(), any(), any()) } coAnswers {
        ack(json.decodeFromString<PreparationPeerProgress>(secondArg()))?.let { json.encodeToString(PreparationPeerAck.serializer(), it) }
    }
    private fun PreparationPeerProgress.recibido(ensena: List<String> = emptyList()) =
        PreparationPeerAck(version = version, status = "ok", deliveryId = deliveryId, phase = phase, displayStations = ensena)
    /** hz:15ec4b14:D25 (Codex r2): una pantalla sin actualizar enseña el platillo sin la alergia. Su recibo no calla el papel. */
    @Test fun `con nota solo calla el papel la pantalla que la ensena`() {
        for (nota in listOf(false, true)) runTest {
            val f = fixture(backgroundScope)
            f.libera(row, letrero = com.avoqado.pos.core.domain.printing.LetreroDeCocina("Mesa 4", "sin nuez"))
            f.contesta { it.recibido(listOf("s")).copy(nota = nota) }
            try {
                f.service.start("v1"); f.service.pass("v1")
                assertEquals("DONE", f.job().paperState)
                coVerify(exactly = if (nota) 0 else 1) { f.printer.reintentar(match { it.encabezado.orEmpty().single().contains("sin nuez") }, any(), any()) }
            } finally { f.service.stop() }
        }
    }
    @Test fun `D2 al volver internet se quita aunque la cocina la haya terminado antes de que se le volviera a mandar`() {
        // La pantalla contesta «recibida» y ya no la enseña.
        for (esPantalla in listOf(true, false)) runTest {
            val f = fixture(backgroundScope, screensFromServer = if (esPantalla) setOf("s") else emptySet(), connected = false, stations = dosEstaciones)
            enDosEstaciones(f)
            try {
                f.service.start("v1"); f.service.pass("v1")
                assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.notice.value)
                acked(f); f.service.pass("v1")
                assertEquals("sólo si el SERVIDOR dice que esa estación es pantalla", if (esPantalla) "DONE" else "FAILED", f.job().paperState)
                assertEquals(esPantalla, f.service.notice.value == null); assertEquals(esPantalla, f.service.paperPage("v1").items.isEmpty())
                coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
            } finally { f.service.stop() }
        }
    }
    @Test fun `D2 el aviso se quita cuando la pantalla ensena lo suyo aunque el producto vaya tambien a una impresora`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), connected = false, stations = dosEstaciones); enDosEstaciones(f)
        try {
            f.contesta { null } // apagada
            f.service.start("v1"); f.service.pass("v1")
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.notice.value)
            assertEquals("«Reimprimir» no repite la hoja de la parrilla, que sí salió", listOf("s"), f.job().paper!!.planes.map { it.stationId })
            // Se prendió: enseña lo de la barra; lo de la parrilla sólo lo recibe (esa estación no tiene pantalla).
            f.contesta { it.recibido(ensena = listOf("s").filter { s -> s == it.items.first().stationId }) }
            f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertNull(f.job().message)
            assertNull(f.service.notice.value); assertTrue(f.service.paperPage("v1").items.isEmpty())
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    /**
     * hz:fb02e3e1:D5: la parrilla («p») truena y la barra («s», sólo pantalla) no tiene en qué imprimir. «Reimprimir» saca la de la parrilla;
     * otro «Reimprimir» sólo puede intentar la de la barra: repetir la de la parrilla es un platillo de más.
     */
    @Test fun `Reimprimir no repite la hoja que ya salio y dice que estacion falta`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = emptySet(), connected = false, stations = dosEstaciones)
        f.libera(row, row.copy(id = "local:y", sourceKey = "round:r:p", stationId = "p"), en = dosEstaciones)
        val mandadas = mutableListOf<List<String?>>(); var parrillaTruena = true
        coEvery { f.printer.reintentar(any(), any(), any()) } coAnswers {
            val hoja = firstArg<TrabajoPendiente>(); mandadas += hoja.planes.map { it.stationId }.sortedBy { it }
            // Como la de verdad: lo que truena vuelve en `trabajo`; lo que no tiene impresora, en `saltados` (y su nombre en `trabajo.saltadas`).
            // De respaldo, `ComandaPrinter` no mira la impresora de la estación sino la de la default (aquí no hay).
            val tronaron = hoja.planes.filter { it.stationId == "p" && parrillaTruena }
            val saltados = hoja.planes.filter { plan -> plan.stationId == "s" && hoja.config.stations.first { it.id == "s" }.let { it.printerId == null || it.respaldoLocal } }
            val nombres = (tronaron.map { "Parrilla" } + saltados.map { "Cocina" } + hoja.saltadas).distinct()
            if (nombres.isEmpty()) EstadoDeComanda.Salio
            else EstadoDeComanda.NoSalio(nombres, if (tronaron.isEmpty()) ReintentoDeComanda.CAUSA_SIN_IMPRESORA else "Sin papel", "24",
                if (tronaron.isEmpty()) null else hoja.copy(planes = tronaron, saltadas = saltados.map { "Cocina" })).also { it.saltados = saltados }
        }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            parrillaTruena = false
            f.service.resolvePaper("v1", "a", true); f.service.pass("v1")
            assertEquals("la de la barra sigue faltando", "FAILED", f.job().paperState)
            assertEquals(listOf("s"), f.job().paper!!.planes.map { it.stationId })
            assertEquals("Falta en Cocina. ${ReintentoDeComanda.CAUSA_SIN_IMPRESORA}", f.job().message)
            f.service.resolvePaper("v1", "a", true); f.service.pass("v1")
            assertEquals(listOf(listOf("p", "s"), listOf("p", "s"), listOf("s")), mandadas.map { it.map { id -> id!! } })
            assertEquals("y lo sigue diciendo", "Falta en Cocina. ${ReintentoDeComanda.CAUSA_SIN_IMPRESORA}", f.job().message)
            // El dueño le pone impresora en el panel. Visto en la D3: con la configuración congelada seguía «sin impresora» para siempre.
            f.setVigente(PrintConfig(stations = dosEstaciones.stations.map { if (it.id == "s") it.copy(printerId = "p2") else it }))
            f.service.resolvePaper("v1", "a", true); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertEquals(listOf("s"), mandadas.last())
        } finally { f.service.stop() }
    }
    @Test fun `D2 con internet lo de la pantalla espera el si y no avisa aunque la otra hoja haya salido`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), stations = dosEstaciones); enDosEstaciones(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) } // la parrilla no espera a nadie
            assertEquals("QUEUED", f.job().paperState); assertNull(f.job().message); assertNull(f.service.notice.value)
            assertTrue("la despierta el «sí» del SERVIDOR", f.service.estaEnEspera("a"))
            acked(f); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertNull(f.service.notice.value); assertTrue(f.service.paperPage("v1").items.isEmpty())
            coVerify(exactly = 1) { f.printer.reintentar(match { it.planes.any { plan -> plan.stationId == "p" } }, any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D2 una liberacion rechazada deja de esperar a su pantalla y dice el rechazo`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), connected = false); withoutPrinter(f)
        try {
            f.contesta { null }
            f.service.start("v1"); f.service.pass("v1")
            f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_REJECTED, message = "Otro aparato cambió el producto")
            f.contesta { it.recibido(ensena = listOf("s")) }
            f.service.pass("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            assertTrue(f.job().message!!, f.job().message!!.contains("no fue aceptada"))
        } finally { f.service.stop() }
    }

    // MARK: - hz:74e85c6b:D2 (Codex código r1 #2): el aparato que recibió un avance y cuya respuesta se perdió

    @Test fun `D2 un aviso sin respuesta no se da por terminado hasta decirle a ese aparato como acabo`() = runTest {
        val f = fixture(backgroundScope, paperState = "NONE")
        val llegan = mutableListOf<String>(); val pantalla = f.transport!!.peers.value
        try {
            f.contesta { llegan += it.phase; null } // lo guardó y su «recibido» no volvió
            f.service.start("v1"); f.service.pass("v1")
            assertEquals(setOf("ACTION"), llegan.toSet())
            // Se apaga, y el SERVIDOR rechaza el avance.
            every { f.transport.peers } returns MutableStateFlow(emptyList())
            f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_REJECTED, message = "Otro aparato cambió el producto")
            f.service.pass("v1")
            assertFalse("falta decírselo a esa pantalla", f.job().done)
            every { f.transport.peers } returns MutableStateFlow(pantalla)
            f.contesta { llegan += it.phase; it.recibido() }
            f.service.pass("v1")
            assertEquals("REJECTED", llegan.last()); assertTrue(f.job().done)
        } finally { f.service.stop() }
    }
    // Codex código r2 #4: lo pudo guardar horas después de que se hizo. Si lo rechazaron se le espera lo que vive su recibo; si se confirmó, o si
    // lo primero que se le mandó ya fue el rechazo, no hay nada que corregirle (y las tareas no se juntan por un aparato que ya se fue).
    @Test fun `D2 al que no contesto se le espera 7 dias, solo si guardo algo que rechazaron`() = runTest {
        data class Caso(val horas: Long, val loRecibioAntes: Boolean, val acabo: String, val termina: Boolean)
        for (c in listOf(Caso(13, true, "REJECTED", false), Caso(8 * 24, true, "REJECTED", true), Caso(13, true, "ACKED", true), Caso(1, false, "REJECTED", true))) {
            val f = fixture(backgroundScope, paperState = "NONE", ageMs = c.horas * 60 * 60 * 1_000)
            fun acaba() { f.origins["a"] = f.origins.getValue("a").copy(status = c.acabo) }
            try {
                f.contesta { null }
                if (!c.loRecibioAntes) acaba()
                f.service.start("v1"); f.service.pass("v1")
                every { f.transport!!.peers } returns MutableStateFlow(emptyList())
                acaba(); f.service.pass("v1")
                assertEquals("$c", c.termina, f.job().done)
            } finally { f.service.stop() }
        }
    }
    // Codex código r2 #2: la tarea ya vio que lo rechazaron y después su intent se limpió; lo que falta es decírselo a la pantalla que guardó el avance.
    @Test fun `D2 un rechazo que la tarea ya vio se dice aunque su intent ya no este`() = runTest {
        val f = fixture(backgroundScope, paperState = "NONE")
        val llegan = mutableListOf<String>(); val pantalla = f.transport!!.peers.value
        try {
            f.contesta { llegan += it.phase; null }
            f.service.start("v1"); f.service.pass("v1")
            every { f.transport.peers } returns MutableStateFlow(emptyList())
            f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_REJECTED, message = "Otro aparato cambió el producto")
            f.service.pass("v1")
            val aviso = f.job().message
            f.origins.remove("a")
            f.service.pass("v1")
            assertFalse(f.job().done); assertEquals(aviso, f.job().message)
            every { f.transport.peers } returns MutableStateFlow(pantalla)
            f.contesta { llegan += it.phase; it.recibido() }
            f.service.pass("v1")
            assertEquals("REJECTED", llegan.last()); assertTrue(f.job().done)
        } finally { f.service.stop() }
    }
    // Codex código r3 #6: esa tableta contestó «recibido» y el negocio la retiró. A los 7 días nadie guarda ya ese recibo: ni se le espera, ni se le
    // ofrece un avance viejo a la que llegue después.
    @Test fun `D2 a los 7 dias una entrega termina aunque quien la recibio ya no exista, y no se le manda a un aparato nuevo`() = runTest {
        val f = fixture(backgroundScope, paperState = "NONE")
        val llegan = mutableListOf<String>(); val pantalla = f.transport!!.peers.value.single()
        fun hay(vararg aparatos: LanPeer) = every { f.transport.peers } returns MutableStateFlow(aparatos.toList())
        fun deHace(dias: Long, papel: String = "NONE") {
            val key = "preparation:v1:delivery:a"
            f.records[key] = f.records.getValue(key).copy(json = json.encodeToString(PreparationDeliveryJob.serializer(),
                f.job().copy(createdAtMillis = System.currentTimeMillis() - dias * 24 * 60 * 60 * 1_000, paperState = papel)))
        }
        try {
            f.contesta { llegan += it.phase; it.recibido() }
            f.service.start("v1"); f.service.pass("v1")
            hay(); f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_ACKED)
            f.service.pass("v1")
            assertEquals(listOf("ACTION"), llegan); assertFalse("todavía se le espera", f.job().done)
            deHace(6); f.service.pass("v1")
            assertFalse("a los 6 días también", f.job().done)

            f.origins.remove("a") // la limpieza de la cola
            hay(pantalla.copy(deviceId = "nueva"))
            deHace(7, papel = "FAILED"); f.service.pass("v1")
            assertFalse("su hoja se sigue debiendo", f.job().done)
            deHace(7); f.service.pass("v1")
            assertEquals(listOf("ACTION"), llegan); assertTrue(f.job().done); assertNull(f.service.notice.value)
        } finally { f.service.stop() }
    }
    // El negocio cierra una semana: al volver, la limpieza de la cola ya se llevó el intent. Con el «sí» ya visto no hay nada que revisar.
    @Test fun `D2 un avance confirmado cuyo intent ya se limpio termina solo y no avisa en cada apertura`() = runTest {
        val f = fixture(backgroundScope, paperState = "NONE")
        try {
            f.contesta { null }
            f.service.start("v1"); f.service.pass("v1") // se le mandó y no contestó
            every { f.transport!!.peers } returns MutableStateFlow(emptyList())
            val key = "preparation:v1:delivery:a"
            f.records[key] = f.records.getValue(key).copy(json = json.encodeToString(PreparationDeliveryJob.serializer(), f.job().copy(phase = "ACKED")))
            f.origins.remove("a")
            f.service.pass("v1")
            assertTrue(f.job().done); assertNull(f.service.notice.value)
        } finally { f.service.stop() }
    }
    // Codex dirección (22-dic): que falte el intent no prueba un rechazo (uno confirmado también se limpia): no se le avisa a nadie.
    @Test fun `D2 si el intent ya no esta y nadie vio su final no se inventa un rechazo`() = runTest {
        val f = fixture(backgroundScope, paperState = "NONE")
        val llegan = mutableListOf<String>()
        f.contesta { llegan += it.phase; it.recibido() }
        f.origins.remove("a")
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertTrue(llegan.toString(), llegan.isEmpty()); assertFalse(f.job().done)
        } finally { f.service.stop() }
    }
    @Test fun `D2 un envio por revisar cuyo intent ya no esta se puede dar por visto, y no reimprimir`() = runTest {
        val f = fixture(backgroundScope, paperState = "UNCERTAIN", phase = "REJECTED")
        try {
            f.service.start("v1"); f.service.pass("v1")
            f.origins.remove("a")
            assertTrue(runCatching { f.service.resolvePaper("v1", "a", reprint = true) }.isFailure)
            f.service.resolvePaper("v1", "a", reprint = false)
            assertEquals("CONFIRMED", f.job().paperState)
        } finally { f.service.stop() }
    }
    @Test fun `D16 si el envio falla a media espera decide en la siguiente pasada`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            f.setConnected(false); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 pasado el tope avisa aunque el servidor no haya contestado`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), ageMs = PreparationDeliveryService.TOPE_DE_LA_ESPERA_MS + 1_000)
        withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 el tope tambien se cuenta con el reloj monotonico`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        var now = 0L; f.service.nanoTime = { now }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            // El reloj de pared dice que apenas pasó nada (se atrasó); el monotónico, que ya pasó el tope.
            now = (PreparationDeliveryService.TOPE_DE_LA_ESPERA_MS + 1_000) * 1_000_000
            f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 un rechazo a media espera sale como rechazo y no imprime`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_REJECTED, message = "Otro aparato cambió el producto")
            f.service.pass("v1")
            assertEquals("CANCELLED", f.job().paperState)
            assertTrue(f.service.notice.value!!.contains("no fue aceptada"))
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 una impresora que truena tras el si sigue avisando`() = runTest {
        val f = fixture(backgroundScope, phase = "ACKED", screensFromServer = setOf("s"))
        coEvery { f.printer.reintentar(any(), any(), any()) } coAnswers {
            // Lo saltado también es de la estación de respaldo confirmada: sólo `trabajo == null` impide callarlo.
            EstadoDeComanda.NoSalio(listOf("Cocina"), "Sin papel", "24", firstArg()).also { it.saltados = firstArg<TrabajoPendiente>().planes }
        }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState); assertEquals("Falta en Cocina. Sin papel", f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 una estacion con impresora no espera el si`() = runTest {
        val withPrinter = PrintConfig(stations = listOf(StationInfo("s", "Cocina", printerId = "p1", hasKitchenDisplay = true)))
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), stations = withPrinter); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 sin confirmacion del servidor avisa en el acto`() = runTest {
        val f = fixture(backgroundScope, phase = "ACKED", screensFromServer = emptySet()); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 reimprimir no espera ni calla`() = runTest {
        val f = fixture(backgroundScope, phase = "ACKED", screensFromServer = setOf("s"), manualPaper = true); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            assertEquals("Falta en Cocina. ${ReintentoDeComanda.CAUSA_SIN_IMPRESORA}", f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 la app murio a media espera y al volver decide`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        f.service.start("v1"); f.service.pass("v1"); f.service.stop()
        assertEquals("QUEUED", f.job().paperState)
        acked(f)
        val again = f.restart()
        try {
            again.start("v1"); again.pass("v1")
            assertEquals("con el si, calla", "DONE", f.job().paperState); assertNull(again.notice.value)
        } finally { again.stop() }
    }
    @Test fun `D16 la app murio a media espera y al volver pasado el tope avisa`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), ageMs = PreparationDeliveryService.TOPE_DE_LA_ESPERA_MS + 1_000)
        withoutPrinter(f)
        val again = f.restart()
        try {
            again.start("v1"); again.pass("v1")
            assertEquals("nunca se queda callada para siempre", "FAILED", f.job().paperState)
            assertEquals(ReintentoDeComanda.CAUSA_SU_PANTALLA, again.notice.value)
        } finally { again.stop() }
    }
    @Test fun `D16 tras el si la copia local refrescada del servidor no manda la liberacion a revisar`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            // Lo que deja `KitchenPreparationRepository.merge` al refrescar del servidor tras el ACK: su fila (revisión +1, la
            // cuenta ya movida) como base y el efecto local descartado.
            val key = "preparation:v1:${row.stableKey}"
            val fromServer = row.copy(preparation = row.preparation.move(PreparationAction.RELEASE, 1, null, null, "a"), preparationRevision = 1)
            f.records[key] = CachedPayloadEntity(key, "v1", json.encodeToString(PreparationLocalLine.serializer(), PreparationLocalLine(fromServer)), 200)
            acked(f); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertNull(f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 urgente de lo retenido espera el si igual que liberar`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), urgentHeld = true); withoutPrinter(f)
        try {
            assertNotNull(f.job().paper); assertEquals(false, f.job().urgencyNeedsScreen)
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            acked(f); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertNull(f.service.notice.value)
        } finally { f.service.stop() }
    }

    @Test fun `D16 una liberacion que espera no se queda atras aunque el cursor avance`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        val original = f.job()
        for (index in 1..60) {
            val id = "b-" + index.toString().padStart(3, '0')
            val key = "preparation:v1:delivery:$id"
            f.records[key] = CachedPayloadEntity(key, "v1", json.encodeToString(PreparationDeliveryJob.serializer(),
                original.copy(intentId = id, paperState = "FAILED")), 100)
        }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            acked(f); f.service.pass("v1")
            assertEquals("la siguiente pasada la revisa primero", "DONE", f.job().paperState)
        } finally { f.service.stop() }
    }
    @Test fun `D16 dos liberaciones seguidas del mismo producto piden revisar la primera y no avisan de impresora`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        val key = "preparation:v1:${row.stableKey}"
        // La segunda liberación (otra unidad del mismo producto) se guardó mientras la primera esperaba el «sí».
        f.records[key] = CachedPayloadEntity(key, "v1", json.encodeToString(PreparationLocalLine.serializer(), PreparationLocalLine(row,
            listOf(PreparationEffect("a", 0, PreparationAction.RELEASE, 1), PreparationEffect("b", 1, PreparationAction.RELEASE, 1)))), 100)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            acked(f); f.service.pass("v1")
            // Residual declarado (Codex r2 #2 quitó el recorte de la copia): aviso de REVISIÓN, nunca el de impresora.
            assertEquals("REVIEW", f.job().paperState)
            assertTrue(f.service.notice.value!!.startsWith("Revisa la liberación"))
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 la urgencia con productos activos no espera el si`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), urgentMixed = true); withoutPrinter(f)
        try {
            assertNotNull(f.job().paper); assertEquals(true, f.job().urgencyNeedsScreen)
            f.service.start("v1"); f.service.pass("v1")
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
            assertEquals("FAILED", f.job().paperState)
        } finally { f.service.stop() }
    }
    @Test fun `D16 la urgencia con productos activos no se calla aunque el servidor ya la tenga`() = runTest {
        val f = fixture(backgroundScope, phase = "ACKED", screensFromServer = setOf("s"), urgentMixed = true); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("FAILED", f.job().paperState)
            assertEquals("Falta en Cocina. ${ReintentoDeComanda.CAUSA_SIN_IMPRESORA}", f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 liberar y luego cancelar en la misma caja no imprime un ticket viejo`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"))
        val key = "preparation:v1:${row.stableKey}"
        f.records[key] = CachedPayloadEntity(key, "v1", json.encodeToString(PreparationLocalLine.serializer(), PreparationLocalLine(row,
            listOf(PreparationEffect("a", 0, PreparationAction.RELEASE, 1),
                PreparationEffect("c", 1, PreparationAction.CANCEL, 1, PreparationState.PENDING, "Se acabó")))), 100)
        try {
            f.service.start("v1"); f.service.pass("v1")
            acked(f); f.service.pass("v1")
            assertEquals("REVIEW", f.job().paperState)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 si marcan resuelto el intent a media espera se cancela sin papel y avisa`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            f.origins.remove("a") // «Marcar resuelta» sobre su rechazo borra la fila de la cola
            f.service.pass("v1")
            assertEquals("CANCELLED", f.job().paperState)
            assertEquals(PreparationDeliveryService.AVISO_LIBERACION_SIN_CONFIRMAR, f.service.notice.value)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
            f.service.pass("v1")
            assertEquals("sigue diciendo su aviso", PreparationDeliveryService.AVISO_LIBERACION_SIN_CONFIRMAR, f.service.notice.value)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 si marcan resuelto el intent a media espera no imprime aunque haya impresora de respaldo`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")) // la impresora de respaldo SÍ imprime (Salio)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            f.origins.remove("a")
            f.service.pass("v1")
            assertEquals("CANCELLED", f.job().paperState)
            assertEquals(PreparationDeliveryService.AVISO_LIBERACION_SIN_CONFIRMAR, f.service.notice.value)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 una tarea con su ACK ya visto y el intent limpiado sigue su camino normal`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        val key = "preparation:v1:delivery:a"
        // Una pasada ya vio el ACK (fase guardada) y después la limpieza de ACKED viejos borró el intent.
        f.records[key] = f.records.getValue(key).copy(json = json.encodeToString(PreparationDeliveryJob.serializer(), f.job().copy(phase = "ACKED")))
        f.origins.remove("a")
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("con el ACK, la regla de D16: sin aviso", "DONE", f.job().paperState)
            assertNull(f.service.notice.value)
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 un ACK que cae justo despues de releer el estado la despierta`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        // Lectura 1: la de la pasada. Lectura 2: la relectura antes del papel. El ACK se guarda y se emite justo DESPUÉS de esa:
        // en ese instante la tarea ya tiene que estar inscrita, o el colector (en otro hilo) lo ignoraría.
        var inscritaAlReleer = false
        f.afterStatusRead[0] = { read -> if (read == 2) {
            inscritaAlReleer = f.service.estaEnEspera("a")
            acked(f); f.acks.tryEmit(com.avoqado.pos.core.data.sync.SyncAck("a", "ACKED"))
        } }
        try {
            f.service.start("v1"); runCurrent()
            f.afterStatusRead[0] = null
            assertTrue("inscrita antes de releer", inscritaAlReleer)
            assertEquals("DONE", f.job().paperState); assertNull(f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 un REJECT que cae durante los envios por WiFi se cancela en la siguiente pasada sin esperar al reloj`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        // Tras la lectura de la pasada (todavía PENDING) llega el REJECT, antes de que la tarea se inscriba.
        f.afterStatusRead[0] = { read -> if (read == 1) {
            f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_REJECTED, message = "Otro aparato cambió el producto")
            f.acks.tryEmit(com.avoqado.pos.core.data.sync.SyncAck("a", "REJECTED"))
        } }
        try {
            f.service.start("v1"); runCurrent()
            f.afterStatusRead[0] = null
            assertEquals("CANCELLED", f.job().paperState)
            assertTrue(f.service.notice.value!!.contains("no fue aceptada"))
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 una pasada de la sucursal anterior no apaga el receptor de la nueva ni toca sus tareas`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s")); withoutPrinter(f)
        f.records["preparation_capabilities:v2"] = CachedPayloadEntity("preparation_capabilities:v2", "v2", """{"version":1,"enabled":true,"urgencyVersion":1}""", 100)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("QUEUED", f.job().paperState)
            f.setVenue("v2"); f.service.stop(); f.service.start("v2"); f.service.pass("v2")
            verify { f.transport!!.activarPreparacion(any(), any(), any(), any()) }
            clearMocks(f.transport!!, answers = false) // desde aquí, el receptor instalado es el de v2
            // Llega tarde el ACK de la tarea de v1 y una pasada vieja de v1.
            acked(f); f.acks.emit(com.avoqado.pos.core.data.sync.SyncAck("a", "ACKED")); runCurrent()
            f.service.pass("v1")
            verify(exactly = 0) { f.transport!!.desactivarPreparacion() }
            assertEquals("la tarea de v1 no se tocó", "QUEUED", f.job().paperState)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 si el intent desaparece a media pasada no imprime la liberacion`() = runTest {
        // Sin confirmación de pantalla (no espera): hoy decidiría el papel en esta misma pasada con la impresora de respaldo.
        val f = fixture(backgroundScope, screensFromServer = emptySet())
        f.afterStatusRead[0] = { read -> if (read == 1) f.origins.remove("a") } // «Marcar resuelta» mientras manda por WiFi
        try {
            f.service.start("v1"); f.service.pass("v1")
            f.afterStatusRead[0] = null
            assertEquals("CANCELLED", f.job().paperState)
            assertEquals(PreparationDeliveryService.AVISO_LIBERACION_SIN_CONFIRMAR, f.service.notice.value)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 reimprimir sin intent no se cancela y sale el papel que se pidio`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"), manualPaper = true)
        f.origins.remove("a") // la limpieza de ACKED viejos se llevó su intent
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState)
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 la cancelacion sin intent vuelve a avisar tras cerrar la app`() = runTest {
        val f = fixture(backgroundScope, screensFromServer = setOf("s"))
        val key = "preparation:v1:delivery:a"
        // La app se cerró justo después de guardar la cancelación, antes de que alguien viera el aviso.
        f.records[key] = f.records.getValue(key).copy(json = json.encodeToString(PreparationDeliveryJob.serializer(),
            f.job().copy(paperState = "CANCELLED", message = PreparationDeliveryService.AVISO_LIBERACION_SIN_CONFIRMAR)))
        f.origins.remove("a")
        val again = f.restart()
        try {
            again.start("v1"); again.pass("v1")
            assertEquals(PreparationDeliveryService.AVISO_LIBERACION_SIN_CONFIRMAR, again.notice.value)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { again.stop() }
    }
    // Prueba del conjunto (20-nov, punto 1): el texto del servidor ya trae su punto final.
    @Test fun `D16 el rechazo no repite el punto final del servidor`() = runTest {
        val f = fixture(backgroundScope, phase = "REJECTED")
        f.origins["a"] = f.origins.getValue("a").copy(message = "Otro compañero cambió este producto. Revisa su estado.")
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("La preparación no fue aceptada: Otro compañero cambió este producto. Revisa su estado. Avisa a cocina.",
                f.service.notice.value)
        } finally { f.service.stop() }
    }
    // Prueba del conjunto (punto 2): el aviso de un rechazo salía en cada pasada y reaparecía en la hoja de OTRA mesa.
    @Test fun `D16 el aviso de un rechazo sale una vez, se quita solo y vuelve a salir al reabrir la app`() = runTest {
        val f = fixture(backgroundScope, phase = "REJECTED")
        coEvery { f.client.enviar(any(), any(), any()) } returns null // la pantalla no acusa: la tarea no termina
        var now = 0L; f.service.nanoTime = { now }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertTrue(f.service.notice.value!!.startsWith("La preparación no fue aceptada"))
            assertFalse(f.job().done)
            now = (PreparationDeliveryService.VIGENCIA_DEL_AVISO_MS + 1_000) * 1_000_000
            f.service.pass("v1")
            assertNull("ni se vuelve a publicar ni se queda para otra mesa", f.service.notice.value)
            f.service.pass("v1")
            assertNull(f.service.notice.value)
        } finally { f.service.stop() }
        val again = f.restart()
        try {
            again.start("v1"); again.pass("v1")
            assertTrue("sobrevive a cerrar la app", again.notice.value!!.startsWith("La preparación no fue aceptada"))
        } finally { again.stop() }
    }
    // D15 r5 #4: el SERVIDOR marca `yaAplicada` en cada renglón que otra caja ya había liberado (éxito «sin cambios»).
    private fun ackedWith(f: Fixture, vararg yaAplicada: Boolean?) {
        val items = yaAplicada.mapIndexed { i, ya -> """{"id":"k$i","preparationRevision":1""" + (if (ya == null) "" else ""","yaAplicada":$ya""") + "}" }
        f.origins["a"] = f.origins.getValue("a").copy(status = SyncIntentEntity.STATUS_ACKED,
            resultJson = """{"orderId":"order","items":[${items.joinToString(",")}]}""")
    }
    @Test fun `D16 si todo el ACK trae yaAplicada otra caja ya libero e imprimio - sin papel y sin aviso`() = runTest {
        val f = fixture(backgroundScope); ackedWith(f, true)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState); assertNull(f.service.notice.value)
            coVerify(exactly = 0) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 un ACK mixto con yaAplicada imprime como hoy`() = runTest {
        val f = fixture(backgroundScope); ackedWith(f, true, null)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals("DONE", f.job().paperState)
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    @Test fun `D16 un ACK sin el campo yaAplicada imprime como hoy`() = runTest {
        val f = fixture(backgroundScope); ackedWith(f, null)
        try {
            f.service.start("v1"); f.service.pass("v1")
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
    // 2.ª pasada con aparatos (A2): el D3 recibió por el WiFi del local SU PROPIO «Preparar» y lo rechazó («Un avance de otro
    // aparato no coincide»). Un avance de este mismo aparato ya está aplicado aquí: se toma como recibido, sin tocar nada.
    @Test fun `D16 el receptor por WiFi toma como recibido el avance de este mismo aparato sin aviso`() = runTest {
        val f = fixture(backgroundScope)
        val receptor = slot<suspend (PreparationPeerProgress) -> Boolean>()
        every { f.transport!!.activarPreparacion(capture(receptor), any(), any(), any()) } just Runs
        try {
            f.service.start("v1"); f.service.pass("v1")
            val propio = f.job().commands.first()
            assertEquals("d1", propio.deviceId)
            assertTrue(receptor.captured(propio))
            assertNull(f.service.notice.value)
        } finally { f.service.stop() }
    }
    // 3.ª pasada con aparatos: la pantalla de cocina trabajó sin red sobre una cuenta que la caja nunca abrió; al volver la red,
    // la caja avisaba «Un avance de otro aparato no coincide» por cada avance de un producto que ni tiene cargado.
    private fun receptorDe(f: Fixture): CapturingSlot<suspend (PreparationPeerProgress) -> Boolean> {
        val receptor = slot<suspend (PreparationPeerProgress) -> Boolean>()
        every { f.transport!!.activarPreparacion(capture(receptor), any(), any(), any()) } just Runs
        return receptor
    }
    @Test fun `D16 un avance por WiFi de un producto que este aparato no tiene cargado se toma como recibido sin aviso`() = runTest {
        val f = fixture(backgroundScope); val receptor = receptorDe(f)
        f.service.persistence = mockk<PreparationPeerPersistence>().also { coEvery { it.receive(any()) } returns 0 }
        try {
            f.service.start("v1"); f.service.pass("v1")
            val deLaPantalla = f.job().commands.first().copy(deviceId = "pantalla")
            assertTrue("recibido: el emisor deja de reenviarlo", receptor.captured(deLaPantalla))
            assertNull(f.service.notice.value)
            // hz:74e85c6b:D2: tampoco el rechazo de algo que aquí nunca se vio.
            assertTrue(receptor.captured(deLaPantalla.copy(phase = "REJECTED")))
            assertNull(f.service.notice.value)
        } finally { f.service.stop() }
    }
    /** hz:15ec4b14:D25 (Codex, código r1): la que llegó sin su nota, o con la de antes, no calla el papel. */
    @Test fun `la pantalla dice que ensena la nota solo si es la misma`() = runTest {
        val f = fixture(backgroundScope); val laNota = slot<(PreparationPeerProgress) -> Boolean>()
        every { f.transport!!.activarPreparacion(any(), any(), any(), capture(laNota)) } just Runs
        f.libera(row, letrero = com.avoqado.pos.core.domain.printing.LetreroDeCocina("Mesa 4", " sin\nnuez "))
        try {
            f.service.start("v1"); f.service.pass("v1")
            val avance = f.job().commands.single()
            assertEquals("sin nuez", avance.nota)
            for ((ensena, igual) in listOf("sin nuez" to true, "sin leche" to false, null to false)) {
                f.service.setDisplayedKeys("v1", setOf(row.stableKey), mapOf(row.stableKey to ensena))
                assertEquals(ensena, igual, laNota.captured(avance))
            }
            f.service.setDisplayedKeys("v2", setOf(row.stableKey), mapOf(row.stableKey to "sin nuez"))
            assertFalse("es de otra sucursal", laNota.captured(avance))
        } finally { f.service.stop() }
    }
    // hz:74e85c6b:D2 (Codex código r1 #1): tener la tarjeta a la vista no es enseñar ESTE avance: pudo quedarse esperando al anterior.
    @Test fun `D2 la pantalla no contesta que lo ensena mientras el avance no este en el producto`() = runTest {
        val f = fixture(backgroundScope); val ensena = slot<suspend (PreparationPeerProgress) -> Set<String>>()
        every { f.transport!!.activarPreparacion(any(), capture(ensena), any(), any()) } just Runs
        var aplicado = false
        f.service.persistence = mockk<PreparationPeerPersistence>().also { coEvery { it.aplicado(any()) } coAnswers { aplicado } }
        try {
            f.service.start("v1"); f.service.pass("v1")
            val avance = f.job().commands.single()
            f.service.setDisplayedKeys("v1", setOf(row.stableKey))
            assertEquals(emptySet<String>(), ensena.captured(avance))
            aplicado = true
            assertEquals(setOf("s"), ensena.captured(avance))
            f.service.setDisplayedKeys("v1", emptySet())
            assertEquals(emptySet<String>(), ensena.captured(avance))
            // Si la base no deja leer, no se afirma nada.
            f.service.setDisplayedKeys("v1", setOf(row.stableKey))
            coEvery { f.service.persistence.aplicado(any()) } throws IllegalStateException("la base no abrió")
            assertEquals(emptySet<String>(), ensena.captured(avance))
        } finally { f.service.stop() }
    }
    @Test fun `un REJECTED por WiFi que si cambio un producto de aqui avisa`() = runTest {
        val f = fixture(backgroundScope); val receptor = receptorDe(f)
        f.service.persistence = mockk<PreparationPeerPersistence>().also { coEvery { it.receive(any()) } returns 1 }
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertTrue(receptor.captured(f.job().commands.first().copy(deviceId = "pantalla", phase = "REJECTED")))
            assertEquals("Una acción de otro aparato no fue aceptada. Revisa el producto con cocina antes de continuar.", f.service.notice.value)
        } finally { f.service.stop() }
    }
    @Test fun `D16 un avance por WiFi que choca de verdad sigue avisando`() = runTest {
        val f = fixture(backgroundScope); val receptor = receptorDe(f)
        f.service.persistence = mockk<PreparationPeerPersistence>().also {
            coEvery { it.receive(any()) } throws IllegalArgumentException("El estado cambió en otro aparato. Actualiza el producto antes de continuar.")
        }
        try {
            f.service.start("v1"); f.service.pass("v1")
            val deLaPantalla = f.job().commands.first().copy(deviceId = "pantalla")
            assertFalse(receptor.captured(deLaPantalla))
            assertEquals("Un avance de otro aparato no coincide. Actualiza los productos de cocina.", f.service.notice.value)
        } finally { f.service.stop() }
    }

    // MARK: - hz:nube0000:na45839e: la hoja de un tiempo liberado que salió en papel le avisa al SERVIDOR («En papel» en el historial de cocina)

    private fun Fixture.avisos() = marcas.map { m -> listOf("sourceKey", "stationId", "action", "label").joinToString("|") { m.getValue(it).jsonPrimitive.content } }
    private fun Fixture.imprime(resultado: (TrabajoPendiente) -> EstadoDeComanda) =
        coEvery { printer.reintentar(any(), any(), any()) } coAnswers { resultado(firstArg()) }
    private val otraRonda = row.copy(id = "local:q", externalId = "sync:q:0", sourceKey = "round:q:s")

    @Test fun `la hoja de un tiempo liberado avisa que salio en papel, despues de salir y una sola vez`() = runTest {
        val f = fixture(backgroundScope)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals(listOf("round:r:s|s|FALLBACK_PRINTED|24"), f.avisos())
            coVerifyOrder { f.printer.reintentar(any(), any(), any()); f.outbox.enqueue(any(), any(), any(), any(), any()) }
            f.service.pass("v1"); f.service.pass("v1")
            assertEquals("otra pasada no repite el aviso", 1, f.marcas.size)
        } finally { f.service.stop() }
    }
    @Test fun `dos rondas en la misma liberacion avisan las dos, y dos productos de una ronda una vez`() = runTest {
        val f = fixture(backgroundScope)
        f.libera(row, row.copy(id = "local:z", externalId = "sync:r:1"), otraRonda)
        try {
            f.service.start("v1"); f.service.pass("v1")
            assertEquals(listOf("round:r:s|s|FALLBACK_PRINTED|24", "round:q:s|s|FALLBACK_PRINTED|24"), f.avisos())
        } finally { f.service.stop() }
    }
    @Test fun `la hoja de una estacion con impresora propia no avisa, aunque tambien tenga pantalla`() = runTest {
        val f = fixture(backgroundScope)
        f.libera(row, row.copy(id = "local:y", sourceKey = "round:r:p", stationId = "p"),
            en = PrintConfig(stations = config.stations + StationInfo("p", "Parrilla", printerId = "p1", hasKitchenDisplay = true)))
        try {
            f.service.start("v1"); f.service.pass("v1")
            coVerify(exactly = 1) { f.printer.reintentar(match { it.planes.map { plan -> plan.stationId } == listOf("s", "p") }, any(), any()) }
            assertEquals(listOf("round:r:s|s|FALLBACK_PRINTED|24"), f.avisos())
        } finally { f.service.stop() }
    }
    @Test fun `de dos estaciones avisa la que si salio, y la otra hasta que Reimprimir la saca`() {
        for (trono in listOf(true, false)) runTest {
            val f = fixture(backgroundScope)
            f.libera(row, row.copy(id = "local:b", sourceKey = "round:r:b", stationId = "b"),
                en = PrintConfig(stations = config.stations + StationInfo("b", "Barra", hasKitchenDisplay = true)))
            f.imprime { enviado ->
                val barra = enviado.planes.filter { it.stationId == "b" }
                if (trono) EstadoDeComanda.NoSalio(listOf("Barra"), "Sin papel", "24", enviado.copy(planes = barra))
                else EstadoDeComanda.NoSalio(listOf("Barra"), ReintentoDeComanda.CAUSA_SIN_IMPRESORA, "24").also { it.saltados = barra }
            }
            try {
                f.service.start("v1"); f.service.pass("v1")
                assertEquals("FAILED", f.job().paperState)
                assertEquals("trono=$trono", listOf("round:r:s|s|FALLBACK_PRINTED|24"), f.avisos())
                f.imprime { EstadoDeComanda.Salio }
                f.service.resolvePaper("v1", "a", true); f.service.pass("v1")
                assertEquals("DONE", f.job().paperState)
                assertEquals("trono=$trono", listOf("round:r:s|s|FALLBACK_PRINTED|24", "round:r:b|b|FALLBACK_PRINTED|24"), f.avisos())
            } finally { f.service.stop() }
        }
    }
    @Test fun `sin hoja, o sin saber si salio, no hay aviso`() {
        fun caso(nombre: String, estado: String, prepara: (Fixture) -> Unit) = runTest {
            val f = fixture(backgroundScope); prepara(f)
            try {
                f.service.start("v1"); f.service.pass("v1"); f.service.pass("v1")
                assertEquals(nombre, estado, f.job().paperState)
                assertEquals(nombre, emptyList<String>(), f.avisos())
            } finally { f.service.stop() }
        }
        caso("su pantalla la enseñó", "DONE") { f -> f.contesta { it.recibido(ensena = listOf("s")) } }
        caso("otra caja ya la había liberado", "DONE") { f -> ackedWith(f, true) }
        caso("la impresora tronó", "FAILED") { f -> f.imprime { EstadoDeComanda.NoSalio(listOf("Cocina"), "Sin papel", "24", it) } }
        caso("no hay en qué imprimirla", "FAILED") { f -> withoutPrinter(f) }
        caso("no se sabe si salió", "UNCERTAIN") { f -> f.imprime { EstadoDeComanda.Insistiendo(1, 1, listOf("Cocina"), "24") } }
    }
    @Test fun `urgente avisa la ronda de lo retenido, no la de lo que ya se estaba preparando`() = runTest {
        val f = fixture(backgroundScope)
        f.libera(row, otraRonda.copy(preparation = PreparationCounts(PENDING = 3)), accion = PreparationAction.URGENT)
        try {
            f.service.start("v1"); f.service.pass("v1")
            coVerify(exactly = 1) { f.printer.reintentar(match { it.planes.single().lines.single().externalId == row.externalId }, any(), any()) }
            assertEquals(listOf("round:r:s|s|FALLBACK_PRINTED|24"), f.avisos())
        } finally { f.service.stop() }
    }
    @Test fun `un aviso que no se guarda no truena ni repite la hoja`() = runTest {
        val f = fixture(backgroundScope)
        var alAvisar = "nadie avisó"
        coEvery { f.outbox.enqueue(any(), any(), any(), any(), any()) } answers { alAvisar = f.job().paperState; error("disco lleno") }
        try {
            f.service.start("v1"); f.service.pass("v1"); f.service.pass("v1")
            assertEquals("la tarea es la que repetiría la hoja: se guarda antes de avisar", "DONE", alAvisar)
            assertEquals("DONE", f.job().paperState); assertNull(f.service.notice.value)
            coVerify(exactly = 1) { f.printer.reintentar(any(), any(), any()) }
        } finally { f.service.stop() }
    }
}
