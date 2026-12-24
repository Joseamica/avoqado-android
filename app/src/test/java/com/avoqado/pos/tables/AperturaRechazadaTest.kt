package com.avoqado.pos.tables

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.data.*
import com.avoqado.pos.tables.domain.avisoDeAperturasRechazadas
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * D20 (hz:0c7658c1:D20): el MESERO abre una mesa sin red y, al volver la red, el SERVIDOR rechaza su `OPEN_TABLE`. Antes la mesa se
 * quedaba «Por sincronizar» para siempre (una cuenta que el SERVIDOR no tiene). Ahora, con una respuesta de /tables y nada de la cuenta
 * en camino en la cola, la tarjeta sale del plano guardado y el MESERO ve una vez «No se pudo abrir «Mesa 5»». Lo rechazado sigue en
 * «Operaciones por revisar».
 */
class AperturaRechazadaTest {
    @get:Rule val main = MainDispatcherRule()
    private val venue = "venue-d20"
    private val mesa = DiningTable(id = "t5", number = "5", shape = "ROUND", positionX = 0.5f, positionY = 0.5f)
    private val ficha = DiningTable(id = "b1", number = "Barra 1", isTabSlot = true)
    private val conCapacidad = TablesCapabilities(openTableNewVisit = true)

    private class Mundo(val repo: TableServiceRepository, val api: ApiService, val session: TableSession, val drafts: TableRoundDraftStore,
        val filas: MutableMap<String, CachedPayloadEntity>, val trabajo: MutableMap<String, TrabajoSinResolver>, val outbox: SyncOutbox,
        val estados: MutableMap<String, MutableStateFlow<String?>>, val dao: CachedPayloadDao)

    private fun prueba(block: suspend TestScope.(TableRoundDraftStore) -> Unit) = runTest {
        val root = java.nio.file.Files.createTempDirectory("d20-apertura-rechazada").toFile()
        try { block(this, TableRoundDraftStore(root)) } finally { root.deleteRecursively() }
    }

    private fun mundo(drafts: TableRoundDraftStore, mesas: List<DiningTable> = listOf(mesa), filas: MutableMap<String, CachedPayloadEntity> = mutableMapOf()): Mundo {
        val dao = mockk<CachedPayloadDao>()
        coEvery { dao.get(any()) } answers { filas[firstArg()] }
        coEvery { dao.upsert(any()) } answers { val row = firstArg<CachedPayloadEntity>(); filas[row.cacheKey] = row }
        val api = mockk<ApiService>()
        coEvery { api.getTables(venue) } returns TablesResponse(data = mesas, capabilities = conCapacidad)
        coEvery { api.clearTable(venue, any()) } throws java.net.ConnectException("sin red")
        val trabajo = mutableMapOf<String, TrabajoSinResolver>()
        val outbox = mockk<SyncOutbox>()
        val estados = mutableMapOf<String, MutableStateFlow<String?>>()
        coEvery { outbox.enqueue(venue, any(), any(), any()) } answers {
            val id = "intent-${estados.size + 1}"; estados[id] = MutableStateFlow(SyncIntentEntity.STATUS_PENDING); id
        }
        every { outbox.observarEstado(any()) } answers { estados.getOrPut(firstArg()) { MutableStateFlow(null) } }
        coEvery { outbox.trabajoSinResolverDeLaOrden(venue, any()) } answers {
            secondArg<Set<String>>().firstNotNullOfOrNull { trabajo[it] } ?: TrabajoSinResolver(0, 0, emptySet(), 0)
        }
        coEvery { outbox.conAlgoSinResolver(venue, any()) } answers { secondArg<Set<String>>().filterTo(mutableSetOf()) { (trabajo[it]?.intents ?: 0) > 0 } }
        coEvery { outbox.aperturasPendientes(venue) } returns emptyList()
        coEvery { outbox.aperturasConNombreConfirmadas(venue, any()) } returns emptyList()
        val session = TableSession()
        val repo = TableServiceRepository(api, PayloadCache(dao), outbox, session,
            mockk(relaxed = true) { every { canUpdateTables } returns true }, drafts, coloresDeMesaEnMemoria())
        return Mundo(repo, api, session, drafts, filas, trabajo, outbox, estados, dao)
    }

