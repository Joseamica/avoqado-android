package com.avoqado.pos.kds.data

import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Request
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class KitchenPreparationRepositoryTest {
    @Test fun `first offline order page restores confirmed lines saved by the global kitchen page`() = runTest {
        val repo = repository()
        val local = com.avoqado.pos.kds.domain.PreparationLocalLine(line)
        val saved = CachedPayloadEntity("preparation:v1:line", "v1", com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.encodeToString(
            com.avoqado.pos.kds.domain.PreparationLocalLine.serializer(), local), 100)
        coEvery { cache.preparationSnapshots("v1", listOf(saved.cacheKey)) } returns listOf(saved)
        coEvery { cache.preparationLineCount("v1", "preparation:v1:", "\"orderId\":\"order\"") } returns 1
        coEvery { cache.preparationLinePage("v1", "preparation:v1:", "\"orderId\":\"order\"", "") } returns listOf(saved)
        assertEquals(listOf("line"), repo.savedPage("v1", "order")?.items?.map { it.id })
    }
    @Test fun `saved preparation page validates its venue order version and counters before projecting`() = runTest {
        val repo = repository()
        val encoded = kotlinx.serialization.json.Json.encodeToString(
            com.avoqado.pos.kds.domain.PreparationPageResponse.serializer(),
            com.avoqado.pos.kds.domain.PreparationPageResponse(com.avoqado.pos.kds.domain.PreparationPage(1, listOf(line), 1, false)))
        coEvery { cache.get("preparation_page:v1:order:") } returns CachedPayloadEntity("preparation_page:v1:order:", "v1", encoded, 100)
        assertEquals(line, repo.savedPage("v1", "order")!!.items.single())
        coEvery { cache.get("preparation_page:v1:order:") } returns CachedPayloadEntity("preparation_page:v1:order:", "v2", encoded, 100)
        assertNotNull(runCatching { repo.savedPage("v1", "order") }.exceptionOrNull())
        coEvery { cache.get("preparation_page:v1:order:") } returns CachedPayloadEntity("preparation_page:v1:order:", "v1", encoded.replace("\"PENDING\":1", "\"PENDING\":2"), 100)
        assertNotNull(runCatching { repo.savedPage("v1", "order") }.exceptionOrNull())
        coEvery { cache.get("preparation_page:v1:order:") } returns CachedPayloadEntity("preparation_page:v1:order:", "v1", encoded.replace("\"orderId\":\"order\"", "\"orderId\":\"other\""), 100)
        assertNotNull(runCatching { repo.savedPage("v1", "order") }.exceptionOrNull())
    }
    private val storage = mockk<SecureStorage>(relaxed = true)
    private val cache = mockk<CachedPayloadDao>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val roles = mockk<RoleManager>(relaxed = true)
    private val call = mockk<Call>()
    private var venue: String? = "v1"
    private var actor: String? = "staff-a"
    private var permitted = true
    private val line = PreparationLine(id = "line", orderId = "order", productName = "Café", quantity = 1,
        preparation = PreparationCounts(PENDING = 1))

    private suspend fun repository(drafts: com.avoqado.pos.tables.data.TableRoundDraftStore? = null, capability: String = """{"version":1,"enabled":true}""", onRead: () -> Unit = {}): KitchenPreparationRepository {
        every { storage.venueId } answers { venue }
        every { storage.userId } answers { actor }
        every { storage.accessToken } returns "fulltest-token"
        every { roles.hasVenuePermission(any()) } answers { permitted }
        coEvery { cache.get(any()) } returns null
        coEvery { cache.get("preparation_capabilities:v1") } returns CachedPayloadEntity(
            "preparation_capabilities:v1", "v1", capability, 100)
        coEvery { cache.get("preparation:v1:line") } coAnswers { onRead(); null }
        every { call.execute() } throws IOException("offline")
        val client = mockk<OkHttpClient>(); every { client.newCall(any()) } returns call
        return KitchenPreparationRepository(storage, client, cache, intents, outbox, roles, drafts)
            .also { it.refreshCapabilities("v1") }
    }
    private val intents = mockk<SyncIntentDao>(relaxed = true)

    // QA del conjunto 2 (21-nov): caja y pantalla tocan a la vez «Liberar 1»; el de la caja llega por WiFi un instante antes.
    @Test fun `la pantalla no frena un liberar identico que ya llego de otro aparato, y otro cambio sigue avisando`() = runTest {
        val repo = repository()
        val retenida = line.copy(preparation = PreparationCounts(HELD = 1))
        fun guardada(efecto: com.avoqado.pos.kds.domain.PreparationEffect) = CachedPayloadEntity("preparation:v1:line", "v1",
            com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.encodeToString(com.avoqado.pos.kds.domain.PreparationLocalLine.serializer(),
                com.avoqado.pos.kds.domain.PreparationLocalLine(retenida, listOf(efecto))), 100)
        coEvery { cache.get("preparation:v1:line") } returns guardada(com.avoqado.pos.kds.domain.PreparationEffect("caja", 0, PreparationAction.RELEASE, 1))

        val hecha = repo.act("v1", listOf(retenida), PreparationAction.RELEASE, 1)

        assertEquals(PreparationCounts(PENDING = 1), hecha.single().preparation)
        coVerify(exactly = 0) { outbox.enqueue(any(), any(), any(), any(), any(), any(), any(), any()) }
        coEvery { cache.get("preparation:v1:line") } returns guardada(
            com.avoqado.pos.kds.domain.PreparationEffect("caja", 0, PreparationAction.CANCEL, 1, reason = "Se fue"))
        assertEquals("Este producto cambió. Actualiza su estado.",
            runCatching { repo.act("v1", listOf(retenida), PreparationAction.RELEASE, 1) }.exceptionOrNull()?.message)
    }

    @Test fun `urgency requires enabled Pro and the negotiated version before allowing offline work`() = runTest {
        for (capability in listOf(
            """{"version":1,"enabled":true}""",
            """{"version":1,"enabled":false,"urgencyVersion":1}""",
            """{"version":2,"enabled":true,"urgencyVersion":1}"""
        )) {
            val repo = repository(capability = capability)
            for (action in listOf(PreparationAction.URGENT, PreparationAction.ACK_URGENT, PreparationAction.CLEAR_URGENT)) {
                org.junit.Assert.assertFalse(repo.can(action))
                assertNotNull(runCatching { repo.act("v1", listOf(line), action, 1) }.exceptionOrNull())
            }
        }
        coVerify(exactly = 0) { outbox.enqueue(any(), any(), any(), any(), any(), any(), any(), any()) }
        val repo = repository(capability = """{"version":1,"enabled":true,"urgencyVersion":1}""")
        assertTrue(repo.can(PreparationAction.URGENT))
        every { roles.hasVenuePermission("orders:create") } returns false
        org.junit.Assert.assertFalse(repo.can(PreparationAction.URGENT))
        org.junit.Assert.assertFalse(repo.can(PreparationAction.CLEAR_URGENT))
        assertTrue(repo.can(PreparationAction.ACK_URGENT))
    }

    @Test fun `new offline rounds are paginated locally without losing products or touching HTTP`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("preparation-round-pages").toFile()
        try {
            val drafts = com.avoqado.pos.tables.data.TableRoundDraftStore(root)
            val course = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("dessert", "Con el postre", "STANDARD", preparationVersion = 1)
            val rounds = (0..2).associate { round -> "r$round" to (0..43).map { index ->
                com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine(
                    com.avoqado.pos.pos.data.model.CartItem(id = "$round-$index", type = com.avoqado.pos.pos.data.model.CartItemType.ProductItem("coffee"),
                        name = "Café", unitPrice = 4950, serviceCourse = course), null)
            } }
            val route = com.avoqado.pos.printing.routing.PrintConfig()
            drafts.save("v1", "order", emptyList(), rounds, preparationRouting = rounds.keys.associateWith { route })
            coEvery { intents.preparationStatuses("v1", any()) } answers {
                secondArg<List<String>>().map { key -> com.avoqado.pos.core.data.local.database.SyncIntentEntity(key, "v1", "staff-a", 1, "ADD_ITEMS", """{"orderId":"order"}""") }
            }
            val repo = repository(drafts)
            val rows = mutableListOf<PreparationLine>()
            var cursor: String? = null
            do {
                val page = repo.localPage("v1", "order", cursor)!!
                assertEquals(132, page.total)
                assertTrue(page.items.size <= 50)
                assertTrue(page.items.all { it.preparation.HELD == 1 && it.unavailableReason == null && it.draftRoundKey != null })
                rows += page.items; cursor = page.nextCursor
            } while (cursor != null)
            assertEquals(132, rows.size); assertEquals(132, rows.map { it.stableKey }.distinct().size)
            assertTrue(repo.localPage("v1", "different")!!.items.isEmpty())
            io.mockk.verify(exactly = 1) { call.execute() } // Only the helper's capability request, never a page HTTP.

        } finally { root.deleteRecursively() }
    }

    @Test fun `a rejected staged round cannot enqueue preparation from an older visible photo`() = runTest {
        coEvery { intents.preparationStatuses("v1", listOf("round")) } returns listOf(
            com.avoqado.pos.core.data.local.database.SyncIntentEntity("round", "v1", "staff-a", 1, "ADD_ITEMS", """{"orderId":"order"}""",
                status = "REJECTED", message = "La cuenta ya se cobró"))
        val failure = runCatching { repository().act("v1", listOf(line.copy(draftRoundKey = "round")), PreparationAction.START, 1) }.exceptionOrNull()
        assertNotNull("A new preparation action must recheck its financial round", failure)
        coVerify(exactly = 0) { outbox.enqueue(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `provisional preparation carries local order reference for reducer resolution`() = runTest {
        val selected = line.copy(id = "local:round:line:", sourceKey = "round:round:none", externalId = "sync:round:0", localOrderId = "local-order")
        repository().act("v1", listOf(selected), PreparationAction.START, 1)
        coVerify { outbox.enqueue("v1", "KDS_ITEM_PROGRESS", match { it["localOrderId"]?.toString() == "\"local-order\"" }, any(), false, null, any(), "staff-a") }
    }

    /** hz:f9598584:D1 (Codex r2 #2): si el SERVIDOR rechaza una de las dos rondas, lo urgente de la otra no se rechaza con ella. */
    @Test fun `enviar urgente dos rondas por sincronizar sale por separado, y lo ya confirmado junto`() = runTest {
        fun deRonda(ronda: String, estacion: String) = line.copy(id = "local:$ronda:$estacion", sourceKey = "round:$ronda:$estacion",
            externalId = "sync:$ronda:0", stationId = estacion, localOrderId = "local-order")
        val urgentes = listOf(deRonda("r1", "barra"), line, deRonda("r2", "barra"), deRonda("r1", "cocina"), line.copy(id = "otra"))
        val mandados = mutableListOf<kotlinx.serialization.json.JsonObject>(); val ids = mutableListOf<String>()
        coEvery { outbox.enqueue(any(), any(), capture(mandados), capture(ids), any(), any(), any(), any()) } returns "ok"

        val quedaron = repository(capability = """{"version":1,"enabled":true,"urgencyVersion":1}""").act("v1", urgentes, PreparationAction.URGENT, 1)

        assertEquals(urgentes.map { it.stableKey }.toSet(), quedaron.filter { it.preparation.urgency != null }.map { it.stableKey }.toSet())
        assertEquals(listOf(listOf("round:r1:barra", "round:r1:cocina"), listOf("line", "otra"), listOf("round:r2:barra")), mandados.map { envio ->
            envio.getValue("items").jsonArray.map { (it.jsonObject["sourceKey"] ?: it.jsonObject.getValue("id")).jsonPrimitive.content } })
        assertEquals("cada ronda con su propio envío", 3, ids.distinct().size)
    }

    /** hz:f9598584:D1: lo que hace la hoja de la mesa con una ronda que sigue por sincronizar. */
    @Test fun `una ronda provisional en espera se libera desde lo guardado en el aparato`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("preparation-release-offline").toFile()
        try {
            val drafts = com.avoqado.pos.tables.data.TableRoundDraftStore(root)
            val item = com.avoqado.pos.pos.data.model.CartItem(id = "product", type = com.avoqado.pos.pos.data.model.CartItemType.ProductItem("coffee"), name = "Café", unitPrice = 8000,
                serviceCourse = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("dessert", "Postre", "STANDARD", preparationVersion = 1))
            drafts.save("v1", "local-order", emptyList(), mapOf("round" to listOf(com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine(item, null))),
                preparationRouting = mapOf("round" to com.avoqado.pos.printing.routing.PrintConfig()))
            coEvery { intents.preparationStatuses("v1", listOf("round")) } returns listOf(
                com.avoqado.pos.core.data.local.database.SyncIntentEntity("round", "v1", "staff-a", 1, "ADD_ITEMS", """{"localOrderId":"local-order"}"""))
            val repo = repository(drafts)
            val retenido = repo.localPage("v1", "local-order", folio = "84-002")!!.items.single()
            assertEquals(1, retenido.preparation.HELD)
            // El papel «LIBERAR» lleva el folio con el que la cocina ya tiene la comanda; antes todas decían «Pedido local».
            assertEquals("84-002", retenido.orderNumber)
            val liberado = repo.act("v1", listOf(retenido), PreparationAction.RELEASE, 1).single()
            assertEquals(PreparationCounts(PENDING = 1), liberado.preparation)
            coVerify(exactly = 1) { outbox.enqueue("v1", "KDS_ITEM_PROGRESS", match {
                it["action"]?.toString() == "\"RELEASE\"" && it["localOrderId"]?.toString() == "\"local-order\"" }, any(), false, null, any(), "staff-a") }
        } finally { root.deleteRecursively() }
    }

    /** hz:fa553db3:D1: al cobrar lo recién mandado. El SERVIDOR ya confirmó la ronda (salió del borrador) y su preparación no ha bajado. */
    @Test fun `lo recien confirmado se libera por su llave aunque su ronda ya no este en el borrador`() = runTest {
        val repo = repository()
        val sembrada = line.copy(id = "local:round:linea:cocina", sourceKey = "round:round:cocina", externalId = "sync:round:0", stationId = "cocina",
            preparation = PreparationCounts(HELD = 1))
        // Lo que dejó guardado la hoja o la ventana mientras la ronda se confirmaba: atado a ella y sin poderse liberar.
        val deLaRonda = sembrada.copy(draftRoundKey = "round", unavailableReason = "Ronda guardada.")
        val llave = "preparation:v1:${sembrada.stableKey}"
        coEvery { cache.preparationSnapshots("v1", listOf(llave)) } returns listOf(CachedPayloadEntity(llave, "v1",
            com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.encodeToString(com.avoqado.pos.kds.domain.PreparationLocalLine.serializer(),
                com.avoqado.pos.kds.domain.PreparationLocalLine(deLaRonda)), 100))

        val leida = repo.merge("v1", listOf(sembrada), acceptBaseline = false).single()

        assertEquals(sembrada, leida)
        assertEquals(PreparationCounts(PENDING = 1), repo.act("v1", listOf(leida), PreparationAction.RELEASE, 1).single().preparation)
        coVerify(exactly = 1) { outbox.enqueue("v1", "KDS_ITEM_PROGRESS", match { envio ->
            val producto = envio.getValue("items").jsonArray.single().jsonObject
            envio.getValue("orderId").jsonPrimitive.content == "order" && "id" !in producto &&
                producto.getValue("externalId").jsonPrimitive.content == "sync:round:0" &&
                producto.getValue("sourceKey").jsonPrimitive.content == "round:round:cocina" }, any(), false, null, any(), "staff-a") }
    }

    @Test fun `promoted local round preserves reducer reference while uncommitted or foreign proof stays blocked`() = runTest {
        val root = java.nio.file.Files.createTempDirectory("preparation-round-proof").toFile()
        try {
            val drafts = com.avoqado.pos.tables.data.TableRoundDraftStore(root)
            val item = com.avoqado.pos.pos.data.model.CartItem(id = "product", type = com.avoqado.pos.pos.data.model.CartItemType.ProductItem("coffee"), name = "Café", unitPrice = 8000,
                serviceCourse = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("dessert", "Postre", "STANDARD", preparationVersion = 1))
            drafts.save("v1", "local-order", emptyList(), mapOf("round" to listOf(com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine(item, null))),
                preparationRouting = mapOf("round" to com.avoqado.pos.printing.routing.PrintConfig()))
            drafts.promote("v1", "local-order", "order")
            val repo = repository(drafts)
            val uncommitted = repo.localPage("v1", "order")!!.items.single()
            assertNotNull(uncommitted.unavailableReason)
            coEvery { intents.preparationStatuses("v1", listOf("round")) } returns listOf(
                com.avoqado.pos.core.data.local.database.SyncIntentEntity("round", "v1", "staff-a", 1, "ADD_ITEMS", """{"localOrderId":"local-order"}"""))
            val promoted = repo.localPage("v1", "order")!!.items.single()
            assertEquals("order", promoted.orderId); assertEquals("local-order", promoted.localOrderId)
            assertEquals(null, promoted.unavailableReason)
            coEvery { intents.preparationStatuses("v1", listOf("round")) } returns listOf(
                com.avoqado.pos.core.data.local.database.SyncIntentEntity("round", "v1", "staff-a", 1, "ADD_ITEMS", """{"orderId":"different"}"""))
            assertNotNull(repo.localPage("v1", "order")!!.items.single().unavailableReason)
        } finally { root.deleteRecursively() }
    }

    private suspend fun rejected(repo: KitchenPreparationRepository) {
        val failure = runCatching { repo.act("v1", listOf(line), PreparationAction.START, 1) }.exceptionOrNull()
        assertNotNull("La sesión original debe seguir vigente antes de guardar preparación", failure)
        coVerify(exactly = 0) { outbox.enqueue(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `missing actor never persists a preparation action`() = runTest {
        actor = null
        rejected(repository())
    }
    @Test fun `actor changed during snapshot read cannot inherit the prior action`() = runTest {
        rejected(repository { actor = "staff-b" })
    }
    @Test fun `venue changed during snapshot read cannot persist the previous venue action`() = runTest {
        rejected(repository { venue = "v2" })
    }
    @Test fun `permission removed during snapshot read is rechecked before enqueue`() = runTest {
        rejected(repository { permitted = false })
    }

    @Test fun `valid preparation preserves its original actor`() = runTest {
        val result = repository().act("v1", listOf(line), PreparationAction.START, 1)
        assertEquals(1, result.single().preparation.PREPARING)
        coVerify(exactly = 1) {
            outbox.enqueue("v1", "KDS_ITEM_PROGRESS", any(), any(), false, null, any(), "staff-a")
        }
    }

    @Test fun `D17 Liberar desde la cocina viaja marcado para que el servidor revise el interruptor`() = runTest {
        val retenida = line.copy(preparation = PreparationCounts(HELD = 1))
        val repo = repository(capability = """{"version":1,"enabled":true,"kitchenCanRelease":true,"kitchenDoneVersion":1}""")
        repo.act("v1", listOf(retenida), PreparationAction.RELEASE, 1, fromKitchen = true, withPaper = false)
        coVerify { outbox.enqueue("v1", "KDS_ITEM_PROGRESS", match { it["origen"]?.toString() == "\"COCINA\"" }, any(), false, null, any(), "staff-a") }
        repo.act("v1", listOf(line), PreparationAction.START, 1)
        coVerify { outbox.enqueue("v1", "KDS_ITEM_PROGRESS", match { it["action"]?.toString() == "\"START\"" && it["origen"] == null }, any(), false, null, any(), "staff-a") }
    }

    /** hz:9a3fa1e1:D2: con el servicio de verdad; lo guardado junto con la acción es lo que se imprime después, también al reintentar. */
    @Test fun `la liberacion se guarda con la mesa del momento del toque`() = runTest {
        repository()
        val configs = mockk<com.avoqado.pos.printing.routing.PrintConfigRepository>()
        coEvery { configs.savedConfig("v1") } returns com.avoqado.pos.printing.routing.PrintConfig()
        val transporte = mockk<com.avoqado.pos.core.data.lan.TransporteLan>(relaxed = true); every { transporte.deviceId } returns "d1"
        val entrega = PreparationDeliveryService(mockk(relaxed = true), storage, transporte, mockk(), configs, mockk(), roles)
        val repo = KitchenPreparationRepository(storage, mockk(), cache, intents, outbox, roles, delivery = entrega)
        repo.restoreCapabilities("v1")
        repo.act("v1", listOf(line.copy(preparation = PreparationCounts(HELD = 1))), PreparationAction.RELEASE, 1, letrero = LetreroDeCocina("Mesa M4", null))
        val guardado = io.mockk.slot<List<CachedPayloadEntity>>()
        coVerify(exactly = 1) { outbox.enqueue("v1", "KDS_ITEM_PROGRESS", any(), any(), false, null, capture(guardado), "staff-a") }
        val job = com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.decodeFromString<com.avoqado.pos.kds.domain.PreparationDeliveryJob>(
            guardado.captured.single { ":delivery:" in it.cacheKey }.json)
        assertEquals("Mesa M4 · LIBERAR · Productos", job.paper!!.orderType)
    }

    @Test fun `expired session retains confirmed capability without calling it offline`() = runTest {
        val repo = repository()
        every { call.execute() } answers {
            Response.Builder().request(Request.Builder().url("http://localhost/fulltest").build())
                .protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").body("{}".toResponseBody()).build()
        }
        repo.refreshCapabilities("v1")
        assertTrue(repo.negotiated("v1"))
        assertEquals("Tu sesión necesita validarse para sincronizar. Lo guardado se conserva.", repo.notice.value)
    }

    // Planes libres B3 (Codex b3 r1 #1): el aviso nombra el plan que de verdad trae la pantalla de cocina, no un «Pro» fijo.
    @Test fun `el aviso de preparacion nombra el plan nuevo que trae la pantalla de cocina`() = runTest {
        val repo = repository()
        fun responde(code: Int, body: String) = every { call.execute() } answers {
            Response.Builder().request(Request.Builder().url("http://localhost/fulltest").build())
                .protocol(Protocol.HTTP_1_1).code(code).message("x").body(body.toResponseBody()).build()
        }
        every { storage.planSnapshot } returns com.avoqado.pos.core.domain.PlanSnapshot(tier = "FREE",
            planLadder = listOf(com.avoqado.pos.core.domain.PlanDeLaEscalera("basico", "Básico")),
            planFeaturePlans = mapOf("KITCHEN_DISPLAY" to "basico"))
        responde(200, """{"data":{"version":1,"enabled":false}}""")
        repo.refreshCapabilities("v1")
        assertEquals("La preparación por producto requiere Básico.", repo.notice.value)
        responde(403, "{}")
        repo.refreshCapabilities("v1")
        assertEquals("La preparación por producto requiere Básico y acceso a las comandas.", repo.notice.value)
        every { storage.planSnapshot } returns null
        repo.refreshCapabilities("v1")
        assertEquals("La preparación por producto requiere Pro y acceso a las comandas.", repo.notice.value)
        // Codex b3 r2 #1: si ningún plan la trae (función concedida suelta), el 403 sigue diciendo que falta el acceso a las comandas.
        every { storage.planSnapshot } returns com.avoqado.pos.core.domain.PlanSnapshot(tier = "FREE",
            planFeaturePlans = mapOf("KITCHEN_DISPLAY" to "NONE"))
        repo.refreshCapabilities("v1")
        assertEquals("La preparación por producto necesita acceso a las comandas.", repo.notice.value)
        responde(200, """{"data":{"version":1,"enabled":false}}""")
        repo.refreshCapabilities("v1")
        assertEquals("La preparación por producto no se incluye en los planes.", repo.notice.value)
    }

    // Codex b3 r3 #1: la lista de preparación contesta 403 por el PLAN (trae featureCode) o por el PERMISO (no lo trae); el aviso dice cuál.
    @Test fun `el 403 de la lista dice si falta el plan o el acceso a las comandas`() = runTest {
        val repo = repository()
        fun responde(code: Int, body: String) = every { call.execute() } answers {
            Response.Builder().request(Request.Builder().url("http://localhost/fulltest").build())
                .protocol(Protocol.HTTP_1_1).code(code).message("x").body(body.toResponseBody()).build()
        }
        suspend fun aviso() = runCatching { repo.page("v1") }.exceptionOrNull()?.message
        every { storage.planSnapshot } returns com.avoqado.pos.core.domain.PlanSnapshot(tier = "FREE",
            planFeaturePlans = mapOf("KITCHEN_DISPLAY" to "NONE"))
        responde(403, """{"error":"Feature not available","featureCode":"KITCHEN_DISPLAY","subscriptionRequired":true}""")
        assertEquals("La preparación por producto no se incluye en los planes.", aviso())
        responde(403, """{"error":"Forbidden","message":"Permission 'orders:read' required","required":"orders:read"}""")
        assertEquals("La preparación por producto necesita acceso a las comandas.", aviso())
        every { storage.planSnapshot } returns com.avoqado.pos.core.domain.PlanSnapshot(tier = "FREE",
            planLadder = listOf(com.avoqado.pos.core.domain.PlanDeLaEscalera("basico", "Básico")),
            planFeaturePlans = mapOf("KITCHEN_DISPLAY" to "basico"))
        responde(403, """{"error":"Feature trial expired","featureCode":"KITCHEN_DISPLAY","trialExpired":true}""")
        assertEquals("La preparación por producto requiere Básico.", aviso())
        // Codex b3 r4 #1: el candado del propio servicio de preparación manda su código, sin featureCode: también es el plan.
        responde(403, """{"message":"El seguimiento de preparación requiere Básico y Pantalla de cocina.","code":"FEATURE_ACCESS_REQUIRED"}""")
        assertEquals("La preparación por producto requiere Básico.", aviso())
        // Un cuerpo que no se entiende: el aviso de siempre, con los dos motivos.
        responde(403, "no es json")
        assertEquals("La preparación por producto requiere Básico y acceso a las comandas.", aviso())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun `slow capability request does not block a locally authorized action`() = runTest {
        val repo = repository()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        every { call.execute() } answers {
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
            throw IOException("offline")
        }
        val refresh = launch { repo.refreshCapabilities("v1") }
        try {
            runCurrent()
            withContext(Dispatchers.Default) { withTimeout(10000) { entered.await() } }
            val action = async { repo.act("v1", listOf(line), PreparationAction.START, 1) }
            runCurrent()
            assertTrue("Una consulta HTTP no debe retener la escritura local", action.isCompleted)
            assertEquals(1, action.await().single().preparation.PREPARING)
        } finally {
            release.countDown()
            refresh.join()
        }
    }

    @Test fun `D17 con el interruptor prendido la cocina libera con orders update, apagado sigue pidiendo orders create`() = runTest {
        val apagado = repository(capability = """{"version":1,"enabled":true}""")
        val prendido = repository(capability = """{"version":1,"enabled":true,"kitchenCanRelease":true,"kitchenDoneVersion":1}""")
        // después de armarlos: `repository()` vuelve a declarar «todo permitido» y la declaración más nueva gana
        every { roles.hasVenuePermission("orders:create") } returns false
        org.junit.Assert.assertFalse(apagado.can(PreparationAction.RELEASE))
        assertTrue(prendido.canFromKitchen(PreparationAction.RELEASE))
        org.junit.Assert.assertFalse(prendido.can(PreparationAction.RELEASE)) // «Servicio y entregas» sigue pidiendo orders:create
        org.junit.Assert.assertFalse(apagado.canFromKitchen(PreparationAction.RELEASE))
        assertEquals(listOf("orders:update"), prendido.permissionsFor(PreparationAction.RELEASE))
        assertEquals(listOf("orders:update", "orders:create"), prendido.permissionsFor(PreparationAction.DELIVER))
        assertEquals(1, prendido.capabilities.value.kitchenDoneVersion)
    }

    // hz:6ee38407:D2: otra pantalla terminó la comanda mientras ésta tenía encolados «Liberar → Preparar → Listo». El SERVIDOR los
    // reconoce con `yaAplicada` y contesta SU revisión (6), menor que la que esta tablet proyectó (8): nada queda pendiente ni truena.
    private fun guardada(local: com.avoqado.pos.kds.domain.PreparationLocalLine) = CachedPayloadEntity("preparation:v1:line", "v1",
        com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.encodeToString(com.avoqado.pos.kds.domain.PreparationLocalLine.serializer(), local), 100)
    private fun ack(id: String, revision: Int, yaAplicada: Boolean) = com.avoqado.pos.core.data.local.database.SyncIntentEntity(
        id, "v1", "staff-a", 1, "KDS_ITEM_PROGRESS", "{}", status = "ACKED",
        resultJson = """{"orderId":"order","items":[{"id":"line","preparation":{"READY":1},"preparationRevision":$revision${if (yaAplicada) ",\"yaAplicada\":true" else ""}}]}""")

    @Test fun `D2 avances encolados que el servidor reconocio tras Terminar comanda no dejan la fila pendiente`() = runTest {
        val repo = repository()
        val base = line.copy(preparation = PreparationCounts(HELD = 1), preparationRevision = 5)
        val efectos = listOf(com.avoqado.pos.kds.domain.PreparationEffect("rel", 5, PreparationAction.RELEASE, 1),
            com.avoqado.pos.kds.domain.PreparationEffect("ini", 6, PreparationAction.START, 1),
            com.avoqado.pos.kds.domain.PreparationEffect("lis", 7, PreparationAction.READY, 1))
        coEvery { cache.preparationSnapshots("v1", listOf("preparation:v1:line")) } returns
            listOf(guardada(com.avoqado.pos.kds.domain.PreparationLocalLine(base, efectos)))
        coEvery { intents.preparationStatuses("v1", any()) } returns listOf(ack("rel", 6, true), ack("ini", 6, true), ack("lis", 6, true))
        val escritas = io.mockk.slot<List<CachedPayloadEntity>>()
        coEvery { cache.upsertAll(capture(escritas)) } returns Unit

        val fila = repo.merge("v1", listOf(base.copy(preparation = PreparationCounts(READY = 1), preparationRevision = 6))).single()

        assertEquals(PreparationCounts(READY = 1), fila.preparation); assertEquals(6, fila.preparationRevision)
        val guardado = com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.decodeFromString(
            com.avoqado.pos.kds.domain.PreparationLocalLine.serializer(), escritas.captured.single().json)
        assertEquals(emptyList<com.avoqado.pos.kds.domain.PreparationEffect>(), guardado.effects)
    }

    @Test fun `D2 una lectura mas vieja que el ACK no regresa la fila`() = runTest {
        val repo = repository()
        val base = line.copy(preparation = PreparationCounts(PENDING = 1), preparationRevision = 5)
        val inicio = com.avoqado.pos.kds.domain.PreparationEffect("ini", 5, PreparationAction.START, 1)
        coEvery { cache.preparationSnapshots("v1", listOf("preparation:v1:line")) } returns
            listOf(guardada(com.avoqado.pos.kds.domain.PreparationLocalLine(base, listOf(inicio))))
        // ACK normal: el servidor ya va en la 6, pero la lectura que llega salió antes (revisión 5).
        coEvery { intents.preparationStatuses("v1", any()) } returns listOf(ack("ini", 6, false))
        val fila = repo.merge("v1", listOf(base)).single()
        assertEquals(PreparationCounts(PREPARING = 1), fila.preparation); assertEquals(6, fila.preparationRevision)
    }

    @Test fun `D2 el ACK que ya esta en la linea base se suelta pero un avance pendiente a su lado se conserva y se proyecta`() = runTest {
        val repo = repository()
        val base = line.copy(preparation = PreparationCounts(PREPARING = 1), preparationRevision = 6)
        val inicio = com.avoqado.pos.kds.domain.PreparationEffect("ini", 6, PreparationAction.START, 1)
        val listo = com.avoqado.pos.kds.domain.PreparationEffect("lis", 6, PreparationAction.READY, 1)
        coEvery { cache.preparationSnapshots("v1", listOf("preparation:v1:line")) } returns
            listOf(guardada(com.avoqado.pos.kds.domain.PreparationLocalLine(base, listOf(inicio, listo))))
        // «ini» ya reconocido por el SERVIDOR en la 6 (la de la base): sobra. «lis» sigue sin enviar (sin fila de estado): se queda.
        coEvery { intents.preparationStatuses("v1", any()) } returns listOf(ack("ini", 6, true))
        val escritas = io.mockk.slot<List<CachedPayloadEntity>>()
        coEvery { cache.upsertAll(capture(escritas)) } returns Unit

        val fila = repo.merge("v1", listOf(base)).single()

        val guardado = com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.decodeFromString(
            com.avoqado.pos.kds.domain.PreparationLocalLine.serializer(), escritas.captured.single().json)
        assertEquals(listOf("lis"), guardado.effects.map { it.intentId })
        assertEquals(PreparationCounts(READY = 1), fila.preparation); assertEquals(7, fila.preparationRevision)
    }

    // hz:74e85c6b:D2 (Codex plan r1 #6): el SERVIDOR rechazó «Liberar» y esta cocina ya había preparado encima. Esa fila ya no encadena;
    // antes tronaba el `merge` entero y el tablero perdía los avances guardados de TODAS las comandas (las terminadas reaparecían).
    @Test fun `una liberacion rechazada con avances propios encima no tumba a las demas filas`() = runTest {
        val repo = repository()
        fun efecto(id: String, revision: Int, accion: PreparationAction) = com.avoqado.pos.kds.domain.PreparationEffect(id, revision, accion, 1)
        val retenida = line.copy(preparation = PreparationCounts(HELD = 1))
        val terminada = line.copy(id = "otra", productName = "Jugo")
        coEvery { cache.preparationSnapshots("v1", any()) } returns listOf(
            guardada(com.avoqado.pos.kds.domain.PreparationLocalLine(retenida, listOf(efecto("rel", 0, PreparationAction.RELEASE),
                efecto("ini", 1, PreparationAction.START), efecto("lis", 2, PreparationAction.READY)))),
            guardada(com.avoqado.pos.kds.domain.PreparationLocalLine(terminada, listOf(efecto("ini2", 0, PreparationAction.START),
                efecto("lis2", 1, PreparationAction.READY)))).copy(cacheKey = "preparation:v1:otra"))
        coEvery { intents.preparationStatuses("v1", any()) } returns listOf(com.avoqado.pos.core.data.local.database.SyncIntentEntity(
            "rel", "v1", "staff-a", 1, "KDS_ITEM_PROGRESS", "{}", status = "REJECTED", message = "otro compañero cambió el producto"))
        val escritas = io.mockk.slot<List<CachedPayloadEntity>>()
        coEvery { cache.upsertAll(capture(escritas)) } returns Unit

        val filas = repo.merge("v1", listOf(retenida, terminada))

        assertEquals(PreparationCounts(HELD = 1), filas[0].preparation); assertEquals(0, filas[0].preparationRevision)
        assertEquals("la otra comanda conserva lo que la cocina ya hizo", PreparationCounts(READY = 1), filas[1].preparation)
        // Los avances propios no se tiran: el SERVIDOR todavía los va a contestar.
        val guardado = com.avoqado.pos.kds.domain.PreparationPeerProtocol.json.decodeFromString(
            com.avoqado.pos.kds.domain.PreparationLocalLine.serializer(), escritas.captured.first().json)
        assertEquals(listOf("ini", "lis"), guardado.effects.map { it.intentId })
        assertTrue(repo.notice.value.orEmpty().startsWith("Una acción no fue aceptada: otro compañero cambió el producto."))
    }

    // hz:6ee38407:D2 #6: con «Terminar» en vuelo, ni el tablero ni «Servicio y entregas» del mismo aparato guardan avances de esas filas.
    @Test fun `D2 numero 6 con su Terminar en vuelo ningun avance de esas filas se guarda y al soltarlo si`() = runTest {
        val repo = repository()
        assertTrue(repo.apartarParaTerminar("v1", listOf(line)))
        org.junit.Assert.assertFalse("otro Terminar de la misma fila espera", repo.apartarParaTerminar("v1", listOf(line)))

        assertEquals(com.avoqado.pos.kds.domain.TextosDeCocina.TERMINANDO,
            runCatching { repo.act("v1", listOf(line), PreparationAction.START, 1) }.exceptionOrNull()?.message)
        coVerify(exactly = 0) { outbox.enqueue(any(), any(), any(), any(), any(), any(), any(), any()) }

        repo.soltarTerminar(listOf(line))
        assertEquals(1, repo.act("v1", listOf(line), PreparationAction.START, 1).single().preparation.PREPARING)
    }

    @Test fun `D2 numero 6 con un avance por sincronizar no se aparta`() = runTest {
        val repo = repository()
        val efecto = com.avoqado.pos.kds.domain.PreparationEffect("e1", 0, PreparationAction.START, 1)
        coEvery { cache.preparationSnapshots("v1", listOf("preparation:v1:line")) } returns
            listOf(guardada(com.avoqado.pos.kds.domain.PreparationLocalLine(line, listOf(efecto))))

        org.junit.Assert.assertFalse(repo.apartarParaTerminar("v1", listOf(line)))
        // No quedó apartada: el avance de la cocina sigue.
        coEvery { cache.preparationSnapshots(any(), any()) } returns emptyList()
        assertTrue(repo.apartarParaTerminar("v1", listOf(line)))
    }
}
