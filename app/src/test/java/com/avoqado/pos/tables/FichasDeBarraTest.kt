package com.avoqado.pos.tables

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.AperturaPendiente
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.tables.data.AvisosDeMesa
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.FloorPlanArea
import com.avoqado.pos.tables.data.FloorPlanPayload
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.TablesResponse
import com.avoqado.pos.tables.data.pedidosDeLaRonda
import com.avoqado.pos.tables.domain.FloorLayoutBuilder
import com.avoqado.pos.tables.domain.destinosDeMover
import com.avoqado.pos.tables.domain.elegirFicha
import com.avoqado.pos.tables.domain.etiqueta
import com.avoqado.pos.tables.domain.soloLaCuenta
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import com.avoqado.pos.tables.presentation.etiquetaDelTipoDeOrden
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.lan.Apertura
import com.avoqado.pos.core.data.lan.LanHubService
import com.avoqado.pos.core.data.lan.LeaseOutcome
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.tables.data.ApiFuenteDeVersiones
import com.avoqado.pos.tables.data.FloorPlanRepository
import com.avoqado.pos.tables.presentation.SIN_FICHAS_SIN_RED
import com.avoqado.pos.tables.presentation.TableActionState
import com.avoqado.pos.tables.presentation.TablesViewModel
import com.avoqado.pos.tables.presentation.esAvisoSinRed
import com.avoqado.pos.tables.presentation.layoutAlDia
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Cuenta con nombre (fichas de barra, 27-nov): una ficha es una mesa real sin lugar en el plano («Barra N»). La pantalla la saca del
 * plano y enseña una tarjeta por cada cuenta viva en «Sin mesa»; el nombre de la cuenta sale donde hoy sale «Mesa N».
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FichasDeBarraTest {
    private val coloresDeMesa = com.avoqado.pos.tables.data.coloresDeMesaEnMemoria()

    @get:Rule val main = MainDispatcherRule()

    private val area = FloorPlanArea(id = "a1", name = "Salón", sortOrder = 0)
    private val plano = FloorPlanPayload(areas = listOf(area), floorPlanVersion = "v1")
    private val mesa = DiningTable(id = "m1", number = "1", areaId = "a1", areaName = "Salón", positionX = 0.5f, positionY = 0.5f)
    private val juan = OpenCheckSummary(id = "o-juan", orderNumber = "ORD-1", name = "Juan", createdAt = "2026-11-27T20:00:00Z")
    private val ana = OpenCheckSummary(id = "o-ana", orderNumber = "ORD-2", name = "Ana", createdAt = "2026-11-27T20:05:00Z")
    private fun ficha(n: Int, vararg cuentas: OpenCheckSummary) =
        DiningTable(id = "f$n", number = "Barra $n", capacity = 1, isTabSlot = true, openOrders = cuentas.toList())

    // MARK: - El plano y «Sin mesa»

    @Test fun `las fichas no salen en el plano, ni sin acomodar, ni en las pestañas de área`() {
        val layout = FloorLayoutBuilder.build(listOf(mesa, ficha(1, juan), ficha(2)), plano, "v1")
        assertEquals(listOf("m1"), layout.placedByTab.values.flatten().map { it.table.id })
        assertTrue(layout.unplaced.isEmpty())
        assertEquals(listOf("a1"), layout.tabs.map { it.key })
        assertEquals(listOf("m1"), layout.listByTab["a1"]!!.map { it.id })
        assertTrue(layout.listByTab.values.flatten().none { it.isTabSlot })
    }

    @Test fun `una tarjeta por cuenta viva - dos cuentas en una ficha son dos tarjetas y las libres no salen`() {
        val provisional = OpenCheckSummary(id = "local-1", orderNumber = "LOCAL-1", name = "Pepe", isProvisional = true)
        val layout = FloorLayoutBuilder.build(listOf(mesa, ficha(1, juan, ana), ficha(2), ficha(3, provisional)), plano, "v1")
        assertEquals(3, layout.cuentasSinMesa.size)
        assertEquals(listOf("o-juan", "o-ana", "local-1"), layout.cuentasSinMesa.map { it.second.id })
        // Cada tarjeta lleva SÓLO su cuenta: toda acción desde ahí usa ese orderId (Arreglo #3).
        layout.cuentasSinMesa.forEach { (t, c) -> assertEquals(listOf(c.id), t.openOrders.map { it.id }); assertEquals(c.id, t.primaryCheck!!.id) }
        assertTrue(layout.hayFichas)
    }

    @Test fun `con fichas la lista del teléfono trae la pestaña Sin mesa al final, y sin fichas queda como hoy`() {
        val con = FloorLayoutBuilder.build(listOf(mesa, ficha(1)), plano, "v1")
        assertEquals(listOf("a1", FloorLayoutBuilder.SIN_MESA_KEY), con.listTabs.map { it.key })
        assertEquals("Sin mesa", con.listTabs.last().title)
        val sin = FloorLayoutBuilder.build(listOf(mesa), plano, "v1")
        assertEquals(listOf("a1"), sin.listTabs.map { it.key })
        assertFalse(sin.hayFichas)
        assertTrue(sin.cuentasSinMesa.isEmpty())
    }

    @Test fun `Mover nunca ofrece fichas como destino`() {
        val libre = mesa.copy(id = "m2", number = "2")
        assertEquals(listOf("m2"), destinosDeMover(listOf(mesa.copy(openOrders = listOf(juan)), libre, ficha(1), ficha(2)), origen = "m1").map { it.id })
    }

    // MARK: - Elegir ficha

    @Test fun `elegirFicha toma la libre de menor número que no esté apartada`() {
        val fichas = listOf(ficha(10), ficha(2, juan), ficha(3), ficha(1, ana), ficha(4))
        assertEquals("f3", elegirFicha(fichas, apartadas = emptySet())?.id)
        assertEquals("f4", elegirFicha(fichas, apartadas = setOf("f3"))?.id)
        assertEquals("f10", elegirFicha(fichas, apartadas = setOf("f3", "f4"))?.id)
        assertEquals(null, elegirFicha(fichas + mesa, apartadas = setOf("f3", "f4", "f10")))
    }

    // MARK: - El nombre en pantalla e impresos

    @Test fun `la etiqueta de una ficha es el nombre de su cuenta - sin nombre Barra N - y una mesa sigue siendo Mesa N`() {
        assertEquals("Juan", ficha(1, juan).soloLaCuenta(juan).etiqueta)
        assertEquals("Ana", ficha(1, juan, ana).soloLaCuenta(ana).etiqueta)
        assertEquals("Barra 7", ficha(7, juan.copy(name = null)).etiqueta)
        assertEquals("Mesa 1", mesa.copy(openOrders = listOf(juan)).etiqueta)
    }

    @Test fun `la sesión de una ficha dice Juan en la cuenta, la comanda, MARCHAR, la pre-cuenta y el ticket`() {
        val sesion = TableSession.Active(tableId = "f1", tableNumber = "Barra 1", areaName = null, orderId = "o-juan",
            orderNumber = "ORD-1", version = 1, totalCents = 0, mode = TableSession.Mode.ORDERING, esFicha = true, nombreDeCuenta = "Juan")
        assertEquals("Juan", sesion.etiqueta)
        assertEquals("Juan", sesion.label)
        assertEquals("Mesa 5 · Salón", sesion.copy(esFicha = false, nombreDeCuenta = null, tableNumber = "5", areaName = "Salón").label)
        // Ticket: el «Tipo» es la etiqueta de la sesión del cobro; sin sesión, lo de hoy.
        assertEquals("Mesa 5", etiquetaDelTipoDeOrden("5", null))
        // Comanda (y la pantalla de cocina): «Juan · Postres».
        val linea = PendingLine(CartItem(type = CartItemType.ProductItem("p1"), name = "Café", unitPrice = 4500), null)
        val pedidos = pedidosDeLaRonda(listOf(linea), "r1", sesion.tableNumber, null, etiqueta = sesion.etiqueta)
        assertEquals("Juan", pedidos.single().orderType)
        assertEquals("Juan", pedidos.single().etiquetaPantalla)
        assertEquals("Mesa 8", pedidosDeLaRonda(listOf(linea), "r1", "8", null).single().etiquetaPantalla)
    }

    @Test fun `la cuenta provisional guarda el nombre desde el toque (tarjeta y comanda dicen Juan sin red)`() = runTest {
        val rows = mutableMapOf<String, CachedPayloadEntity>()
        val dao = mockk<CachedPayloadDao>()
        coEvery { dao.get(any()) } answers { rows[firstArg()] }
        coEvery { dao.upsert(any()) } answers { val row = firstArg<CachedPayloadEntity>(); rows[row.cacheKey] = row }
        val api = mockk<ApiService>()
        coEvery { api.getTables("v") } returns TablesResponse(data = listOf(ficha(1)))
        val root = java.nio.file.Files.createTempDirectory("fichas").toFile()
        try {
            val session = TableSession()
            val repo = TableServiceRepository(api, PayloadCache(dao), mockk<SyncOutbox>(relaxed = true), session,
                mockk<RoleManager>(relaxed = true), TableRoundDraftStore(root), coloresDeMesa)
            repo.refresh("v").getOrThrow()
            session.start(TableSession.Active(tableId = "f1", tableNumber = "Barra 1", areaName = null, orderId = "local", orderNumber = "LOCAL",
                version = 1, totalCents = 0, mode = TableSession.Mode.ORDERING, isProvisional = true, esFicha = true, nombreDeCuenta = "Juan",
                meseroNombre = "Ana"))
            repo.markTableOccupiedLocally("f1", 2, "v")
            val check = repo.tables.value.single().openOrders.single()
            assertEquals("Juan", check.name)
            // La tarjeta provisional dice quién la abrió y desde cuándo.
            assertEquals("Ana", check.waiterName)
            assertTrue(check.createdAt != null)
            val tarjeta = FloorLayoutBuilder.build(repo.tables.value, null).cuentasSinMesa.single()
            assertEquals("Juan", tarjeta.first.etiqueta)
        } finally { root.deleteRecursively() }
    }

    // MARK: - Abrir cuenta (siempre por la cola, Arreglos #1 y #2)

    private val venue = "test-fichas"
    private val repo = mockk<TableServiceRepository>(relaxed = true).escribeConLaCola().also {
        every { it.tomarAvisoDeAperturasRechazadas(any()) } returns null // D20: sin aperturas rechazadas por avisar
    }
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val sesion = TableSession()
    private val hub = mockk<LanHubService>(relaxed = true)
    private val mesas = MutableStateFlow<List<DiningTable>>(emptyList())
    private val conRed = MutableStateFlow(true)
    private val payloads = mutableListOf<JsonObject>()
    private val tipos = mutableListOf<String>()
    /** Lo que pasa justo al escribir cada fila de la cola, por su tipo. */
    private var alEncolar: (String) -> Unit = {}
    /** Quién usa la tableta. */
    private var persona = "mesero-A"
    /** Lo que contesta el Hub por mesa (por omisión, isla). */
    private var hubDice: (String) -> LeaseOutcome = { LeaseOutcome.NoHub }
    /** `tables:update` de quien opera (por omisión, sí). */
    private var puedeMesas = true
    private val roles = mockk<RoleManager>(relaxed = true)

    private fun vm(): TablesViewModel {
        every { repo.tables } returns mesas
        every { repo.isLoading } returns MutableStateFlow(false)
        every { repo.idVigente(any(), any()) } answers { secondArg() }
        every { roles.canUpdateTables } answers { puedeMesas }
        every { outbox.nextLocalFolio(venue) } returns "LOCAL-001"
        coEvery { outbox.enqueue(any(), capture(tipos), capture(payloads), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            alEncolar(secondArg()); "i1"
        }
        every { hub.abrirApertura(any(), any(), any()) } answers { Apertura("ap-${firstArg<String>()}", firstArg(), secondArg(), thirdArg(), venue, 0L) }
        coEvery { hub.esperarApertura(any(), any(), any()) } answers { hubDice(firstArg<Apertura>().tableId) }
        val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns venue; every { it.userId } answers { persona } }
        val monitor = mockk<ConnectivityMonitor>(relaxed = true).also {
            every { it.isConnected } returns conRed
            every { it.isServerReachable } returns conRed
        }
        return TablesViewModel(repo, mockk(relaxed = true), sesion, mockk(relaxed = true), storage, outbox, hub,
            FloorPlanRepository(mockk(relaxed = true), mockk(relaxed = true)), roles, mockk<ApiFuenteDeVersiones>(relaxed = true),
            mockk(relaxed = true), connectivityMonitor = monitor).also { it.discoParaFusionar = kotlin.coroutines.EmptyCoroutineContext }
    }

    private var ultimoEstado: TableActionState? = null
    private fun TestScope.abrirCuenta(nombre: String = "  Juan ", comensales: Int = 2, tipo: String = "DINE_IN"): Int {
        val subject = vm()
        var listas = 0
        try {
            subject.abrirCuenta(nombre, comensales, tipo) { listas++ }
            advanceUntilIdle()
            ultimoEstado = subject.actionState.value
        } finally { subject.viewModelScope.cancel() }
        return listas
    }

    @Test fun `con red abrir cuenta encola OPEN_TABLE con el nombre y visita nueva, nunca el POST de abrir, y entra a la cuenta Juan`() = runTest {
        mesas.value = listOf(mesa, ficha(3), ficha(1, ana), ficha(2))
        assertEquals(1, abrirCuenta())
        coVerify(exactly = 0) { repo.openTable(any(), any(), any()) }
        assertEquals(listOf(SyncIntentTypes.OPEN_TABLE), tipos)
        val p = payloads.single()
        assertEquals("f2", p["tableId"]!!.jsonPrimitive.content)
        assertEquals("Juan", p["customerName"]!!.jsonPrimitive.content)
        assertEquals("true", p["visitaNueva"]!!.jsonPrimitive.content)
        assertEquals("2", p["covers"]!!.jsonPrimitive.content)
        val activa = sesion.current()!!
        assertTrue(activa.esFicha && activa.isProvisional)
        assertEquals("Juan", activa.etiqueta)
        assertEquals("f2", activa.tableId)
        coVerify { repo.markTableOccupiedLocally("f2", 2, venue, any(), any(), any()) }
    }

    @Test fun `no elige una ficha con una apertura propia pendiente en la cola`() = runTest {
        mesas.value = listOf(ficha(1), ficha(2))
        coEvery { outbox.aperturasPendientes(venue) } returns listOf(AperturaPendiente(tableId = "f1", localOrderId = "l1"))
        abrirCuenta()
        assertEquals("f2", payloads.single()["tableId"]!!.jsonPrimitive.content)
    }

    @Test fun `si el Hub niega la ficha prueba la siguiente`() = runTest {
        mesas.value = listOf(ficha(1), ficha(2), ficha(3))
        hubDice = { if (it == "f3") LeaseOutcome.NoHub else LeaseOutcome.Taken("Caja 2") }
        assertEquals(1, abrirCuenta())
        assertEquals("f3", payloads.single()["tableId"]!!.jsonPrimitive.content)
        assertEquals("Juan", sesion.current()!!.etiqueta)
    }

    @Test fun `si el Hub niega cinco fichas se rinde con un aviso y no encola nada`() = runTest {
        mesas.value = (1..7).map { ficha(it) }
        hubDice = { LeaseOutcome.Taken("Caja 2") }
        val subject = vm()
        try {
            subject.abrirCuenta("Juan", 2) {}
            advanceUntilIdle()
            assertTrue(subject.actionState.value is TableActionState.Error)
        } finally { subject.viewModelScope.cancel() }
        assertTrue(payloads.isEmpty())
        io.mockk.verify(exactly = 5) { hub.abrirApertura(any(), any(), any()) }
    }

    @Test fun `sin fichas libres y con red pide más al SERVIDOR, refresca y vuelve a intentar`() = runTest {
        mesas.value = listOf(ficha(1, juan))
        coEvery { repo.ensureTabSlots(venue) } answers { mesas.value = mesas.value + ficha(2); Result.success(Unit) }
        assertEquals(1, abrirCuenta("Ana"))
        coVerify(exactly = 1) { repo.ensureTabSlots(venue) }
        assertEquals("f2", payloads.single()["tableId"]!!.jsonPrimitive.content)
    }

    @Test fun `sin red y sin fichas libres dice el aviso y no encola nada`() = runTest {
        mesas.value = listOf(ficha(1, juan))
        conRed.value = false
        val subject = vm()
        try {
            subject.abrirCuenta("Ana", 2) {}
            advanceUntilIdle()
            assertEquals(TableActionState.Error(SIN_FICHAS_SIN_RED), subject.actionState.value)
        } finally { subject.viewModelScope.cancel() }
        assertTrue(payloads.isEmpty())
        coVerify(exactly = 0) { repo.ensureTabSlots(any()) }
        assertNull(sesion.current())
    }

    @Test fun `sin red con una ficha libre abre igual por la cola`() = runTest {
        mesas.value = listOf(ficha(1))
        conRed.value = false
        assertEquals(1, abrirCuenta())
        assertEquals("Juan", payloads.single()["customerName"]!!.jsonPrimitive.content)
    }

    // MARK: - hz:0dc01bdd:D3 · «Ana llamó, pasa por su pedido»

    /** Codex r1 #1: el tipo no puede ir por otro camino que la apertura: el SERVIDOR todavía no conoce la cuenta. */
    @Test fun `D3 la cuenta de Ana para Recoger deja su tipo en la cola justo detras de su apertura, con red y sin red`() = runTest {
        listOf(true, false).forEach { red ->
            conRed.value = red
            mesas.value = listOf(ficha(1)); tipos.clear(); payloads.clear(); sesion.clear()
            assertEquals(1, abrirCuenta("Ana", 0, "PICKUP"))
            assertEquals("con red = $red", listOf("OPEN_TABLE", "UPDATE_DETAILS"), tipos)
            val (apertura, detalle) = payloads
            assertEquals(apertura["localOrderId"], detalle["localOrderId"])
            assertEquals(sesion.current()!!.localOrderId, detalle["localOrderId"]!!.jsonPrimitive.content)
            assertEquals("PICKUP", detalle["orderType"]!!.jsonPrimitive.content)
            assertEquals("sólo el tipo: lo demás de la cuenta no cambia", setOf("localOrderId", "orderType"), detalle.keys)
        }
        coVerify(exactly = 0) { repo.updateOrderDetails(any(), any(), any(), any()) }
    }

    @Test fun `D3 en el local no manda nada de mas`() = runTest {
        mesas.value = listOf(ficha(1))
        assertEquals(1, abrirCuenta("Ana", 2, "DINE_IN"))
        assertEquals(listOf("OPEN_TABLE"), tipos)
    }

    /** Desde la pantalla ya nadie lo pondría: el MESERO está en otra cuenta. */
    @Test fun `D3 si se entra a otra cuenta mientras se guarda la apertura, el tipo de Ana igual queda en la cola`() = runTest {
        mesas.value = listOf(ficha(1))
        alEncolar = { if (it == "OPEN_TABLE") sesion.start(TableSession.Active("m1", "1", "Salón", "o-9", "ORD-9", 1, 0, TableSession.Mode.ORDERING)) }
        assertEquals("no se navega", 0, abrirCuenta("Ana", 0, "PICKUP"))
        assertEquals(listOf("OPEN_TABLE", "UPDATE_DETAILS"), tipos)
    }

    /** La apertura ya quedó guardada: decir «No se pudo guardar la mesa» haría que el MESERO la abriera otra vez. */
    @Test fun `D3 si el tipo no se puede guardar la cuenta de Ana abre igual`() = runTest {
        mesas.value = listOf(ficha(1))
        alEncolar = { if (it == "UPDATE_DETAILS") throw java.io.IOException("disco lleno") }
        assertEquals(1, abrirCuenta("Ana", 0, "PICKUP"))
        assertEquals("Ana", sesion.current()!!.etiqueta)
        assertEquals(TableActionState.Idle, ultimoEstado)
    }

    @Test fun `D3 si entra otra persona justo entonces, el tipo no sube a su nombre`() = runTest {
        mesas.value = listOf(ficha(1))
        alEncolar = { if (it == "OPEN_TABLE") persona = "mesero-B" }
        abrirCuenta("Ana", 0, "PICKUP")
        assertEquals(listOf("OPEN_TABLE"), tipos)
    }

    @Test fun `un nombre vacío no abre nada`() = runTest {
        mesas.value = listOf(ficha(1))
        assertEquals(0, abrirCuenta("   "))
        assertTrue(payloads.isEmpty())
    }

    // MARK: - Cada tarjeta actúa sobre SU cuenta (Arreglo #3)

    @Test fun `anular, asignar y unir desde la tarjeta de Ana tocan sólo su cuenta, no la de Juan en la misma ficha`() = runTest {
        val f = ficha(1, juan, ana)
        mesas.value = listOf(f, mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9")))) // r7: el destino también está en el plano
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        coEvery { repo.assignOrder(any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.mergeOrders(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        val subject = vm()
        try {
            subject.bulkAnular(listOf(f.soloLaCuenta(ana)), "Error de entrada") { _, _, _ -> }
            subject.bulkAsignar(listOf(f.soloLaCuenta(ana)), "staff-2") { _, _, _ -> }
            advanceUntilIdle()
            subject.bulkUnir(mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9"))), listOf(f.soloLaCuenta(ana))) { _, _, _ -> }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 1) { repo.cancelOrder(venue, "o-ana", "Error de entrada", any()) }
        coVerify(exactly = 0) { repo.cancelOrder(venue, "o-juan", any(), any()) }
        coVerify(exactly = 1) { repo.assignOrder(venue, "o-ana", "staff-2") }
        coVerify(exactly = 0) { repo.assignOrder(venue, "o-juan", any()) }
        coVerify(exactly = 1) { repo.mergeOrders(venue, "o-mesa", "o-ana", any()) }
        coVerify(exactly = 0) { repo.mergeOrders(venue, any(), "o-juan", any()) }
    }

    @Test fun `la hoja de una tarjeta de ficha es la de SU cuenta`() = runTest {
        mesas.value = listOf(ficha(1, juan, ana))
        val subject = vm()
        try {
            subject.selectTable("f1", orderId = "o-ana")
            assertEquals(listOf("o-ana"), subject.selectedTable()!!.openOrders.map { it.id })
            assertEquals("Ana", subject.selectedTable()!!.etiqueta)
            subject.selectTable("f1", orderId = "o-ya-cobrada")
            assertNull("una cuenta que ya no está no abre la hoja de otra", subject.selectedTable())
        } finally { subject.viewModelScope.cancel() }
    }

    // MARK: - Ronda 1/5

    @Test fun `un negocio con sólo fichas tiene su pestaña Sin mesa y la pantalla no se queda en blanco`() {
        val fichas = listOf(ficha(1, juan), ficha(2))
        val layout = FloorLayoutBuilder.build(fichas, null)
        assertEquals(listOf(FloorLayoutBuilder.SIN_MESA_KEY), layout.listTabs.map { it.key })
        assertTrue(layout.listByTab.isEmpty())
        assertEquals(1, layout.cuentasSinMesa.size)
        assertTrue(layoutAlDia(fichas, layout))
        // Un cuadro atrás (el armado todavía no llega) sigue sin pintar «No hay mesas», como hoy.
        assertFalse(layoutAlDia(listOf(mesa), com.avoqado.pos.tables.domain.FloorLayout()))
    }

    @Test fun `mientras pide fichas al SERVIDOR la hoja dice Abriendo, y si se cierra no abre ni navega`() = runTest {
        mesas.value = listOf(ficha(1, juan))
        val subject = vm()
        var durante: TableActionState? = null
        coEvery { repo.ensureTabSlots(venue) } answers {
            durante = subject.actionState.value
            subject.selectTable(null) // el mesero cierra la hoja mientras el SERVIDOR contesta
            mesas.value = mesas.value + ficha(2)
            Result.success(Unit)
        }
        var listas = 0
        try {
            subject.abrirCuenta("Ana", 2) { listas++ }
            advanceUntilIdle()
            assertEquals(TableActionState.Working, durante)
            assertEquals(TableActionState.Idle, subject.actionState.value)
        } finally { subject.viewModelScope.cancel() }
        assertEquals(0, listas)
        assertTrue(payloads.isEmpty())
        assertNull(sesion.current())
    }

    @Test fun `pedir fichas se rinde rápido sin respuesta, como abrir mesa`() {
        val m = ApiService::class.java.methods.first { it.name == "ensureTabSlots" }
        val headers = m.getAnnotation(retrofit2.http.Headers::class.java)!!.value.toList()
        assertTrue(headers.any { it.startsWith(com.avoqado.pos.core.data.network.RendirseRapido.HEADER) })
    }

    @Test fun `el aviso sin red no es un error rojo`() {
        assertTrue(esAvisoSinRed(TableActionState.Error(SIN_FICHAS_SIN_RED)))
        assertFalse(esAvisoSinRed(TableActionState.Error("No se pudo abrir la cuenta")))
        assertFalse(esAvisoSinRed(TableActionState.Idle))
    }

    // MARK: - Auditoría final (Codex r5)

    @Test fun `r5-1 unir manda porCuenta con red y en la cola sin red`() = runTest {
        val api = mockk<ApiService>()
        val pedidos = mutableListOf<com.avoqado.pos.tables.data.MergeOrdersRequest>()
        coEvery { api.mergeOrders("v", "o-mesa", capture(pedidos)) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        val cola = mockk<SyncOutbox>(relaxed = true)
        val enCola = mutableListOf<JsonObject>()
        coEvery { cola.enqueue(any(), any(), capture(enCola), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns "i1"
        val root = java.nio.file.Files.createTempDirectory("fichas-unir").toFile()
        try {
            val r = TableServiceRepository(api, PayloadCache(mockk(relaxed = true)), cola, TableSession(), mockk(relaxed = true), TableRoundDraftStore(root), coloresDeMesa)
            r.mergeOrders("v", "o-mesa", "o-ana").getOrThrow()
            assertEquals(true, pedidos.single().porCuenta)
            assertTrue(kotlinx.serialization.json.Json.encodeToString(com.avoqado.pos.tables.data.MergeOrdersRequest.serializer(), pedidos.single())
                .contains("\"porCuenta\":true"))
            coEvery { api.mergeOrders("v", "o-mesa", any()) } throws java.net.ConnectException("sin red")
            r.mergeOrders("v", "o-mesa", "o-ana").getOrThrow()
            assertEquals("true", enCola.single()["porCuenta"]!!.jsonPrimitive.content)
            assertEquals("o-ana", enCola.single()["sourceOrderId"]!!.jsonPrimitive.content)
        } finally { root.deleteRecursively() }
    }

    @Test fun `r5-3 una ficha cobrada y soltada sin red se vuelve a usar aunque su apertura siga en la cola`() = runTest {
        mesas.value = listOf(ficha(1), ficha(2))
        coEvery { outbox.aperturasPendientes(venue) } returns listOf(AperturaPendiente(tableId = "f1", localOrderId = "l1"))
        every { repo.cuentaSoltadaSinRed(venue, "l1") } returns true
        assertEquals(1, abrirCuenta())
        assertEquals("f1", payloads.single()["tableId"]!!.jsonPrimitive.content)
    }

    @Test fun `r5-4 sin permiso de mesas no se ofrece abrir cuenta ni se encola nada`() = runTest {
        mesas.value = listOf(ficha(1))
        puedeMesas = false
        val subject = vm()
        try {
            assertFalse(subject.puedeAbrirCuenta)
            subject.abrirCuenta("Juan", 2) {}
            advanceUntilIdle()
            assertEquals(TableActionState.Error(TablesViewModel.SIN_PERMISO_PARA_ABRIR_CUENTA), subject.actionState.value)
        } finally { subject.viewModelScope.cancel() }
        assertTrue(payloads.isEmpty())
        assertNull(sesion.current())
        puedeMesas = true
        val otro = vm()
        try { assertTrue(otro.puedeAbrirCuenta) } finally { otro.viewModelScope.cancel() }
    }

    @Test fun `r5-4 el permiso de abrir cuenta espeja tables update en cada rol, con y sin lista del servidor`() {
        val storage = mockk<SecureStorage>()
        val roleManager = RoleManager(storage)
        com.avoqado.pos.core.domain.PermisosRealesDelServer.PorRol.forEach { (rol, permisos) ->
            every { storage.userRole } returns rol
            val concedido = permisos.any { it == "tables:update" || it == "tables:*" || it == "*:*" }
            every { storage.venuePermissions } returns permisos
            assertEquals("lista de $rol", concedido, roleManager.canUpdateTables)
            every { storage.venuePermissions } returns emptyList()
            assertEquals("respaldo de $rol", concedido, roleManager.canUpdateTables)
        }
    }

    @Test fun `r5-5 si la app muere entre guardar la apertura y el plano, al volver la tarjeta Juan regresa`() = runTest {
        val rows = mutableMapOf<String, CachedPayloadEntity>()
        val dao = mockk<CachedPayloadDao>()
        coEvery { dao.get(any()) } answers { rows[firstArg()] }
        coEvery { dao.upsert(any()) } answers { val row = firstArg<CachedPayloadEntity>(); rows[row.cacheKey] = row }
        val api = mockk<ApiService>()
        coEvery { api.getTables("v") } returns TablesResponse(data = listOf(mesa, ficha(1), ficha(2)))
        val cola = mockk<SyncOutbox>(relaxed = true)
        val pendientes = mutableListOf<AperturaPendiente>()
        coEvery { cola.aperturasPendientes("v") } answers { pendientes.toList() }
        // La cola real cuenta como en camino cada apertura PENDING (D20 no la toma por rechazada).
        coEvery { cola.trabajoSinResolverDeLaOrden("v", any()) } answers {
            val n = pendientes.count { it.localOrderId in secondArg<Set<String>>() }
            com.avoqado.pos.core.data.sync.TrabajoSinResolver(n, 0, if (n > 0) setOf("OPEN_TABLE") else emptySet(), 0)
        }
        val root = java.nio.file.Files.createTempDirectory("fichas-reinicio").toFile()
        fun repo() = TableServiceRepository(api, PayloadCache(dao), cola, TableSession(), mockk(relaxed = true), TableRoundDraftStore(root), coloresDeMesa)
        try {
            repo().refresh("v").getOrThrow() // el plano guardado, sin la cuenta
            // Se guardó el OPEN_TABLE y la app murió antes de guardar la tarjeta. Una mesa del plano pendiente no cambia (sin nombre).
            pendientes += AperturaPendiente(tableId = "f1", localOrderId = "l1", covers = 2, nombre = "Juan", folio = "LOCAL-007",
                mesero = "Ana", creadaEnMillis = 1_795_000_000_000L)
            pendientes += AperturaPendiente(tableId = "m1", localOrderId = "l2", covers = 4)
            val reinicio = repo()
            reinicio.hydrate("v")
            fun tarjetas() = FloorLayoutBuilder.build(reinicio.tables.value, null).cuentasSinMesa
            val (t, c) = tarjetas().single()
            assertEquals("Juan", t.etiqueta)
            assertEquals("f1", t.id)
            assertEquals("l1", c.id)
            assertEquals("LOCAL-007", c.orderNumber)
            assertEquals(2, c.covers)
            assertEquals("Ana", c.waiterName)
            assertTrue(c.isProvisional && c.createdAt != null)
            assertTrue("la mesa del plano no se toca", reinicio.tables.value.first { it.id == "m1" }.openOrders.isEmpty())
            // El refresco con red (el SERVIDOR aún no la conoce) no la borra ni la duplica.
            reinicio.refresh("v").getOrThrow()
            assertEquals(listOf("l1"), tarjetas().map { it.second.id })
            reinicio.hydrate("v")
            assertEquals(listOf("l1"), tarjetas().map { it.second.id })
        } finally { root.deleteRecursively() }
    }

    @Test fun `r5-9 el destino de Unir distingue dos Juan por su lugar y folio, y lo demás queda igual`() {
        val juan2 = juan.copy(id = "o-juan2", orderNumber = "ORD-0002")
        val a = ficha(1, juan.copy(orderNumber = "ORD-0001")).soloLaCuenta(juan.copy(orderNumber = "ORD-0001"))
        val b = ficha(2, juan2).soloLaCuenta(juan2)
        val m = mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9")))
        assertEquals(listOf("Juan · Barra 1 · #0001", "Juan · Barra 2 · #0002", "Mesa 1"),
            com.avoqado.pos.tables.domain.etiquetasParaElegir(listOf(a, b, m)))
        assertEquals(listOf("Juan", "Mesa 1"), com.avoqado.pos.tables.domain.etiquetasParaElegir(listOf(a, m)))
    }

    @Test fun `r5-pre la confirmacion de Unir y Anular sigue a la cuenta cuando el acuse cambia su id`() = runTest {
        val local = OpenCheckSummary(id = "local-1", orderNumber = "LOCAL-001", name = "Juan", isProvisional = true)
        val tarjeta = ficha(1, local).soloLaCuenta(local) // lo que el diálogo guardó al abrirse
        mesas.value = listOf(ficha(1, juan.copy(id = "o-srv")), mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9"))))
        coEvery { repo.mergeOrders(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        val subject = vm()
        every { repo.idVigente(venue, "local-1") } returns "o-srv" // el acuse llegó con el diálogo abierto
        try {
            subject.bulkUnir(mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9"))), listOf(tarjeta)) { _, _, _ -> }
            advanceUntilIdle()
            subject.bulkAnular(listOf(tarjeta), "Error de entrada") { _, _, _ -> }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 1) { repo.mergeOrders(venue, "o-mesa", "o-srv", any()) }
        coVerify(exactly = 0) { repo.mergeOrders(venue, any(), "local-1", any()) }
        coVerify(exactly = 1) { repo.cancelOrder(venue, "o-srv", "Error de entrada", any()) }
        coVerify(exactly = 0) { repo.cancelOrder(venue, "local-1", any(), any()) }
    }

    // MARK: - Segunda ola (Codex r6)

    /** Un plano guardado + una cola falsa (pendientes y confirmadas) + el borrador que liga el id local al del servidor. */
    private class Plano(val api: ApiService, val cola: SyncOutbox, val rows: MutableMap<String, CachedPayloadEntity>,
        val pendientes: MutableList<AperturaPendiente>, val promovidas: MutableMap<String, String>) {
        private val coloresDeMesa = com.avoqado.pos.tables.data.coloresDeMesaEnMemoria()
        fun repo(): TableServiceRepository {
            val dao = mockk<CachedPayloadDao>()
            coEvery { dao.get(any()) } answers { rows[firstArg()] }
            coEvery { dao.upsert(any()) } answers { val row = firstArg<CachedPayloadEntity>(); rows[row.cacheKey] = row }
            val drafts = mockk<TableRoundDraftStore>()
            every { drafts.loadResolved("v", any()) } answers { (promovidas[secondArg()] ?: secondArg<String>()) to TableRoundDraftStore.Snapshot() }
            return TableServiceRepository(api, PayloadCache(dao), cola, TableSession(), mockk(relaxed = true), drafts, coloresDeMesa)
        }
    }

    private fun plano(vararg mesasDelServidor: DiningTable): Plano {
        val api = mockk<ApiService>()
        coEvery { api.getTables("v") } returns TablesResponse(data = mesasDelServidor.toList())
        val cola = mockk<SyncOutbox>(relaxed = true)
        val pendientes = mutableListOf<AperturaPendiente>()
        coEvery { cola.aperturasPendientes("v") } answers { pendientes.filter { !it.confirmada } }
        coEvery { cola.aperturasConNombreConfirmadas("v", any()) } answers {
            pendientes.filter { it.confirmada && it.nombre != null && it.seq > secondArg<Long>() }.sortedBy { it.seq }
        }
        return Plano(api, cola, mutableMapOf(), pendientes, mutableMapOf())
    }

    private fun juanEnF1(confirmada: Boolean = false) = AperturaPendiente(tableId = "f1", localOrderId = "l1", covers = 2, nombre = "Juan",
        folio = "LOCAL-007", mesero = "Ana", creadaEnMillis = 1_795_000_000_000L, confirmada = confirmada, seq = if (confirmada) 7 else 0)

    @Test fun `r6-5 una apertura ya confirmada cuya tarjeta no se guardo vuelve al reiniciar sin red, y deja de volver tras un refresco`() = runTest {
        val p = plano(mesa, ficha(1), ficha(2))
        p.repo().refresh("v").getOrThrow() // el plano guardado, sin la cuenta
        // Subió el OPEN_TABLE y se guardó su acuse; la app murió antes de guardar la tarjeta o refrescar.
        p.pendientes += juanEnF1(confirmada = true)
        p.promovidas["l1"] = "o-srv"
        coEvery { p.api.getTables("v") } throws java.net.ConnectException("sin red")
        val sinRed = p.repo()
        sinRed.hydrate("v")
        sinRed.refresh("v") // falla: sigue la tarjeta
        val (t, c) = FloorLayoutBuilder.build(sinRed.tables.value, null).cuentasSinMesa.single()
        assertEquals("Juan", t.etiqueta)
        assertEquals("o-srv", c.id)
        assertFalse("el SERVIDOR ya la conoce", c.isProvisional)
        // Vuelve la red: el SERVIDOR la trae y luego se cobra; un reinicio sin red ya no la revive.
        coEvery { p.api.getTables("v") } returns TablesResponse(data = listOf(mesa, ficha(1, juan.copy(id = "o-srv")), ficha(2)))
        val conRed = p.repo()
        conRed.refresh("v").getOrThrow()
        assertEquals(listOf("o-srv"), FloorLayoutBuilder.build(conRed.tables.value, null).cuentasSinMesa.map { it.second.id })
        coEvery { p.api.getTables("v") } returns TablesResponse(data = listOf(mesa, ficha(1), ficha(2)))
        conRed.refresh("v").getOrThrow()
        coEvery { p.api.getTables("v") } throws java.net.ConnectException("sin red")
        val otraVez = p.repo()
        otraVez.hydrate("v")
        assertTrue(FloorLayoutBuilder.build(otraVez.tables.value, null).cuentasSinMesa.isEmpty())
    }

    @Test fun `r6-R3 sin el acuse, si el SERVIDOR ya trae a Juan en esa ficha no se agrega otra tarjeta`() = runTest {
        val p = plano(mesa, ficha(1, juan.copy(id = "o-real")), ficha(2))
        p.pendientes += juanEnF1()
        val r = p.repo()
        r.refresh("v").getOrThrow()
        assertEquals(listOf("o-real"), FloorLayoutBuilder.build(r.tables.value, null).cuentasSinMesa.map { it.second.id })
        // Con otra persona en la ficha, la de Juan sí vuelve (son dos cuentas).
        coEvery { p.api.getTables("v") } returns TablesResponse(data = listOf(mesa, ficha(1, ana.copy(id = "o-ana")), ficha(2)))
        r.refresh("v").getOrThrow()
        assertEquals(setOf("o-ana", "l1"), FloorLayoutBuilder.build(r.tables.value, null).cuentasSinMesa.map { it.second.id }.toSet())
    }

    @Test fun `r6-9 dos Juan con los mismos ultimos 4 digitos muestran los digitos que los distinguen`() {
        val a1 = juan.copy(id = "o-a", orderNumber = "ORD-10007")
        val a2 = juan.copy(id = "o-b", orderNumber = "ORD-20007")
        val f = ficha(1, a1, a2)
        assertEquals(listOf("Juan · Barra 1 · #10007", "Juan · Barra 1 · #20007"),
            com.avoqado.pos.tables.domain.etiquetasParaElegir(listOf(f.soloLaCuenta(a1), f.soloLaCuenta(a2))))
        // Las tarjetas usan la misma regla.
        assertEquals(listOf("#10007", "#20007"),
            com.avoqado.pos.tables.domain.foliosQueDistinguen(listOf(f.soloLaCuenta(a1), f.soloLaCuenta(a2))))
        assertEquals(listOf<String?>(null, null), com.avoqado.pos.tables.domain.foliosQueDistinguen(listOf(f.soloLaCuenta(a1), mesa)))
    }

    @Test fun `r6-R4 si otra caja movió la cuenta de la foto, Anular y Unir no la tocan y avisan`() = runTest {
        val tarjeta = ficha(1, juan).soloLaCuenta(juan) // la foto del diálogo
        val m3 = mesa.copy(id = "m3", number = "3", openOrders = listOf(juan)) // otra caja movió a Juan a la mesa 3
        val destino = mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9")))
        mesas.value = listOf(ficha(1), m3, destino)
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        coEvery { repo.mergeOrders(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        val anular = mutableListOf<Triple<Int, Int, String?>>()
        val unir = mutableListOf<Triple<Int, Int, String?>>()
        val subject = vm()
        try {
            subject.bulkAnular(listOf(tarjeta), "Error de entrada") { ok, fail, m -> anular += Triple(ok, fail, m) }
            advanceUntilIdle()
            subject.bulkUnir(destino, listOf(tarjeta)) { ok, fail, m -> unir += Triple(ok, fail, m) }
            advanceUntilIdle()
            subject.bulkUnir(tarjeta, listOf(destino)) { ok, fail, m -> unir += Triple(ok, fail, m) }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 0) { repo.cancelOrder(any(), any(), any(), any()) }
        coVerify(exactly = 0) { repo.clearTable(any(), any(), any()) }
        coVerify(exactly = 0) { repo.mergeOrders(any(), any(), any(), any()) }
        assertEquals(listOf(Triple(0, 1, TablesViewModel.CUENTA_CAMBIO_DE_LUGAR)), anular)
        assertEquals(listOf(Triple(0, 1, TablesViewModel.CUENTA_CAMBIO_DE_LUGAR), Triple(0, 1, TablesViewModel.CUENTA_CAMBIO_DE_LUGAR)), unir)
    }

    // MARK: - Tercera ola (Codex r7)

    @Test fun `r7 anular no toca la cuenta nueva de la mesa 3 si otra caja cobro la elegida y abrio otra`() = runTest {
        val elegida = OpenCheckSummary("o-vieja", "ORD-1")
        val foto = mesa.copy(id = "m3", number = "3", openOrders = listOf(elegida)) // lo que el diálogo guardó al abrirse
        mesas.value = listOf(foto.copy(openOrders = listOf(OpenCheckSummary("o-nueva", "ORD-2")))) // cobrada y reabierta por otra caja
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        var r: Triple<Int, Int, String?>? = null
        val subject = vm()
        try {
            subject.bulkAnular(listOf(foto), "Error de entrada") { ok, fail, m -> r = Triple(ok, fail, m) }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 0) { repo.cancelOrder(any(), any(), any(), any()) }
        coVerify(exactly = 0) { repo.clearTable(any(), any(), any()) }
        assertEquals(Triple(0, 1, TablesViewModel.CUENTA_CAMBIO_DE_LUGAR), r)
    }

    @Test fun `r7 en un lote de dos, la segunda que se mueve mientras se anula la primera se salta`() = runTest {
        val primera = mesa.copy(openOrders = listOf(OpenCheckSummary("o-1", "ORD-1")))
        val segunda = ficha(1, juan).soloLaCuenta(juan)
        val m3 = mesa.copy(id = "m3", number = "3")
        mesas.value = listOf(primera, ficha(1, juan), m3)
        coEvery { repo.cancelOrder(venue, "o-1", any(), any()) } answers {
            mesas.value = listOf(primera, ficha(1), m3.copy(openOrders = listOf(juan))) // otra caja mueve a Juan a la mesa 3
            Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        }
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        var r: Triple<Int, Int, String?>? = null
        val subject = vm()
        try {
            subject.bulkAnular(listOf(primera, segunda), "Error de entrada") { ok, fail, m -> r = Triple(ok, fail, m) }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 1) { repo.cancelOrder(venue, "o-1", any(), any()) }
        coVerify(exactly = 0) { repo.cancelOrder(venue, "o-juan", any(), any()) }
        coVerify(exactly = 0) { repo.clearTable(venue, "f1", any()) }
        assertEquals(Triple(1, 1, TablesViewModel.CUENTA_CAMBIO_DE_LUGAR), r)
    }

    @Test fun `r7 el refresco sólo pide confirmadas de ficha desde la última vista y no la de una mesa del plano`() = runTest {
        val p = plano(mesa, ficha(1), ficha(2))
        p.pendientes += juanEnF1(confirmada = true) // seq 7
        p.pendientes += AperturaPendiente(tableId = "m1", localOrderId = "l9", confirmada = true, seq = 8) // mesa del plano, sin nombre
        p.promovidas["l1"] = "o-srv"
        val r = p.repo()
        r.refresh("v").getOrThrow()
        coVerify { p.cola.aperturasConNombreConfirmadas("v", 0L) }
        r.refresh("v").getOrThrow()
        coVerify { p.cola.aperturasConNombreConfirmadas("v", 7L) }
    }

    // MARK: - Ola 4 (el SERVIDOR como juez)

    @Test fun `ola4 anular y unir mandan esperado con y sin red, y sin esperado el cuerpo queda como hoy`() = runTest {
        val api = mockk<ApiService>()
        val anulados = mutableListOf<com.avoqado.pos.tables.data.CancelOrderRequest>()
        val unidos = mutableListOf<com.avoqado.pos.tables.data.MergeOrdersRequest>()
        coEvery { api.cancelOrder("v", "o-1", capture(anulados)) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        coEvery { api.mergeOrders("v", "o-1", capture(unidos)) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        val cola = mockk<SyncOutbox>(relaxed = true)
        val enCola = mutableListOf<JsonObject>()
        coEvery { cola.enqueue(any(), any(), capture(enCola), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns "i1"
        val root = java.nio.file.Files.createTempDirectory("ola4").toFile()
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        try {
            val r = TableServiceRepository(api, PayloadCache(mockk(relaxed = true)), cola, TableSession(), mockk(relaxed = true), TableRoundDraftStore(root), coloresDeMesa)
            val anular = com.avoqado.pos.tables.data.EsperadoDeAnular("m3")
            val unir = com.avoqado.pos.tables.data.EsperadoDeUnir(com.avoqado.pos.tables.data.EsperadoDeAnular("m3"),
                listOf(com.avoqado.pos.tables.data.OrigenEsperado("o-2", null)))
            r.cancelOrder("v", "o-1", "Error", anular).getOrThrow()
            r.mergeOrders("v", "o-1", "o-2", unir).getOrThrow()
            assertEquals("""{"reason":"Error","esperado":{"tableId":"m3"}}""",
                json.encodeToString(com.avoqado.pos.tables.data.CancelOrderRequest.serializer(), anulados.single()))
            assertTrue(json.encodeToString(com.avoqado.pos.tables.data.MergeOrdersRequest.serializer(), unidos.single())
                .contains(""""esperado":{"destino":{"tableId":"m3"},"origenes":[{"orderId":"o-2","tableId":null}]}"""))
            assertEquals("""{"reason":"Error"}""", json.encodeToString(com.avoqado.pos.tables.data.CancelOrderRequest.serializer(),
                com.avoqado.pos.tables.data.CancelOrderRequest("Error")))
            coEvery { api.cancelOrder("v", "o-1", any()) } throws java.net.ConnectException("sin red")
            coEvery { api.mergeOrders("v", "o-1", any()) } throws java.net.ConnectException("sin red")
            r.cancelOrder("v", "o-1", "Error", anular).getOrThrow()
            r.mergeOrders("v", "o-1", "o-2", unir).getOrThrow()
            assertEquals("m3", enCola[0]["esperado"]!!.jsonObject["tableId"]!!.jsonPrimitive.content)
            val origen = enCola[1]["esperado"]!!.jsonObject["origenes"]!!.jsonArray.single().jsonObject
            assertEquals("o-2", origen["orderId"]!!.jsonPrimitive.content)
            assertEquals(kotlinx.serialization.json.JsonNull, origen["tableId"])
        } finally { root.deleteRecursively() }
    }

    private fun ordenMovida() = retrofit2.HttpException(retrofit2.Response.error<Any>(409,
        """{"code":"ORDER_MOVED","message":"cambió","orderIds":["o-1"]}""".toResponseBody("application/json".toMediaType())))

    @Test fun `ola4 con 409 ORDER_MOVED anular salta esa cuenta, avisa, sigue con la otra y manda donde estaba cada una`() = runTest {
        val m3 = mesa.copy(id = "m3", number = "3", openOrders = listOf(OpenCheckSummary("o-1", "ORD-1")))
        val f1 = ficha(1, juan)
        mesas.value = listOf(m3, f1)
        coEvery { repo.cancelOrder(venue, "o-1", any(), any()) } returns Result.failure(ordenMovida())
        coEvery { repo.cancelOrder(venue, "o-juan", any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        var r: Triple<Int, Int, String?>? = null
        val subject = vm()
        try {
            subject.bulkAnular(listOf(m3, f1.soloLaCuenta(juan)), "Error") { ok, fail, m -> r = Triple(ok, fail, m) }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify { repo.cancelOrder(venue, "o-1", "Error", com.avoqado.pos.tables.data.EsperadoDeAnular("m3")) }
        coVerify { repo.cancelOrder(venue, "o-juan", "Error", com.avoqado.pos.tables.data.EsperadoDeAnular("f1")) }
        coVerify(exactly = 0) { repo.clearTable(any(), any(), any()) } // Ola 8: anular nunca libera la mesa aparte
        coVerify { repo.refresh(venue) }
        assertEquals(Triple(1, 1, TablesViewModel.CUENTA_CAMBIO_DE_LUGAR), r)
    }

    @Test fun `ola4 con 409 ORDER_MOVED unir salta ese origen y sigue, con destino y origen esperados`() = runTest {
        val destino = mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9")))
        val m2 = mesa.copy(id = "m2", number = "2", openOrders = listOf(OpenCheckSummary("o-2", "ORD-2")))
        val f1 = ficha(1, juan)
        mesas.value = listOf(destino, m2, f1)
        coEvery { repo.mergeOrders(venue, "o-mesa", "o-2", any()) } returns Result.failure(ordenMovida())
        coEvery { repo.mergeOrders(venue, "o-mesa", "o-juan", any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        var r: Triple<Int, Int, String?>? = null
        val subject = vm()
        try {
            subject.bulkUnir(destino, listOf(m2, f1.soloLaCuenta(juan))) { ok, fail, m -> r = Triple(ok, fail, m) }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        val esperado = { origen: String, mesaDeOrigen: String -> com.avoqado.pos.tables.data.EsperadoDeUnir(
            com.avoqado.pos.tables.data.EsperadoDeAnular("m1"), listOf(com.avoqado.pos.tables.data.OrigenEsperado(origen, mesaDeOrigen))) }
        coVerify { repo.mergeOrders(venue, "o-mesa", "o-2", esperado("o-2", "m2")) }
        coVerify { repo.mergeOrders(venue, "o-mesa", "o-juan", esperado("o-juan", "f1")) }
        assertEquals(Triple(1, 1, TablesViewModel.CUENTA_CAMBIO_DE_LUGAR), r)
    }

    @Test fun `r8-1 una mesa del plano abierta sin red que ya subio se anula y une con su id del servidor`() = runTest {
        val local = OpenCheckSummary("l-5", "LOCAL-005", isProvisional = true)
        val foto = mesa.copy(id = "m5", number = "5", openOrders = listOf(local))
        val destino = mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9")))
        mesas.value = listOf(foto.copy(openOrders = listOf(OpenCheckSummary("o-srv5", "ORD-5"))), destino)
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        coEvery { repo.mergeOrders(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        val subject = vm()
        every { repo.idVigente(venue, "l-5") } returns "o-srv5"
        try {
            subject.bulkUnir(destino, listOf(foto)) { _, _, _ -> }
            advanceUntilIdle()
            subject.bulkAnular(listOf(foto), "Error") { _, _, _ -> }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 1) { repo.mergeOrders(venue, "o-mesa", "o-srv5", any()) }
        coVerify(exactly = 1) { repo.cancelOrder(venue, "o-srv5", "Error", any()) }
        coVerify(exactly = 0) { repo.cancelOrder(venue, "l-5", any(), any()) }
        coVerify(exactly = 0) { repo.mergeOrders(venue, any(), "l-5", any()) }
    }

    // MARK: - Ola 5 (Codex r9)

    @Test fun `r9-1 anular desde la hoja anula la cuenta que se mostro al abrir, nunca la siguiente de la mesa`() = runTest {
        val foto = mesa.copy(id = "m3", number = "3", openOrders = listOf(OpenCheckSummary("o-ana", "ORD-1", name = "Ana")))
        mesas.value = listOf(foto.copy(openOrders = listOf(OpenCheckSummary("o-luis", "ORD-2", name = "Luis")))) // otra caja cobró a Ana y entró Luis
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        val subject = vm()
        try {
            subject.selectTable("m3") // su hoja, abierta
            subject.anularCuenta(foto, "Error")
            advanceUntilIdle()
            assertEquals(TableActionState.Error(TablesViewModel.CUENTA_CAMBIO_DE_LUGAR), subject.actionState.value)
            coVerify(exactly = 0) { repo.cancelOrder(any(), any(), any(), any()) }
            coVerify(exactly = 0) { repo.clearTable(any(), any(), any()) }
            // Ana sigue ahí: se anula Ana, con la mesa donde se vio.
            mesas.value = listOf(foto)
            subject.anularCuenta(foto, "Error")
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 1) { repo.cancelOrder(venue, "o-ana", "Error", com.avoqado.pos.tables.data.EsperadoDeAnular("m3")) }
        coVerify(exactly = 0) { repo.cancelOrder(venue, "o-luis", any(), any()) }
    }

    @Test fun `r9-3 una cuenta provisional elegida desde el plano anula y une por la cola con su id local en el campo local`() = runTest {
        val rows = mutableMapOf<String, CachedPayloadEntity>()
        val dao = mockk<CachedPayloadDao>()
        coEvery { dao.get(any()) } answers { rows[firstArg()] }
        coEvery { dao.upsert(any()) } answers { val row = firstArg<CachedPayloadEntity>(); rows[row.cacheKey] = row }
        val api = mockk<ApiService>()
        coEvery { api.getTables("v") } returns TablesResponse(data = listOf(mesa, ficha(1)))
        val cola = mockk<SyncOutbox>(relaxed = true)
        val tipos2 = mutableListOf<String>()
        val enCola = mutableListOf<JsonObject>()
        coEvery { cola.enqueue(any(), capture(tipos2), capture(enCola), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns "i1"
        val root = java.nio.file.Files.createTempDirectory("ola5").toFile()
        try {
            val session = TableSession()
            val r = TableServiceRepository(api, PayloadCache(dao), cola, session, mockk(relaxed = true), TableRoundDraftStore(root), coloresDeMesa)
            r.refresh("v").getOrThrow()
            session.start(TableSession.Active(tableId = "f1", tableNumber = "Barra 1", areaName = null, orderId = "l-juan", orderNumber = "LOCAL-1",
                version = 1, totalCents = 0, mode = TableSession.Mode.ORDERING, isProvisional = true, esFicha = true, nombreDeCuenta = "Juan"))
            r.markTableOccupiedLocally("f1", 2, "v")
            session.clear() // ya no es la sesión activa: se elige desde el plano
            coEvery { cola.trabajoEnCamino("v", match { "l-juan" in it }) } returns true // su OPEN_TABLE sigue en la cola
            val unir = com.avoqado.pos.tables.data.EsperadoDeUnir(com.avoqado.pos.tables.data.EsperadoDeAnular("m1"),
                listOf(com.avoqado.pos.tables.data.OrigenEsperado("l-juan", "f1")))
            r.mergeOrders("v", "o-mesa", "l-juan", unir).getOrThrow()
            r.cancelOrder("v", "l-juan", "Error", com.avoqado.pos.tables.data.EsperadoDeAnular("f1")).getOrThrow()
            coVerify(exactly = 0) { api.mergeOrders(any(), any(), any()) }
            coVerify(exactly = 0) { api.cancelOrder(any(), any(), any()) }
            assertEquals(listOf("MERGE_ORDERS", "CANCEL_ORDER"), tipos2)
            val (merge, cancel) = enCola
            assertEquals("l-juan", merge["sourceLocalOrderId"]!!.jsonPrimitive.content)
            assertNull(merge["sourceOrderId"])
            assertEquals("o-mesa", merge["orderId"]!!.jsonPrimitive.content)
            assertEquals("l-juan", merge["esperado"]!!.jsonObject["origenes"]!!.jsonArray.single().jsonObject["orderId"]!!.jsonPrimitive.content)
            assertEquals("l-juan", cancel["localOrderId"]!!.jsonPrimitive.content)
            assertNull(cancel["orderId"])
        } finally { root.deleteRecursively() }
    }

    // MARK: - Ola 6 (Codex r10)

    @Test fun `r10-1 anular una provisional no libera su mesa por HTTP, ni desde la hoja ni en el lote`() = runTest {
        val local = OpenCheckSummary("l-ana", "LOCAL-1", name = "Ana", isProvisional = true)
        val foto = mesa.copy(id = "m3", number = "3", openOrders = listOf(local))
        mesas.value = listOf(foto)
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        coEvery { repo.clearTable(any(), any(), any()) } returns Result.success(Unit)
        val subject = vm()
        try {
            subject.anularCuenta(foto, "Error")
            advanceUntilIdle()
            subject.bulkAnular(listOf(foto), "Error") { _, _, _ -> }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 2) { repo.cancelOrder(venue, "l-ana", "Error", com.avoqado.pos.tables.data.EsperadoDeAnular("m3")) }
        coVerify(exactly = 0) { repo.clearTable(any(), any(), any()) }
    }

    @Test fun `r10-2 si el acuse llega mientras se revisa, anular y unir mandan el id del servidor al enviar`() = runTest {
        val api = mockk<ApiService>()
        val unidos = mutableListOf<com.avoqado.pos.tables.data.MergeOrdersRequest>()
        coEvery { api.mergeOrders("v", "o-1", capture(unidos)) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        coEvery { api.cancelOrder("v", "o-a", any()) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        val promovidas = mutableMapOf<String, String>()
        val drafts = mockk<TableRoundDraftStore>()
        every { drafts.loadResolved("v", any()) } answers { (promovidas[secondArg()] ?: secondArg<String>()) to TableRoundDraftStore.Snapshot() }
        val r = TableServiceRepository(api, PayloadCache(mockk(relaxed = true)), mockk(relaxed = true), TableSession(), mockk(relaxed = true), drafts, coloresDeMesa)
        val esperado = com.avoqado.pos.tables.data.EsperadoDeUnir(com.avoqado.pos.tables.data.EsperadoDeAnular("m1"),
            listOf(com.avoqado.pos.tables.data.OrigenEsperado("l-a", "m2")))
        promovidas["l-a"] = "o-a" // el acuse de su apertura llegó después de elegirla con su id local
        r.mergeOrders("v", "o-1", "l-a", esperado).getOrThrow()
        r.cancelOrder("v", "l-a", "Error").getOrThrow()
        assertEquals("o-a", unidos.single().sourceOrderId)
        assertEquals("o-a", unidos.single().esperado!!.origenes.single().orderId)
        assertEquals("m2", unidos.single().esperado!!.origenes.single().tableId)
        coVerify(exactly = 1) { api.cancelOrder("v", "o-a", any()) }
        coVerify(exactly = 0) { api.cancelOrder("v", "l-a", any()) }
    }

    // MARK: - Ola 7 (Codex r11): la cola decide, no el plano

    private class Envios(val repo: TableServiceRepository, val api: ApiService, val cola: SyncOutbox, val promovidas: MutableMap<String, String>,
        val enCola: MutableList<Pair<String, JsonObject>>)

    private fun envios(): Envios {
        val api = mockk<ApiService>()
        coEvery { api.mergeOrders(any(), any(), any()) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        coEvery { api.cancelOrder(any(), any(), any()) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        val promovidas = mutableMapOf<String, String>()
        val drafts = mockk<TableRoundDraftStore>()
        every { drafts.loadResolved("v", any()) } answers { (promovidas[secondArg()] ?: secondArg<String>()) to TableRoundDraftStore.Snapshot() }
        val cola = mockk<SyncOutbox>(relaxed = true)
        val enCola = mutableListOf<Pair<String, JsonObject>>()
        coEvery { cola.enqueue(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            enCola += secondArg<String>() to thirdArg<JsonObject>(); "i${enCola.size}"
        }
        val r = TableServiceRepository(api, PayloadCache(mockk(relaxed = true)), cola, TableSession(), mockk(relaxed = true), drafts, coloresDeMesa)
        return Envios(r, api, cola, promovidas, enCola)
    }

    private val unirAJuan = com.avoqado.pos.tables.data.EsperadoDeUnir(com.avoqado.pos.tables.data.EsperadoDeAnular("m1"),
        listOf(com.avoqado.pos.tables.data.OrigenEsperado("l-a", "f1")))

    @Test fun `r11-1 si el acuse llega entre mirar la cola y enviar, la union sale por la cola con el id local y nunca un ORDER_MOVED falso`() = runTest {
        val e = envios()
        // La apertura de l-a estaba pendiente al mirar la cola; su acuse llega justo después (ya liga l-a con o-a).
        coEvery { e.cola.trabajoEnCamino("v", match { "l-a" in it }) } answers { e.promovidas["l-a"] = "o-a"; true }
        e.repo.mergeOrders("v", "o-1", "l-a", unirAJuan).getOrThrow()
        coVerify(exactly = 0) { e.api.mergeOrders(any(), any(), any()) }
        val (tipo, p) = e.enCola.single()
        assertEquals("MERGE_ORDERS", tipo)
        assertEquals("l-a", p["sourceLocalOrderId"]!!.jsonPrimitive.content)
        assertNull(p["sourceOrderId"])
        assertEquals("o-1", p["orderId"]!!.jsonPrimitive.content)
        assertEquals("l-a", p["esperado"]!!.jsonObject["origenes"]!!.jsonArray.single().jsonObject["orderId"]!!.jsonPrimitive.content)
    }

    @Test fun `r11-2 un origen con una ronda aun en la cola se une por la cola detras de ella, aunque ya tenga id del servidor`() = runTest {
        val e = envios()
        e.promovidas["l-a"] = "o-a" // su apertura ya subió; su ronda todavía no
        coEvery { e.cola.trabajoEnCamino("v", match { "o-a" in it || "l-a" in it }) } returns true
        e.repo.mergeOrders("v", "o-1", "l-a", unirAJuan).getOrThrow() // elegido desde un plano atrasado (id local)
        e.repo.mergeOrders("v", "o-1", "o-a").getOrThrow() // elegido desde un plano al día (id del servidor)
        e.repo.cancelOrder("v", "l-a", "Error").getOrThrow()
        coVerify(exactly = 0) { e.api.mergeOrders(any(), any(), any()) }
        coVerify(exactly = 0) { e.api.cancelOrder(any(), any(), any()) }
        assertEquals(listOf("MERGE_ORDERS", "MERGE_ORDERS", "CANCEL_ORDER"), e.enCola.map { it.first })
        assertEquals("l-a", e.enCola[0].second["sourceLocalOrderId"]!!.jsonPrimitive.content)
        assertEquals("o-a", e.enCola[1].second["sourceOrderId"]!!.jsonPrimitive.content)
        assertEquals("l-a", e.enCola[2].second["localOrderId"]!!.jsonPrimitive.content)
        // Sin nada en camino: HTTP con el id del servidor.
        coEvery { e.cola.trabajoEnCamino("v", any()) } returns false
        e.repo.mergeOrders("v", "o-1", "l-a", unirAJuan).getOrThrow()
        coVerify(exactly = 1) { e.api.mergeOrders("v", "o-1", match { it.sourceOrderId == "o-a" && it.esperado!!.origenes.single().orderId == "o-a" }) }
    }

    // MARK: - Ola 8 (Codex r12)

    @Test fun `r12-1 anular nunca libera la mesa aparte y el plano la muestra libre tras el refresco`() = runTest {
        val foto = mesa.copy(id = "m3", number = "3", openOrders = listOf(OpenCheckSummary("o-ana", "ORD-1", name = "Ana")))
        mesas.value = listOf(foto)
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AHORA)
        // El SERVIDOR liberó la mesa dentro de la anulación: el refresco la trae libre.
        coEvery { repo.refresh(venue) } answers { mesas.value = listOf(foto.copy(openOrders = emptyList())); Result.success(mesas.value) }
        val subject = vm()
        try {
            subject.anularCuenta(foto, "Error")
            advanceUntilIdle()
            assertEquals("Cuenta cancelada — Mesa 3 liberada", subject.actionMessage.value)
        } finally { subject.viewModelScope.cancel() }
        coVerify(exactly = 0) { repo.clearTable(any(), any(), any()) }
        assertTrue(mesas.value.single().isAvailable)
    }

    @Test fun `r12-3 anular o unir encolados no se anuncian como hechos sino como se aplicara al sincronizar`() = runTest {
        val foto = mesa.copy(id = "m3", number = "3", openOrders = listOf(OpenCheckSummary("o-ana", "ORD-1", name = "Ana")))
        val destino = mesa.copy(openOrders = listOf(OpenCheckSummary("o-mesa", "ORD-9")))
        mesas.value = listOf(foto, destino)
        coEvery { repo.cancelOrder(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR)
        coEvery { repo.mergeOrders(any(), any(), any(), any()) } returns Result.success(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR)
        val subject = vm()
        var lote: Triple<Int, Int, String?>? = null
        var encoladas = -1
        var unidas: Triple<Int, Int, String?>? = null
        var uniones = -1
        try {
            subject.anularCuenta(foto, "Error")
            advanceUntilIdle()
            assertFalse(subject.actionState.value is TableActionState.Success)
            assertEquals(com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR, subject.actionMessage.value)
            assertTrue(subject.actionEsAviso.value)
            assertFalse(subject.actionIsError.value)
            subject.bulkAnular(listOf(foto), "Error", alEncolar = { encoladas = it }) { ok, fail, m -> lote = Triple(ok, fail, m) }
            advanceUntilIdle()
            subject.bulkUnir(destino, listOf(foto), alEncolar = { uniones = it }) { ok, fail, m -> unidas = Triple(ok, fail, m) }
            advanceUntilIdle()
        } finally { subject.viewModelScope.cancel() }
        assertEquals(1, encoladas); assertEquals(Triple(0, 0, null), lote)
        assertEquals(1, uniones); assertEquals(Triple(0, 0, null), unidas)
        assertEquals("1 se aplicará al sincronizar", com.avoqado.pos.tables.presentation.textoDeAnularLote(0, 1, 0))
        assertEquals("2 cuentas canceladas, 1 se aplicará al sincronizar, 1 falló", com.avoqado.pos.tables.presentation.textoDeAnularLote(2, 1, 1))
        assertEquals("1 cuenta cancelada, 2 se aplicarán al sincronizar, 2 fallaron", com.avoqado.pos.tables.presentation.textoDeAnularLote(1, 2, 2))
        assertEquals(com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR,
            com.avoqado.pos.tables.presentation.textoDeUnirLote("Mesa 7", 0, 1, 0, null))
        assertEquals("Cuentas unidas en Mesa 7", com.avoqado.pos.tables.presentation.textoDeUnirLote("Mesa 7", 2, 0, 0, null))
        assertEquals("1 cuenta unida en Mesa 7, 1 se aplicará al sincronizar", com.avoqado.pos.tables.presentation.textoDeUnirLote("Mesa 7", 1, 1, 0, null))
        assertEquals("2 cuentas unidas, 1 no: ya se cobró", com.avoqado.pos.tables.presentation.textoDeUnirLote("Mesa 7", 2, 0, 1, "ya se cobró"))
    }

    @Test fun `r12-3 el repositorio dice AHORA sólo con la respuesta del SERVIDOR y AL_SINCRONIZAR al encolar`() = runTest {
        val e = envios()
        coEvery { e.cola.trabajoEnCamino("v", any()) } returns false
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AHORA, e.repo.cancelOrder("v", "o-a", "Error").getOrThrow())
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AHORA, e.repo.mergeOrders("v", "o-1", "o-a").getOrThrow())
        coEvery { e.cola.trabajoEnCamino("v", any()) } returns true
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR, e.repo.cancelOrder("v", "o-a", "Error").getOrThrow())
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR, e.repo.mergeOrders("v", "o-1", "o-a").getOrThrow())
        coEvery { e.cola.trabajoEnCamino("v", any()) } returns false
        coEvery { e.api.cancelOrder(any(), any(), any()) } throws java.net.ConnectException("sin red")
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR, e.repo.cancelOrder("v", "o-a", "Error").getOrThrow())
    }

    /** D19 (hz:0c7658c1:D19): «Mover» dice AHORA sólo con la respuesta del SERVIDOR; sin red se encola y dice AL_SINCRONIZAR. */
    @Test fun `D19 mover dice AHORA con respuesta del SERVIDOR y AL_SINCRONIZAR sin red`() = runTest {
        val e = envios()
        coEvery { e.api.moveOrder(any(), any(), any()) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AHORA, e.repo.moveOrder("v", "o-a", "m2").getOrThrow())
        assertTrue(e.enCola.isEmpty())
        coEvery { e.api.moveOrder(any(), any(), any()) } throws java.net.ConnectException("sin red")
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR, e.repo.moveOrder("v", "o-a", "m2").getOrThrow())
        assertEquals("MOVE_ORDER", e.enCola.single().first)
        // Un rechazo del SERVIDOR no se encola ni se anuncia: sigue siendo fallo.
        coEvery { e.api.moveOrder(any(), any(), any()) } throws retrofit2.HttpException(
            retrofit2.Response.error<Any>(409, "{}".toResponseBody(null)))
        assertTrue(e.repo.moveOrder("v", "o-a", "m2").isFailure)
        assertEquals(1, e.enCola.size)
    }

    /** D24 (hz:0c7658c1:D24): «Asignar» dice AHORA sólo con la respuesta del SERVIDOR; sin red se encola y dice AL_SINCRONIZAR. */
    @Test fun `D24 asignar dice AHORA con respuesta del SERVIDOR y AL_SINCRONIZAR sin red`() = runTest {
        val e = envios()
        coEvery { e.api.assignOrder(any(), any(), any()) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AHORA, e.repo.assignOrder("v", "o-a", "staff-2").getOrThrow())
        assertTrue(e.enCola.isEmpty())
        coEvery { e.api.assignOrder(any(), any(), any()) } throws java.net.ConnectException("sin red")
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR, e.repo.assignOrder("v", "o-a", "staff-2").getOrThrow())
        assertEquals("ASSIGN_ORDER", e.enCola.single().first)
        // Un rechazo del SERVIDOR no se encola ni se anuncia: sigue siendo fallo.
        coEvery { e.api.assignOrder(any(), any(), any()) } throws retrofit2.HttpException(
            retrofit2.Response.error<Any>(409, "{}".toResponseBody(null)))
        assertTrue(e.repo.assignOrder("v", "o-a", "staff-2").isFailure)
        assertEquals(1, e.enCola.size)
    }

    /** hz:95925cb6:D2: «Cortesía en la cuenta» dice AHORA sólo con la respuesta del SERVIDOR; sin red se encola y dice AL_SINCRONIZAR. */
    @Test fun `D2 la cortesia dice AHORA con respuesta del SERVIDOR y AL_SINCRONIZAR sin red`() = runTest {
        val e = envios()
        coEvery { e.api.compWholeOrder(any(), any(), any()) } returns com.avoqado.pos.tables.data.SimpleSuccessResponse()
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AHORA, e.repo.compWholeOrder("v", "o-a", "Cumpleaños").getOrThrow())
        assertTrue(e.enCola.isEmpty())
        coEvery { e.api.compWholeOrder(any(), any(), any()) } throws java.net.ConnectException("sin red")
        assertEquals(com.avoqado.pos.tables.data.Aplicado.AL_SINCRONIZAR, e.repo.compWholeOrder("v", "o-a", "Cumpleaños").getOrThrow())
        assertEquals("COMP_ORDER", e.enCola.single().first)
        // Un rechazo del SERVIDOR no se encola ni se anuncia: sigue siendo fallo.
        coEvery { e.api.compWholeOrder(any(), any(), any()) } throws retrofit2.HttpException(
            retrofit2.Response.error<Any>(409, "{}".toResponseBody(null)))
        assertTrue(e.repo.compWholeOrder("v", "o-a", "Cumpleaños").isFailure)
        assertEquals(1, e.enCola.size)
    }

    @Test fun `D24 el texto de asignar en lote no cuenta lo encolado como asignado`() {
        val t = { n: String, ok: Int, enCola: Int, fail: Int -> com.avoqado.pos.tables.presentation.textoDeAsignarLote(n, ok, enCola, fail) }
        assertEquals("1 se aplicará al sincronizar", t("Ana", 0, 1, 0))
        assertEquals("2 cuentas asignadas a Ana, 1 se aplicará al sincronizar, 1 falló", t("Ana", 2, 1, 1))
        assertEquals("1 cuenta asignada a Ana", t("Ana", 1, 0, 0))
        assertEquals("0 cuentas asignadas a Ana, 1 falló", t("Ana", 0, 0, 1))
    }

    // MARK: - Ola 9 (Codex r13)

    private fun avisa(texto: String, tipo: AvisosDeMesa.Tipo = AvisosDeMesa.Tipo.NEUTRAL) = sesion.avisos.dejar(AvisosDeMesa.Aviso(texto, tipo))

    /** D20 (hz:0c7658c1:D20): la mesa que salió del plano porque el SERVIDOR rechazó su apertura sin red se avisa en rojo, una vez. */
    @Test fun `D20 el plano avisa en rojo una vez la apertura rechazada`() = runTest {
        val aviso = com.avoqado.pos.tables.domain.avisoDeAperturasRechazadas(listOf("«Mesa 5»"))
        every { repo.tomarAvisoDeAperturasRechazadas(any()) } returnsMany listOf(aviso, null)
        val subject = vm()
        try {
            subject.startPolling()
            assertEquals("No se pudo abrir «Mesa 5»", subject.actionMessage.value)
            assertTrue(subject.actionIsError.value)
            assertEquals(aviso!!.second, subject.actionHint.value)
        } finally { subject.viewModelScope.cancel() }
    }

    /** hz:14c40593:D4 (A10): la CAJERA ya está en el plano cuando sube su efectivo; antes el aviso esperaba a que saliera y volviera a entrar. */
    @Test fun `el aviso que llega con el plano a la vista se dice ahi mismo`() = runTest {
        val texto = "El cobro quedó en la cuenta #1001. Ábrela desde el plano."
        val subject = vm()
        try {
            subject.startPolling()
            runCurrent()
            assertNull(subject.actionMessage.value)
            avisa(texto)
            runCurrent()
            assertEquals(texto, subject.actionMessage.value)
            assertTrue(subject.actionEsAviso.value)
        } finally { subject.viewModelScope.cancel() }
    }

    /** hz:dcc82294:D6 (visto en la tablet): el «no» del SERVIDOR salía con el icono de «sin conexión». */
    @Test fun `lo que el SERVIDOR no acepto con la mesa cerrada sale en rojo, con lo demas debajo`() = runTest {
        val no = "Mesa 5: No se pudo mover la cuenta: La cuenta ya está cerrada"
        avisa("Mesa 7: Se aplicará al sincronizar"); avisa(no, AvisosDeMesa.Tipo.RECHAZO)
        val subject = vm()
        try {
            subject.startPolling()
            runCurrent()
            assertEquals("$no\nMesa 7: Se aplicará al sincronizar", subject.actionMessage.value)
            assertTrue(subject.actionIsError.value)
            assertFalse(subject.actionEsAviso.value)
        } finally { subject.viewModelScope.cancel() }
    }

    /** hz:dcc82294:D6 (auditoría r1 #6 y r5 #8): el de la apertura rechazada pisaba a los otros dos. Va solo, con su «qué hacer»; los otros, después. */
    @Test fun `la apertura rechazada se lee sola y lo demás, junto, en cuanto se quita`() = runTest {
        val apertura = com.avoqado.pos.tables.domain.avisoDeAperturasRechazadas(listOf("«Mesa 5»"))!!
        every { repo.tomarAvisoDeAperturasRechazadas(any()) } returnsMany listOf(apertura, null)
        avisa("Mesa 9: Se aplicará al sincronizar"); avisa("Mesa 7: No se pudo mover la cuenta", AvisosDeMesa.Tipo.RECHAZO)
        val subject = vm()
        try {
            subject.startPolling()
            assertEquals(apertura.first, subject.actionMessage.value)
            assertEquals(apertura.second, subject.actionHint.value)
            subject.consumeActionMessage()
            assertEquals("Mesa 7: No se pudo mover la cuenta\nMesa 9: Se aplicará al sincronizar", subject.actionMessage.value)
            assertTrue(subject.actionIsError.value)
            assertNull(subject.actionHint.value)
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `r13-3 el aviso de una anulacion encolada desde la cuenta se ve en el plano al regresar`() = runTest {
        // El repositorio lo deja en la sesión, y ahí se queda hasta que se quita del plano.
        val r = TableServiceRepository(mockk(relaxed = true), PayloadCache(mockk(relaxed = true)), mockk(relaxed = true), sesion,
            mockk(relaxed = true), mockk(relaxed = true), coloresDeMesa)
        every { coloresDeMesa.venueId } returns venue // hz:dcc82294:D6: el aviso es de su sucursal
        r.avisarAlPlano(com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR)
        val subject = vm()
        try {
            subject.startPolling()
            assertEquals(com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR, subject.actionMessage.value)
            assertTrue(subject.actionEsAviso.value)
            assertFalse(subject.actionIsError.value)
            subject.consumeActionMessage()
            assertNull("una sola vez", subject.actionMessage.value)
            assertTrue(sesion.avisos.lista.value.isEmpty())
        } finally { subject.viewModelScope.cancel() }
    }

    @Test fun `r13-4 cocina usa el nombre del SERVIDOR sólo para una ficha y la regla del POS para una mesa`() {
        fun tipo(etiqueta: String?, mesa: String?, orderType: String = "DINE_IN") =
            com.avoqado.pos.kds.data.tipoDeLaComanda(etiqueta, mesa, orderType)
        assertEquals("Mesa 3", tipo(null, "mesa-3"))
        assertEquals("Mesa 2", tipo(null, "Table 2"))
        assertEquals("Mesa 3", tipo("mesa-3", "mesa-3")) // un SERVIDOR que manda el número crudo como etiqueta
        assertEquals("Mesa 7", tipo(null, "Mesa 7"))
        assertEquals("Bar 1", tipo(null, "Bar 1"))
        assertEquals("Juan", tipo("Juan", "Barra 1"))
        assertEquals("Barra 1", tipo("Barra 1", "Barra 1"))
        assertEquals("Para llevar", tipo(null, null, "TAKEOUT"))
        assertEquals("En el local", tipo(null, null))
    }
}
