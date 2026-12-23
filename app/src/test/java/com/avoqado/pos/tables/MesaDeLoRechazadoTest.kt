package com.avoqado.pos.tables

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.tables.data.*
import io.mockk.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * hz:c17d3715:D1: el GERENTE abre «Operaciones por revisar» y leía «Aplicar descuento · 22 dic, 17:41 · Los productos de la cortesía ya no
 * están en la cuenta», sin saber de qué mesa. Ahora la operación dice la mesa o el nombre de su cuenta, también si otra caja ya la cobró.
 */
class MesaDeLoRechazadoTest {
    @get:Rule val main = MainDispatcherRule()
    private val venue = "venue-d1"
    private val cuenta = OpenCheckSummary(id = "real-5", orderNumber = "A-1", total = 30.0)
    private val mesa = DiningTable(id = "t5", number = "5", shape = "ROUND", positionX = 0.5f, positionY = 0.5f)
    private val ficha = DiningTable(id = "b1", number = "Barra 1", isTabSlot = true,
        openOrders = listOf(OpenCheckSummary(id = "real-juan", orderNumber = "A-2", total = 10.0, name = "Juan")))

    private inner class Mundo(val drafts: TableRoundDraftStore) {
        val filas = mutableMapOf<String, CachedPayloadEntity>()
        /** Las cuentas que alguna operación sin resolver nombra. */
        val conTrabajo = mutableSetOf<String>()
        val dao = mockk<CachedPayloadDao>()
        val api = mockk<ApiService>()
        val outbox = mockk<SyncOutbox>()
        var repo = nuevo()

        /** Una app recién abierta: sólo conserva lo guardado en disco. */
        fun nuevo() = TableServiceRepository(api, PayloadCache(dao), outbox, TableSession(), mockk(relaxed = true), drafts, coloresDeMesaEnMemoria())

        init {
            coEvery { dao.get(any()) } answers { filas[firstArg()] }
            coEvery { dao.upsert(any()) } answers { val row = firstArg<CachedPayloadEntity>(); filas[row.cacheKey] = row }
            coEvery { outbox.conAlgoSinResolver(venue, any()) } answers { secondArg<Set<String>>() intersect conTrabajo }
            coEvery { outbox.aperturasPendientes(venue) } returns emptyList()
            coEvery { outbox.aperturasConNombreConfirmadas(venue, any()) } returns emptyList()
        }

        suspend fun plano(vararg mesas: DiningTable) {
            coEvery { api.getTables(venue) } returns TablesResponse(data = mesas.toList())
            repo.refresh(venue).getOrThrow()
        }

        suspend fun nombre(payload: String) = repo.nombresDeOperaciones(venue, mapOf("op" to payload))["op"]
    }

    private fun prueba(block: suspend TestScope.(Mundo) -> Unit) = runTest {
        val root = java.nio.file.Files.createTempDirectory("d1-mesa-de-lo-rechazado").toFile()
        try { block(this, Mundo(TableRoundDraftStore(root))) } finally { root.deleteRecursively() }
    }

    private val conCuenta = mesa.copy(status = "OCCUPIED", openOrders = listOf(cuenta))

    @Test fun `la cuenta sigue abierta - dice su mesa, y una ficha de barra el nombre de la cuenta`() = prueba { m ->
        m.plano(conCuenta, ficha)
        assertEquals("Mesa 5", m.nombre("""{"orderId":"real-5","discountId":"d1"}"""))
        assertEquals("Juan", m.nombre("""{"orderId":"real-juan","discountId":"d1"}"""))
    }

    @Test fun `la cuenta se abrio sin red - su id local ya ligado tambien dice la mesa`() = prueba { m ->
        m.drafts.promote(venue, "local-5", "real-5")
        m.plano(conCuenta)
        assertEquals("Mesa 5", m.nombre("""{"localOrderId":"local-5","discountId":"d1"}"""))
    }

    @Test fun `otra caja ya cobro la cuenta - conserva su mesa aunque se cierre la app`() = prueba { m ->
        m.plano(conCuenta)
        m.conTrabajo += "real-5"
        m.plano(mesa) // ya no está en el plano
        m.repo = m.nuevo()
        assertEquals("Mesa 5", m.nombre("""{"orderId":"real-5","discountId":"d1"}"""))

        m.conTrabajo.clear() // el gerente ya la resolvió
        m.plano(ficha)
        m.plano(mesa) // sale Juan, sin nada en la cola
        assertFalse("Lo resuelto no se queda guardado", m.filas.values.any { "real-5" in it.json || "real-juan" in it.json })
    }

