package com.avoqado.pos.tables

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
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
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Cuenta con nombre (fichas de barra, 27-nov): una ficha es una mesa real sin lugar en el plano («Barra N»). La pantalla la saca del
 * plano y enseña una tarjeta por cada cuenta viva en «Sin mesa»; el nombre de la cuenta sale donde hoy sale «Mesa N».
 */
class FichasDeBarraTest {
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
                mockk<RoleManager>(relaxed = true), TableRoundDraftStore(root))
            repo.refresh("v").getOrThrow()
            session.start(TableSession.Active(tableId = "f1", tableNumber = "Barra 1", areaName = null, orderId = "local", orderNumber = "LOCAL",
                version = 1, totalCents = 0, mode = TableSession.Mode.ORDERING, isProvisional = true, esFicha = true, nombreDeCuenta = "Juan"))
            repo.markTableOccupiedLocally("f1", 2, "v")
            val check = repo.tables.value.single().openOrders.single()
            assertEquals("Juan", check.name)
            val tarjeta = FloorLayoutBuilder.build(repo.tables.value, null).cuentasSinMesa.single()
            assertEquals("Juan", tarjeta.first.etiqueta)
        } finally { root.deleteRecursively() }
    }
}
