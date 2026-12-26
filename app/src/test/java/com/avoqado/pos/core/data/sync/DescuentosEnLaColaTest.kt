package com.avoqado.pos.core.data.sync

import android.content.Context
import com.avoqado.pos.core.data.local.database.FilaSinResolver
import com.avoqado.pos.core.data.local.database.IntentSinResolver
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.tables.data.TableRoundDraftStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:a3cf9914:D15: qué descuentos de la lista tiene ESTA cuenta en la cola guardada (fila → descuento). */
class DescuentosEnLaColaTest {
    private val dao = mockk<SyncIntentDao>(relaxed = true)
    /** Los borradores de verdad, en disco: de ahí sale qué id local ya es cuál cuenta real. */
    private val context = mockk<Context>(relaxed = true).also {
        every { it.filesDir } returns java.nio.file.Files.createTempDirectory("descuentos-en-la-cola").toFile()
    }
    private fun outbox() = SyncOutbox(dao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        context, mockk(relaxed = true))
    private fun fila(id: String, estado: String, payload: String, tipo: String = "APPLY_DISCOUNT") = FilaSinResolver(id, tipo, estado, payload)
    private fun hay(vararg filas: FilaSinResolver) { coEvery { dao.filasSinResolver("v1") } returns filas.toList() }

    @Test fun `lo pendiente y lo retenido de esta cuenta - no lo rechazado, ni lo de otra, ni otra operacion`() = runTest {
        hay(
            fila("i1", "PENDING", """{"orderId":"o1","discountId":"casa","baseItemIds":["r1"]}"""),
            fila("i2", "HELD", """{"orderId":"o1","discountId":"d10"}"""),
            fila("i3", "REJECTED", """{"orderId":"o1","discountId":"rechazado"}"""),
            fila("i4", "PENDING", """{"orderId":"o2","discountId":"de-otra"}"""),
            fila("i5", "PENDING", """{"orderId":"o1","serviceChargeId":"sc"}""", tipo = "APPLY_SERVICE_CHARGE"),
        )
        assertEquals(mapOf("i1" to "casa", "i2" to "d10"), outbox().descuentosEnLaCola("v1", setOf("o1")))
    }

    @Test fun `el manual no cuenta (cada uno es otro) y una fila ilegible se salta`() = runTest {
        hay(
            fila("i1", "PENDING", """{"orderId":"o1","manual":{"type":"PERCENTAGE","value":10,"llave":"x"}}"""),
            fila("i2", "PENDING", "{roto"),
            fila("i3", "PENDING", """{"orderId":"o1","discountId":null}"""),
        )
        assertEquals(emptyMap<String, String>(), outbox().descuentosEnLaCola("v1", setOf("o1")))
    }

    @Test fun `mesa abierta sin internet - se reconoce por su id local y, ya sincronizada, por el real`() = runTest {
        hay(fila("i1", "PENDING", """{"localOrderId":"L-1","discountId":"casa"}"""))
        assertEquals(mapOf("i1" to "casa"), outbox().descuentosEnLaCola("v1", setOf("L-1")))
        assertEquals(emptyMap<String, String>(), outbox().descuentosEnLaCola("v1", setOf("o-real")))
        TableRoundDraftStore(context).promote("v1", "L-1", "o-real")
        assertEquals(mapOf("i1" to "casa"), outbox().descuentosEnLaCola("v1", setOf("o-real")))
        assertEquals(emptyMap<String, String>(), outbox().descuentosEnLaCola("v1", setOf("o-otra")))
    }

    /** hz:0dc01bdd:D1: el «Cumplimiento» que sigue por subir: gana el último; lo rechazado, lo de otra cuenta y otros detalles no cuentan. */
    @Test fun `D1 el tipo de orden por subir es el ultimo que se eligio en esta cuenta`() = runTest {
        fun detalle(id: String, seq: Long, payload: String, estado: String = "PENDING") = fila(id, estado, payload, tipo = "UPDATE_DETAILS").copy(seq = seq)
        hay(
            detalle("i3", 3, """{"orderId":"o1","orderType":"PICKUP"}"""), // la consulta no promete orden
            detalle("i1", 1, """{"orderId":"o1","orderType":"TAKEOUT"}"""),
            detalle("i4", 4, """{"orderId":"o1","name":"Ana"}"""),
            detalle("i5", 5, """{"orderId":"o1","orderType":"DELIVERY"}""", estado = "REJECTED"),
            detalle("i6", 6, """{"orderId":"o2","orderType":"DINE_IN"}"""),
            detalle("i7", 7, "{roto"),
        )
        assertEquals("PICKUP", outbox().tipoDeOrdenEnLaCola("v1", setOf("o1")))
        assertEquals(null, outbox().tipoDeOrdenEnLaCola("v1", setOf("o-otra")))
    }

    /** hz:c17d3715:D1 (auditoría r1 #2): cocina y «Liberar mesa» no pesan en el saldo, pero también salen en «Operaciones por revisar». */
    @Test fun `con algo sin resolver - tambien cocina y Liberar mesa, y la mesa abierta sin internet`() = runTest {
        TableRoundDraftStore(context).promote("v1", "L-3", "o3")
        coEvery { dao.sinResolver("v1") } returns listOf(
            IntentSinResolver("KDS_ITEM_PROGRESS", "REJECTED", """{"orderId":"o1"}"""),
            IntentSinResolver("CLEAR_TABLE", "REJECTED", """{"tableId":"t2","orderId":"o2"}"""),
            IntentSinResolver("APPLY_DISCOUNT", "PENDING", """{"localOrderId":"L-3","discountId":"casa"}"""),
        )
        assertEquals(setOf("o1", "o2", "o3"), outbox().conAlgoSinResolver("v1", setOf("o1", "o2", "o3", "o4")))
        coEvery { dao.sinResolver("v1") } returns emptyList()
        assertEquals(emptySet<String>(), outbox().conAlgoSinResolver("v1", setOf("o1")))
    }
}
