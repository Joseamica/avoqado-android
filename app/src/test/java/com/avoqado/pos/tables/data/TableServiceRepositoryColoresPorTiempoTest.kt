package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.network.ApiService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException
import java.time.Instant

/** Colores de mesa por tiempo: el ajuste de la sucursal se guarda junto a la versión de mesas (plan 2026-12-03, Task 3). */
class TableServiceRepositoryColoresPorTiempoTest {

    private val raiz = java.nio.file.Files.createTempDirectory("colores-mesa").toFile()
    @After fun limpiar() { raiz.deleteRecursively() }

    // Disco del aparato: el plano (PayloadCache) y el ajuste (SecureStorage), compartidos entre arranques en frío.
    private val filas = mutableMapOf<String, CachedPayloadEntity>()
    private var planoFalla = false
    private val dao = mockk<CachedPayloadDao>().also { d ->
        coEvery { d.get(any()) } answers { filas[firstArg()] }
        coEvery { d.upsert(any()) } answers {
            if (planoFalla) throw IOException("disco lleno")
            val fila = firstArg<CachedPayloadEntity>(); filas[fila.cacheKey] = fila
        }
    }
    private val ajustes = mutableMapOf<String, String>()
    private var ajusteFalla = false
    private val almacen = mockk<SecureStorage>(relaxed = true).also { s ->
        every { s.coloresDeMesa(any()) } answers { ajustes[firstArg()] }
        every { s.guardarColoresDeMesa(any(), any()) } answers {
            if (ajusteFalla) throw IllegalStateException("No se pudo guardar")
            ajustes[firstArg()] = secondArg()
        }
    }

    private val api = mockk<ApiService>()
    private val session = TableSession()
    private fun repo() = TableServiceRepository(api, PayloadCache(dao), mockk(relaxed = true), session, mockk(relaxed = true),
        TableRoundDraftStore(raiz), almacen)

    private val mesa = DiningTable(id = "t1", number = "1")
    private val normal = TableTimeColors(enabled = true, orangeMinutes = 45, redMinutes = 90)
    private fun respuesta(version: String?, colores: TableTimeColors?) = TablesResponse(data = listOf(mesa),
        settings = TableServiceSettings(tableTimeColors = colores), tablesVersion = version, floorPlanVersion = version?.let { "p" })

    @Test
    fun `con version y sin colores se apaga y sin version se conserva`() = runTest {
        val r = repo()
        coEvery { api.getTables("v1") } returns respuesta("a", normal)
        r.refresh("v1")
        assertEquals(normal, r.tableTimeColors.value)

        coEvery { api.getTables("v1") } returns respuesta(null, null)
        r.refresh("v1")
        assertEquals("sin versión: no se sabe si el servidor es viejo, se conserva", normal, r.tableTimeColors.value)

        coEvery { api.getTables("v1") } returns respuesta("b", null)
        r.refresh("v1")
        assertNull("servidor nuevo sin ajuste: sin colores", r.tableTimeColors.value)
    }

    @Test
    fun `servidor viejo y sin version se apaga`() = runTest {
        val r = repo()
        coEvery { api.getTables("v1") } returns respuesta("a", normal)
        r.refresh("v1")
        r.servidorViejo = true
        coEvery { api.getTables("v1") } returns respuesta(null, null)
        r.refresh("v1")
        assertNull(r.tableTimeColors.value)
    }

    @Test
    fun `si no se puede guardar el ajuste la version queda desconocida y el sondeo vuelve a pedir las mesas`() = runTest {
        val r = repo()
        coEvery { api.getTables("v1") } returns respuesta("a", normal)
        r.refresh("v1")
        assertEquals("a", r.tablesVersion)

        ajusteFalla = true
        val otro = TableTimeColors(enabled = true, orangeMinutes = 30, redMinutes = 60)
        coEvery { api.getTables("v1") } returns respuesta("b", otro)
        r.refresh("v1")
        assertNull("en memoria: versión desconocida", r.tablesVersion)
        assertEquals(otro, r.tableTimeColors.value)

        // El sondeo con «Mesas» abierta: el servidor dice «b» y la versión es desconocida ⇒ vuelve a pedir /tables.
        val plano = mockk<FloorPlanRepository>(relaxed = true).also { every { it.floorPlanVersion } returns "p" }
        val poller = TablesVersionPoller(r, plano, object : FuenteDeVersiones {
            override suspend fun consultar(venueId: String) = ConsultaDeVersiones.Versiones("b", "p")
        })
        poller.consultar("v1")
        coVerify(exactly = 3) { api.getTables("v1") }

        // En disco quedó la versión anterior, junto con su ajuste anterior.
        ajusteFalla = false
        coEvery { api.getTables("v1") } throws IOException("sin red")
        val frio = repo()
        frio.hydrate("v1")
        assertEquals("a", frio.tablesVersion)
        assertEquals(normal, frio.tableTimeColors.value)
    }

    @Test
    fun `ajuste con otra version que el plano guardado deja la version desconocida al arrancar`() = runTest {
        val r = repo()
        coEvery { api.getTables("v1") } returns respuesta("a", normal)
        r.refresh("v1")
        // El ajuste de «b» se guardó y el plano no (el proceso murió o el disco falló entre las dos escrituras).
        planoFalla = true
        coEvery { api.getTables("v1") } returns respuesta("b", normal)
        r.refresh("v1")
        planoFalla = false

        val frio = repo()
        frio.hydrate("v1")
        assertEquals(1, frio.tables.value.size)
        assertNull(frio.tablesVersion)
        assertEquals(normal, frio.tableTimeColors.value)
    }

    @Test
    fun `abrir una mesa sin red no borra el ajuste y guarda la hora local de la apertura`() = runTest {
        val r = repo()
        coEvery { api.getTables("v1") } returns respuesta("a", normal)
        r.refresh("v1")
        session.start(TableSession.Active(tableId = "t1", tableNumber = "1", areaName = null, orderId = "local", orderNumber = "L-1",
            version = 1, totalCents = 0, mode = TableSession.Mode.ORDERING, isProvisional = true))
        val abiertaEn = Instant.parse("2026-12-03T20:00:00Z").toEpochMilli()
        r.markTableOccupiedLocally("t1", 2, "v1", abiertaEnMillis = abiertaEn)
        assertEquals("2026-12-03T20:00:00Z", r.tables.value.single().primaryCheck?.abiertaLocalEn)

        coEvery { api.getTables("v1") } throws IOException("sin red")
        val frio = repo()
        frio.hydrate("v1")
        assertEquals(normal, frio.tableTimeColors.value)
        assertEquals("a", frio.tablesVersion)
        assertEquals("2026-12-03T20:00:00Z", frio.tables.value.single().primaryCheck?.abiertaLocalEn)
    }

    @Test
    fun `cambiar de sucursal borra el ajuste antes de pintar la nueva`() = runTest {
        val r = repo()
        coEvery { api.getTables("A") } returns respuesta("a", normal)
        r.refresh("A")
        assertEquals(normal, r.tableTimeColors.value)
        coEvery { api.getTables("B") } throws IOException("sin red")
        r.refresh("B")
        assertNull(r.tableTimeColors.value)
    }
}