    private fun linea(id: String) = PendingLine(CartItem(id = id, type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 3000), null)

    /** El MESERO abrió la Mesa 5 sin red (su OPEN_TABLE quedó en la cola) y volvió al plano. */
    private suspend fun Mundo.abrirSinRed(tableId: String = "t5", numero: String = "5", local: String = "local-5", nombre: String? = null,
        quedarseEnLaMesa: Boolean = false) {
        repo.refresh(venue).getOrThrow()
        session.start(TableSession.Active(tableId = tableId, tableNumber = numero, areaName = null, orderId = local, orderNumber = "LOCAL",
            version = 1, totalCents = 0, mode = TableSession.Mode.ORDERING, isProvisional = true, localOrderId = local,
            esFicha = nombre != null, nombreDeCuenta = nombre))
        repo.markTableOccupiedLocally(tableId)
        trabajo[local] = TrabajoSinResolver(1, 0, setOf("OPEN_TABLE"), 0) // en la cola, sin subir
        if (!quedarseEnLaMesa) session.clear()
    }

    private fun Mundo.rechazar(local: String = "local-5", tipos: Set<String> = setOf("OPEN_TABLE")) {
        trabajo[local] = TrabajoSinResolver(tipos.size, tipos.size, tipos, 0)
    }

    private fun Mundo.mesa5() = repo.tables.value.single { it.id == "t5" }

    @Test fun `apertura rechazada y nada en camino - la mesa sale libre, se guarda asi y se avisa una vez`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        assertTrue(m.mesa5().primaryCheck!!.isProvisional)
        m.rechazar()

        m.repo.refresh(venue).getOrThrow()