    @Test fun `una cuenta cerrada sin nada en la cola no guarda nada`() = prueba { m ->
        m.plano(conCuenta)
        m.plano(mesa)
        assertNull(m.nombre("""{"orderId":"real-5"}"""))
        assertEquals(setOf("tables:$venue"), m.filas.keys)
    }

    @Test fun `sin cuenta conocida - la mesa del plano, y al unir las dos cuentas`() = prueba { m ->
        m.plano(conCuenta, ficha)
        assertEquals("Mesa 5", m.nombre("""{"tableId":"t5","localOrderId":"nunca-subio"}"""))
        assertEquals("Mesa 5 y Juan", m.nombre("""{"orderId":"real-5","sourceOrderId":"real-juan"}"""))
        assertNull("De una venta sin mesa no se inventa", m.nombre("""{"orderId":"otra"}"""))
        assertNull("Ilegible: sale como antes", m.nombre("no es json"))
    }

    /** Auditoría r1 #1: con su id local guardado como «Mesa 5», decía la mesa vieja y el gerente podía tocar la cuenta de otro cliente. */
    @Test fun `la cuenta se abrio sin red y luego se movio - dice la mesa donde esta hoy`() = prueba { m ->
        val local = mesa.copy(status = "OCCUPIED", openOrders = listOf(cuenta.copy(id = "local-5")))
        val siete = DiningTable(id = "t7", number = "7")
        m.conTrabajo += setOf("local-5", "real-5")
        m.plano(local, siete)
        m.drafts.promote(venue, "local-5", "real-5")
        m.plano(conCuenta, siete)
        m.plano(mesa, siete.copy(openOrders = listOf(cuenta)))
        val descuento = """{"localOrderId":"local-5","discountId":"d1"}"""
        assertEquals("Mesa 7", m.nombre(descuento))
        m.plano(mesa, siete) // y ya cobrada, la última donde estuvo
        assertEquals("Mesa 7", m.nombre(descuento))
        assertEquals("Mesa 7", m.nombre("""{"orderId":"real-5"}"""))
    }

    /** Auditoría r2 #1 y r3 #1: unida a otra, o con su apertura rechazada, sigue diciendo dónde se hizo; nada dice de cómo está la cuenta. */
    @Test fun `la cuenta se unio a otra o nunca se abrio - dice la mesa donde se hizo`() = prueba { m ->
        val destino = DiningTable(id = "t7", number = "7", openOrders = listOf(cuenta.copy(id = "real-7")))
        m.conTrabajo += "real-5"
        m.plano(conCuenta, destino)
        m.plano(mesa.copy(openOrders = listOf(cuenta.copy(id = "otro-cliente"))), destino)
        assertEquals("Mesa 5", m.nombre("""{"orderId":"real-5"}"""))
        assertEquals("Mesa 5", m.nombre("""{"orderId":"otro-cliente"}"""))

        m.conTrabajo += "local-8" // el SERVIDOR rechazó su apertura: sale del plano sin haber tenido cuenta
        m.plano(DiningTable(id = "t8", number = "8", openOrders = listOf(cuenta.copy(id = "local-8"))))
        m.plano(DiningTable(id = "t8", number = "8"))
        assertEquals("Mesa 8", m.nombre("""{"localOrderId":"local-8"}"""))
    }

    @Test fun `si la cola no se puede leer o el nombre no se puede guardar, el plano se actualiza igual`() = prueba { m ->
        m.conTrabajo += "real-5"
        m.plano(conCuenta)
        coEvery { m.dao.upsert(match { !it.cacheKey.startsWith("tables:") }) } throws java.io.IOException("disco lleno")
        m.plano(mesa)
        assertTrue(m.repo.tables.value.single().openOrders.isEmpty())

        m.plano(conCuenta)
        coEvery { m.outbox.conAlgoSinResolver(venue, any()) } throws IllegalStateException("base ocupada")
        m.plano(mesa)
        assertTrue(m.repo.tables.value.single().openOrders.isEmpty())
    }
}
