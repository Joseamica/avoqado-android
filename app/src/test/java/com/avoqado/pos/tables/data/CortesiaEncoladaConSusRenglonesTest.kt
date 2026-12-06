package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:a3cf9914:D15: una cortesía del catálogo dada SIN red en Mesas viaja con los renglones que el mesero veía (`baseItemIds`):
 * si otra caja agrega productos antes de que vuelva la red, el SERVIDOR regala sólo esos y no lo que haya al llegar.
 * - Sin red: el intent lleva `baseItemIds` (id del SERVIDOR o el `externalId` de lo enviado sin red), sin repetidos ni vacíos.
 * - Sin renglones en pantalla: viaja la lista vacía (el SERVIDOR no regala lo que la caja no veía). Más de 500: no viaja.
 * - En línea: el POST no cambia (el SERVIDOR fija los renglones al aplicarla) y no se encola nada.
 */
class CortesiaEncoladaConSusRenglonesTest {
    private val coloresDeMesa = coloresDeMesaEnMemoria()
    private val venue = "venue-d15"

    private class Mundo(val repo: TableServiceRepository, val api: ApiService, val encolados: MutableList<Pair<String, JsonObject>>)

    private fun mundo(): Mundo {
        val api = mockk<ApiService>()
        val encolados = mutableListOf<Pair<String, JsonObject>>()
        val outbox = mockk<SyncOutbox>()
        coEvery { outbox.enqueue(venue, any(), any(), any()) } answers {
            encolados += secondArg<String>() to thirdArg<JsonObject>()
            "intent-${encolados.size}"
        }
        val repo = TableServiceRepository(
            api, PayloadCache(mockk<CachedPayloadDao>(relaxed = true)), outbox, TableSession(), mockk(relaxed = true), mockk(relaxed = true), coloresDeMesa,
        )
        return Mundo(repo, api, encolados)
    }

    @Test fun `P1 sin red - el intent lleva los renglones que veia el mesero`() = runTest {
        val m = mundo()
        coEvery { m.api.applyOrderDiscount(any(), any(), any()) } throws java.net.ConnectException("sin red")
        val vistos = listOf("renglon-a", "sync:intent-7:0", "renglon-a", "", "renglon-b")

        val r = m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1", baseItemIds = vistos)

        assertTrue(r.isSuccess)
        val (tipo, payload) = m.encolados.single()
        assertEquals("APPLY_DISCOUNT", tipo)
        assertEquals("cortesia-1", payload["discountId"]!!.jsonPrimitive.content)
        assertEquals(listOf("renglon-a", "sync:intent-7:0", "renglon-b"), payload["baseItemIds"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun `P1 sin red con la cuenta vacia en pantalla - viaja la lista vacia y no se regala lo que no se veia`() = runTest {
        val m = mundo()
        coEvery { m.api.applyOrderDiscount(any(), any(), any()) } throws java.net.ConnectException("sin red")

        m.repo.applyOrderDiscount(venue, "orden-1", "d-10")

        val (_, payload) = m.encolados.single()
        assertEquals(emptyList<String>(), payload["baseItemIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("d-10", payload["discountId"]!!.jsonPrimitive.content)
    }

    @Test fun `P2 mas de 500 renglones - no viaja la lista (el SERVIDOR la rechazaria) y queda como antes`() = runTest {
        val m = mundo()
        coEvery { m.api.applyOrderDiscount(any(), any(), any()) } throws java.net.ConnectException("sin red")

        m.repo.applyOrderDiscount(venue, "orden-1", "d-10", baseItemIds = List(501) { "r-$it" })

        assertNull(m.encolados.single().second["baseItemIds"])
    }

    @Test fun `regresion - en linea el POST no cambia y no se encola nada`() = runTest {
        val m = mundo()
        val cuerpo = slot<ApplyOrderDiscountRequest>()
        coEvery { m.api.applyOrderDiscount(venue, "orden-1", capture(cuerpo)) } returns SimpleSuccessResponse(success = true)

        val r = m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1", baseItemIds = listOf("renglon-a"))

        assertTrue(r.isSuccess)
        assertEquals(ApplyOrderDiscountRequest("cortesia-1", reason = null, reasonComment = null), cuerpo.captured)
        assertTrue(m.encolados.isEmpty())
    }
}