        assertTrue("La mesa queda como dice el servidor: libre", m.mesa5().openOrders.isEmpty())
        assertFalse(m.mesa5().isOccupied)
        assertFalse("El plano guardado ya no la trae", m.filas.getValue("tables:$venue").json.contains("local-5"))
        assertEquals(avisoDeAperturasRechazadas(listOf("«Mesa 5»")), m.repo.tomarAvisoDeAperturasRechazadas(venue))
        assertNull("El aviso sale una sola vez", m.repo.tomarAvisoDeAperturasRechazadas(venue))
        // hz:c17d3715:D1: y en «Operaciones por revisar», su ronda dice de qué mesa era aunque la tarjeta ya no esté.
        assertEquals(mapOf("ronda" to "Mesa 5"), m.repo.nombresDeOperaciones(venue, mapOf("ronda" to """{"localOrderId":"local-5"}""")))
    }

    @Test fun `la apertura sigue en la cola - sigue Por sincronizar y no hay aviso`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.mesa5().primaryCheck!!.isProvisional)
        assertNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `apertura rechazada con su efectivo aun en camino - se queda hasta que la cola lo resuelve`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.trabajo["local-5"] = TrabajoSinResolver(2, 1, setOf("OPEN_TABLE", "PAY_CASH"), 4500)

        m.repo.refresh(venue).getOrThrow()
        assertTrue("El efectivo sigue en camino: la tarjeta se queda", m.mesa5().primaryCheck!!.isProvisional)

        m.rechazar(tipos = setOf("OPEN_TABLE", "PAY_CASH")) // el SERVIDOR también rechazó el efectivo: va a «Operaciones por revisar»
        m.repo.refresh(venue).getOrThrow()
        assertTrue(m.mesa5().openOrders.isEmpty())
        assertNotNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `el gerente ya descarto el rechazo (sin filas en la cola) - tambien sale`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.trabajo["local-5"] = TrabajoSinResolver(0, 0, emptySet(), 0)

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.mesa5().openOrders.isEmpty())
    }

    @Test fun `una apertura aceptada (ligada a su cuenta del servidor) nunca se toma por rechazada`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        drafts.save(venue, "local-5", emptyList(), mapOf("ronda-1" to listOf(linea("l1"))))
        drafts.promote(venue, "local-5", "real-5")
        m.trabajo["local-5"] = TrabajoSinResolver(0, 0, emptySet(), 0)
        coEvery { m.api.getTables(venue) } returns TablesResponse(capabilities = conCapacidad, data = listOf(mesa.copy(status = "OCCUPIED",
            openOrders = listOf(OpenCheckSummary(id = "real-5", orderNumber = "A-1", total = 30.0)))))

        m.repo.refresh(venue).getOrThrow()

        assertEquals(listOf("real-5"), m.mesa5().openOrders.map { it.id })
        assertNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `con la cuenta abierta en pantalla no sale - sale al volver al plano`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed(quedarseEnLaMesa = true)
        m.rechazar()

        m.repo.refresh(venue).getOrThrow()
        assertTrue("El MESERO está dentro de la cuenta", m.mesa5().primaryCheck!!.isProvisional)
        assertNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))

        m.session.clear()
        m.repo.refresh(venue).getOrThrow()
        assertTrue(m.mesa5().openOrders.isEmpty())
        assertNotNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `con productos sin mandar en su borrador se conserva`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        drafts.save(venue, "local-5", listOf(linea("sin-mandar")), emptyMap())
        m.rechazar()

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.mesa5().primaryCheck!!.isProvisional)
    }

    @Test fun `sin respuesta del servidor no se quita (lo decide el servidor)`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.rechazar()
        coEvery { m.api.getTables(venue) } throws java.io.IOException("sin red")

        assertTrue(m.repo.refresh(venue).isFailure)

        assertTrue(m.mesa5().primaryCheck!!.isProvisional)
        assertNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `si la cola no se puede leer se conserva`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        coEvery { m.outbox.trabajoSinResolverDeLaOrden(venue, any()) } throws IllegalStateException("base ocupada")

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.mesa5().primaryCheck!!.isProvisional)
    }

    @Test fun `cuenta con nombre rechazada sale de su ficha y el aviso dice su nombre`() = prueba { drafts ->
        val m = mundo(drafts, mesas = listOf(mesa, ficha))
        m.abrirSinRed(tableId = "b1", numero = "Barra 1", local = "local-juan", nombre = "Juan")
        m.rechazar("local-juan")

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.repo.tables.value.single { it.id == "b1" }.openOrders.isEmpty())
        assertEquals(avisoDeAperturasRechazadas(listOf("la cuenta «Juan»")), m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `D8 - cuenta cobrada y soltada sin red cuya apertura se rechazo no vuelve al plano`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed(quedarseEnLaMesa = true)
        m.trabajo["local-5"] = TrabajoSinResolver(2, 0, setOf("OPEN_TABLE", "PAY_CASH"), 4500)
        m.repo.clearTable(venue, "t5", "local-5").getOrThrow()
        assertTrue(m.repo.soltarTrasCobroSinRed(venue, "t5", "local-5", setOf("local-5")) { true })
        m.session.clear()
        m.rechazar(tipos = setOf("OPEN_TABLE", "PAY_CASH"))

        m.repo.refresh(venue).getOrThrow()

        assertTrue("El SERVIDOR nunca tuvo esa cuenta: la mesa queda libre", m.mesa5().openOrders.isEmpty())
        assertNotNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `Codex r1-1 una ronda guardada que nunca se encolo retiene la tarjeta (al abrirla se vuelve a encolar)`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        drafts.save(venue, "local-5", emptyList(), mapOf("ronda-x" to listOf(linea("r1"))))
        m.rechazar()

        m.repo.refresh(venue).getOrThrow()
        assertTrue("Su ronda no tiene fila en la cola: la tarjeta es la única entrada para recuperarla", m.mesa5().primaryCheck!!.isProvisional)

        m.estados["ronda-x"] = MutableStateFlow(SyncIntentEntity.STATUS_REJECTED) // se reencoló y el SERVIDOR también la rechazó
        m.repo.refresh(venue).getOrThrow()
        assertTrue(m.mesa5().openOrders.isEmpty())
    }

    @Test fun `Codex r1-2 la apertura que sube mientras se lee la cola no se toma por rechazada`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        // El replay liga la cuenta y marca ACKED justo mientras el plano lee la cola: la cola ya sale vacía.
        coEvery { m.outbox.trabajoSinResolverDeLaOrden(venue, any()) } coAnswers {
            drafts.promote(venue, "local-5", "real-5"); TrabajoSinResolver(0, 0, emptySet(), 0)
        }
        coEvery { m.api.getTables(venue) } returns TablesResponse(capabilities = conCapacidad, data = listOf(mesa.copy(status = "OCCUPIED",
            openOrders = listOf(OpenCheckSummary(id = "real-5", orderNumber = "A-1", total = 0.0)))))

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.mesa5().openOrders.any { it.id == "real-5" })
        assertNull("Se abrió bien: no hay aviso de rechazo", m.repo.tomarAvisoDeAperturasRechazadas(venue))
        m.repo.refresh(venue).getOrThrow() // la siguiente lectura (la que pide el acuse) ya la ve ligada
        assertEquals(listOf("real-5"), m.mesa5().openOrders.map { it.id })
    }

    @Test fun `Codex r1-7 si el gerente ya descarto el rechazo, sale sin mandar a buscarlo`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.trabajo["local-5"] = TrabajoSinResolver(0, 0, emptySet(), 0)

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.mesa5().openOrders.isEmpty())
        assertNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `Codex r1-8 el aviso de una sucursal no sale en otra`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.rechazar()
        m.repo.refresh(venue).getOrThrow()

        assertNull(m.repo.tomarAvisoDeAperturasRechazadas("otra-sucursal"))
    }

    @Test fun `Codex r1-5 si el plano no se pudo guardar, el aviso no se repite`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.rechazar()
        coEvery { m.dao.upsert(any()) } throws IllegalStateException("disco lleno")

        m.repo.refresh(venue).getOrThrow()
        assertNotNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
        m.repo.refresh(venue).getOrThrow() // la foto en disco sigue con la tarjeta
        assertNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `la mesa archivada que solo se rearmaba por la cuenta rechazada se va con ella`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.rechazar()
        coEvery { m.api.getTables(venue) } returns TablesResponse(data = emptyList(), capabilities = conCapacidad)

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.repo.tables.value.isEmpty())
        assertEquals(avisoDeAperturasRechazadas(listOf("«Mesa 5»")), m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `Codex r2-3 lo que se encola para la cuenta mientras viaja el GET la retiene`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.rechazar()
        coEvery { m.api.getTables(venue) } coAnswers {
            m.trabajo["local-5"] = TrabajoSinResolver(2, 1, setOf("OPEN_TABLE", "MOVE_ORDER"), 0) // «Mover» quedó en la cola
            TablesResponse(data = listOf(mesa), capabilities = conCapacidad)
        }

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.mesa5().primaryCheck!!.isProvisional)
        assertNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `Codex r2-4 si el gerente descarta el rechazo mientras viaja el GET, sale sin aviso`() = prueba { drafts ->
        val m = mundo(drafts)
        m.abrirSinRed()
        m.rechazar()
        coEvery { m.api.getTables(venue) } coAnswers {
            m.trabajo["local-5"] = TrabajoSinResolver(0, 0, emptySet(), 0)
            TablesResponse(data = listOf(mesa), capabilities = conCapacidad)
        }

        m.repo.refresh(venue).getOrThrow()

        assertTrue(m.mesa5().openOrders.isEmpty())
        assertNull(m.repo.tomarAvisoDeAperturasRechazadas(venue))
    }

    @Test fun `texto del aviso - una y varias`() {
        assertEquals("No se pudo abrir «Mesa 5»" to
            "El servidor la rechazó al volver la conexión. Quedó en «Operaciones por revisar»: avísale a un encargado.",
            avisoDeAperturasRechazadas(listOf("«Mesa 5»")))
        assertEquals("No se pudieron abrir «Mesa 5» y la cuenta «Juan»" to
            "El servidor las rechazó al volver la conexión. Quedaron en «Operaciones por revisar»: avísale a un encargado.",
            avisoDeAperturasRechazadas(listOf("«Mesa 5»", "la cuenta «Juan»")))
        assertEquals("No se pudieron abrir «Mesa 1», «Mesa 2» y «Mesa 3»", avisoDeAperturasRechazadas(listOf("«Mesa 1»", "«Mesa 2»", "«Mesa 3»"))?.first)
        assertNull(avisoDeAperturasRechazadas(emptyList()))
        assertEquals("No se pudieron separar «Mesa 4 - 2» y «Mesa 4 - 3»", com.avoqado.pos.tables.domain.avisoDeSeparacionesRechazadas(listOf("«Mesa 4 - 2»", "«Mesa 4 - 3»")).first)
    }
}
