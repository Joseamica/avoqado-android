package com.avoqado.pos.escritorio.base

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.escritorio.Inyector
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.printing.data.EntregaKds
import com.avoqado.pos.printing.data.EntregaPorWifi
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import com.avoqado.pos.tables.data.TableRoundDraftStore
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * hz:74e85c6b:D2: antes de mandarle una comanda atrasada a su pantalla, la caja revisa si todavía hace falta. Cola, borradores y copias
 * REALES (Room y disco). La regla: ante la duda se manda — la cocina nunca ve menos que hoy, y la tarjeta dice que llegó tarde.
 */
class ComandaSigueEnPieRoomTest {
    private val carpeta = Files.createTempDirectory("sigue-en-pie")
    private val inyector = Inyector.crear(ActividadDeEscritorio(carpeta))
    private val base = inyector.getInstance(AvoqadoDatabase::class.java)
    private val cola = inyector.getInstance(SyncOutbox::class.java)
    private val borradores = inyector.getInstance(TableRoundDraftStore::class.java)
    private var seq = 0L
    @AfterTest fun cerrar() { runCatching { base.close() }; carpeta.toFile().deleteRecursively() }

    private fun comanda(cuenta: String? = "A", ronda: String = "r1") = KdsComanda(venueId = V, deviceId = "caja", sourceKey = "round:$ronda:s",
        stationId = "s", orderNumber = "24", orderType = "Mesa 3", orderId = cuenta, createdAtMillis = 1, items = emptyList(), preparationVersion = 1)
    private suspend fun fila(id: String, tipo: String, payload: String, estado: String = SyncIntentEntity.STATUS_PENDING, resultado: String? = null) {
        base.syncIntentDao().insert(SyncIntentEntity(id, V, "mesero", ++seq, tipo, payload, status = estado, resultJson = resultado))
    }
    private suspend fun ronda(estado: String = SyncIntentEntity.STATUS_ACKED, cuenta: String = """"orderId":"A"""", resultado: String? = null) =
        fila("r1", "ADD_ITEMS", """{$cuenta,"items":[]}""", estado, resultado)
    private suspend fun cancela(cuenta: String, estado: String = SyncIntentEntity.STATUS_PENDING) = fila("cancela-${++seq}", "CANCEL_ORDER", """{$cuenta,"reason":"Error"}""", estado)
    private suspend fun enPie(c: KdsComanda = comanda()) = cola.sigueEnPie(V, c)

    @Test fun `una ronda rechazada ya no esta en pie y las demas de esa cuenta si`() = runBlocking {
        ronda(SyncIntentEntity.STATUS_REJECTED)
        assertFalse(enPie())
        assertTrue(enPie(comanda(ronda = "r2")))
        assertTrue(enPie(comanda().copy(sourceKey = "sale:r1:s")), "una venta de Cobrar no se busca como ronda")
    }

    @Test fun `una cancelacion en cola o confirmada la detiene y una rechazada no`() = runBlocking {
        ronda()
        assertTrue(enPie())
        cancela(""""orderId":"A"""", SyncIntentEntity.STATUS_REJECTED); assertTrue(enPie())
        cancela(""""orderId":"B""""); assertTrue(enPie(), "la de otra cuenta tampoco")
        cancela(""""orderId":"A""""); assertFalse(enPie())
    }

    @Test fun `una cancelacion ya confirmada tambien la detiene, y sin la fila de la ronda manda la cuenta del mensaje`() = runBlocking {
        cancela(""""orderId":"A"""", SyncIntentEntity.STATUS_ACKED)
        assertFalse(enPie())
        assertTrue(enPie(comanda(cuenta = null)), "sin saber de qué cuenta es, se manda")
    }

    // El SERVIDOR puso la ronda en una cuenta aparte porque la pedida ya estaba cobrada: la suya es ésa.
    @Test fun `cancelar la cuenta aparte la detiene y cancelar la original no`() = runBlocking {
        ronda(resultado = """{"cuentaAparte":{"orderId":"B"}}""")
        cancela(""""orderId":"A""""); assertTrue(enPie())
        cancela(""""orderId":"B""""); assertFalse(enPie())
    }

    @Test fun `la cuenta abierta sin red se reconoce por su id local y por el del SERVIDOR`() = runBlocking {
        cancela(""""localOrderId":"L"""")
        assertFalse(enPie(comanda(cuenta = "L")))
        assertTrue(enPie(comanda(cuenta = "S")), "todavía nadie sabe que son la misma")
        borradores.save(V, "L", emptyList(), emptyMap()); borradores.promote(V, "L", "S")
        assertFalse(enPie(comanda(cuenta = "S")))
        cancela(""""orderId":"S2""""); borradores.save(V, "L2", emptyList(), emptyMap()); borradores.promote(V, "L2", "S2")
        assertFalse(enPie(comanda(cuenta = "L2")))
    }

    @Test fun `el id que solo aparece dentro de esperado no cancela nada`() = runBlocking {
        fila("c", "CANCEL_ORDER", """{"orderId":"Z","reason":"Error","esperado":{"orderId":"A","tableId":"t"}}""")
        assertTrue(enPie())
    }

    // Parte de la ronda vive en la otra cuenta: ante la duda se manda.
    @Test fun `cancelar lo que quedo de una cuenta separada no la detiene, en cola o en linea`() = runBlocking {
        cancela(""""orderId":"A""""); fila("s1", "SPLIT_ORDER", """{"orderId":"A","itemRefs":[]}""", SyncIntentEntity.STATUS_REJECTED)
        assertFalse(enPie(), "separarla fue rechazado: no se separó")
        fila("s2", "SPLIT_ORDER", """{"orderId":"A","itemRefs":[]}"""); assertTrue(enPie())
        cancela(""""orderId":"B""""); assertFalse(enPie(comanda(cuenta = "B")))
        cola.anotarHechoEnLinea(V, "SPLIT_BY_SEAT", "B"); assertTrue(enPie(comanda(cuenta = "B")))
    }

    @Test fun `si la base no deja leer se da por en pie`() = runBlocking {
        ronda(SyncIntentEntity.STATUS_REJECTED)
        assertFalse(enPie())
        BundledSQLiteDriver().open(carpeta.resolve("databases/avoqado_db").toString()).use { it.execSQL("ALTER TABLE pos_sync_intents RENAME TO rota") }
        assertTrue(enPie())
    }

    // Codex plan r2 H2: la cancelación en línea no pasa por la cola, y puede confirmarse antes de que la copia se guarde.
    @Test fun `P1 lo cancelado en linea la detiene, y lo anotado no se manda ni cuenta como pendiente`() = runBlocking {
        cola.anotarHechoEnLinea(V, "CANCEL_ORDER", "A")
        assertFalse(enPie())
        val dao = base.syncIntentDao()
        assertTrue(dao.pendingFifo(V).isEmpty()); assertTrue(dao.rejectedIntents(V).isEmpty())
        assertEquals(0, cola.blockingWorkCount(V)); assertEquals(0, cola.trabajoSinResolverDeLaOrden(V, setOf("A")).intents)
        dao.deleteOldAcked(System.currentTimeMillis() + 1)
        assertTrue(enPie(), "se limpia con lo demás ya confirmado")
    }

    // Codex plan r1 #2: al descartar el rechazo se pierde la única prueba de que la ronda no existe.
    @Test fun `P1 descartar una ronda rechazada borra sus copias y no las de otra ronda`() = runBlocking {
        val copias = base.entregasKdsPendientesDao()
        suspend fun copia(folio: String, venue: String = V) = copias.guardar(EntregaKdsPendienteEntity("$folio|", folio, venue, "s", "{}", "{}", 1))
        ronda(SyncIntentEntity.STATUS_REJECTED); fila("cobro", "CLEAR_TABLE", """{"orderId":"A","tableId":"t"}""", SyncIntentEntity.STATUS_REJECTED)
        listOf("round:r1:s", "round:r1:barra", "round:r10:s", "round:R1:s", "sale:r1:s").forEach { copia(it) }
        cola.dismissRejected(V, "cobro")
        assertEquals(5, copias.delVenue(V).size, "un rechazo que no es ronda no toca ninguna")
        cola.dismissRejected(V, "r1")
        assertEquals(setOf("round:r10:s", "round:R1:s", "sale:r1:s"), copias.delVenue(V).map { it.sourceKey }.toSet())
        assertTrue(base.syncIntentDao().rejectedIntents(V).isEmpty())
    }

    private val entrega = inyector.getInstance(EntregaPorWifi::class.java)
    private val plan = TicketPlan("s", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi"))))
    private suspend fun guarda(vararg rondas: String) = entrega.guardar(rondas.map { EntregaKds(comanda(ronda = it), TrabajoPendiente(planes = listOf(plan),
        config = PrintConfig(stations = listOf(StationInfo(id = "s", name = "Barra", hasKitchenDisplay = true))), orderNumber = "24", orderType = "Mesa 3",
        serverName = null, comboNames = emptyMap(), venueId = V, orderId = "A")) })

    // Codex código r3 #3: la cocina ya la tiene en su pantalla y la libreta todavía debe la hoja de respaldo. Sin esa prueba, la hoja saldría.
    @Test fun `P1 descartar una ronda no borra la prueba de que su pantalla ya la tiene`() = runBlocking {
        ronda(SyncIntentEntity.STATUS_REJECTED); guarda("r1", "r2")
        assertEquals(false, entrega.yaEnSuPantalla(V, "24", plan))
        base.entregasKdsPendientesDao().yaEnSuPantalla("round:r1:s|")
        cola.dismissRejected(V, "r1")
        assertEquals(emptySet(), guarda("r1"), "su despacho sigue vivo")
        assertEquals(true, entrega.yaEnSuPantalla(V, "24", plan))
    }

    // Codex código r1 #3: el despacho de esa ronda sigue vivo y guarda (otra vez) su copia cuando ya la descartaron.
    @Test fun `P1 una copia que se guarda despues de descartar su ronda no se queda`() = runBlocking {
        ronda(SyncIntentEntity.STATUS_REJECTED)
        assertEquals(setOf("round:r1:s|"), guarda("r1"))
        cola.dismissRejected(V, "r1")

        assertEquals(setOf("round:r2:s|"), guarda("r1", "r2"))
        assertEquals(listOf("round:r2:s"), base.entregasKdsPendientesDao().delVenue(V).map { it.sourceKey })
    }

    // Codex código r3 #2: a la pantalla que guardó ese avance todavía hay que decirle que no. Se esconde, y se limpia con lo ya confirmado.
    @Test fun `P1 un avance de cocina que se marca resuelto no se ve ni cuenta, y se sigue sabiendo que lo rechazaron`() = runBlocking {
        val dao = base.syncIntentDao()
        fila("avance", "KDS_ITEM_PROGRESS", "{}", SyncIntentEntity.STATUS_REJECTED); ronda(SyncIntentEntity.STATUS_REJECTED)
        cola.dismissRejected(V, "avance"); cola.dismissRejected(V, "r1")
        assertTrue(dao.rejectedIntents(V).isEmpty()); assertTrue(dao.pendingFifo(V).isEmpty()); assertTrue(dao.filasSinResolver(V).isEmpty())
        assertEquals(0, dao.rejectedCount(V)); assertEquals(0, cola.blockingWorkCount(V))
        assertEquals(0, base.salesNoticeDao().summary(V, emptySet()).let { it.pendingCount + it.untouchedRejected })
        suspend fun seSabe() = dao.preparationStatuses(V, listOf("avance", "r1")).map { it.id to it.status }
        assertEquals(listOf("avance" to SyncIntentEntity.STATUS_REJECTED), seSabe())
        dao.deleteOldAcked(System.currentTimeMillis() + 1)
        assertTrue(seSabe().isEmpty())
    }

    private companion object { const val V = "v-en-pie" }
}
