package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:a3cf9914:D15 y D23: una cortesía (o un descuento de la lista) dada SIN red en Mesas.
 * - Viaja con los renglones que el mesero veía (`baseItemIds`): si otra caja agrega productos antes de que vuelva la red, el SERVIDOR regala
 *   sólo esos. Id del SERVIDOR o el `externalId` de lo enviado sin red, sin repetidos ni vacíos; vacía también viaja; más de 500, no.
 * - Viaja con la MISMA llave que llevó su POST: si el POST sí entró y se perdió la respuesta, el reenvío no la da otra vez.
 * - Mientras espera en la cola, otro toque no manda ni encola otra.
 */
class CortesiaEncoladaConSusRenglonesTest {
    private val venue = "venue-d15"
    private val aparato = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"

    private class Mundo(val repo: TableServiceRepository, val api: ApiService, val outbox: SyncOutbox,
        val encolados: MutableList<Triple<String, JsonObject, String>>, val cuerpos: MutableList<ApplyOrderDiscountRequest>)

    /** La cola de verdad recuerda lo encolado: `descuentosEnLaCola` lo contesta como el disco. */
    private fun mundo(deviceId: String = aparato): Mundo {
        val api = mockk<ApiService>()
        val encolados = mutableListOf<Triple<String, JsonObject, String>>()
        val outbox = mockk<SyncOutbox>()
        every { outbox.deviceId } returns deviceId
        coEvery { outbox.descuentosEnLaCola(venue, any()) } answers {
            encolados.filter { it.second["orderId"]!!.jsonPrimitive.content in secondArg<Set<String>>() }
                .associate { it.third to it.second["discountId"]!!.jsonPrimitive.content }
        }
        coEvery { outbox.enqueue(venue, any(), any(), any()) } answers {
            encolados += Triple(secondArg(), thirdArg(), arg(3))
            arg(3)
        }
        val repo = TableServiceRepository(
            api, PayloadCache(mockk<CachedPayloadDao>(relaxed = true)), outbox, TableSession(), mockk(relaxed = true), mockk(relaxed = true),
            coloresDeMesaEnMemoria(),
        )
        return Mundo(repo, api, outbox, encolados, mutableListOf())
    }

    private fun Mundo.falla(e: Throwable) = coEvery { api.applyOrderDiscount(any(), any(), capture(cuerpos)) } throws e

    @Test fun `P1 sin red - el intent lleva los renglones que veia el mesero`() = runTest {
        val m = mundo(); m.falla(java.net.ConnectException("sin red"))

        val r = m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1", baseItemIds = listOf("renglon-a", "sync:intent-7:0", "renglon-a", "", "sync:intent-7:1:g:bebida"))

        assertEquals(Aplicado.AL_SINCRONIZAR, r.getOrThrow())
        val (tipo, payload) = m.encolados.single()
        assertEquals("APPLY_DISCOUNT", tipo)
        assertEquals("cortesia-1", payload["discountId"]!!.jsonPrimitive.content)
        assertEquals(listOf("renglon-a", "sync:intent-7:0", "sync:intent-7:1:g:bebida"), payload["baseItemIds"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun `P1 sin red con la cuenta vacia en pantalla - viaja la lista vacia y no se regala lo que no se veia`() = runTest {
        val m = mundo(); m.falla(java.net.ConnectException("sin red"))
        m.repo.applyOrderDiscount(venue, "orden-1", "d-10")
        assertEquals(emptyList<String>(), m.encolados.single().second["baseItemIds"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun `P2 el SERVIDOR acepta 500 renglones - con 501 no viaja la lista y queda como antes`() = runTest {
        val m = mundo(); m.falla(java.net.ConnectException("sin red"))
        m.repo.applyOrderDiscount(venue, "orden-1", "d-500", baseItemIds = List(500) { "r-$it" })
        m.repo.applyOrderDiscount(venue, "orden-1", "d-501", baseItemIds = List(501) { "r-$it" })
        assertEquals(500, m.encolados[0].second["baseItemIds"]!!.jsonArray.size)
        assertNull(m.encolados[1].second["baseItemIds"])
    }

    @Test fun `en linea el POST lleva la llave del toque, sin la lista, y no se encola nada`() = runTest {
        val m = mundo()
        coEvery { m.api.applyOrderDiscount(venue, "orden-1", capture(m.cuerpos)) } returns SimpleSuccessResponse(success = true)

        assertEquals(Aplicado.AHORA, m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1", baseItemIds = listOf("renglon-a")).getOrThrow())

        val llave = m.cuerpos.single().httpOperation!!
        assertEquals(1, llave.version); assertEquals(aparato, llave.deviceId)
        assertEquals(ApplyOrderDiscountRequest("cortesia-1", httpOperation = llave), m.cuerpos.single())
        assertTrue(m.encolados.isEmpty())
    }

    @Test fun `P1 respuesta perdida, 503 o 504 - la cola lleva el MISMO id que la llave del POST`() = runTest {
        for (e in listOf(java.net.SocketTimeoutException("sin respuesta"), http(503), http(504))) {
            val m = mundo(); m.falla(e)
            assertEquals(Aplicado.AL_SINCRONIZAR, m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1").getOrThrow())
            assertEquals(m.cuerpos.single().httpOperation!!.id, m.encolados.single().third)
        }
    }

    @Test fun `P1 otro toque mientras espera en la cola - no manda ni encola otra, y dice que se aplicara al sincronizar`() = runTest {
        val m = mundo(); m.falla(java.net.SocketTimeoutException("sin respuesta"))
        repeat(3) { assertEquals(Aplicado.AL_SINCRONIZAR, m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1").getOrThrow()) }
        assertEquals("un POST", 1, m.cuerpos.size)
        assertEquals("una fila", 1, m.encolados.size)
        // Otro descuento, u otra cuenta, sí salen: cada uno con su llave.
        m.repo.applyOrderDiscount(venue, "orden-1", "d-10")
        m.repo.applyOrderDiscount(venue, "orden-2", "cortesia-1")
        assertEquals(3, m.encolados.map { it.third }.toSet().size)
    }

    @Test fun `resuelto el primero, otro toque lleva otra llave`() = runTest {
        val m = mundo()
        coEvery { m.api.applyOrderDiscount(venue, "orden-1", capture(m.cuerpos)) } returns SimpleSuccessResponse(success = true)
        repeat(2) { m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1") }
        assertNotEquals(m.cuerpos[0].httpOperation!!.id, m.cuerpos[1].httpOperation!!.id)
    }

    @Test fun `si la cola no se puede leer no se manda nada - podria ser la segunda`() = runTest {
        val m = mundo()
        coEvery { m.outbox.descuentosEnLaCola(any(), any()) } throws java.io.IOException("disco")
        assertTrue(m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1").isFailure)
        coVerify(exactly = 0) { m.api.applyOrderDiscount(any(), any(), any()) }
        assertTrue(m.encolados.isEmpty())
    }

    @Test fun `un rechazo del SERVIDOR no se encola (400)`() = runTest {
        val m = mundo(); m.falla(http(400))
        assertTrue(m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1").isFailure)
        assertTrue(m.encolados.isEmpty())
    }

    @Test fun `aparato sin identidad UUID - el POST va sin llave (como hoy) y la cola sigue funcionando`() = runTest {
        val m = mundo(deviceId = "no-es-uuid"); m.falla(java.net.ConnectException("sin red"))
        assertTrue(m.repo.applyOrderDiscount(venue, "orden-1", "cortesia-1").isSuccess)
        assertNull(m.cuerpos.single().httpOperation)
        assertEquals(1, m.encolados.size)
        // El SERVIDOR rechaza `httpOperation: null`: sin llave, el campo no viaja.
        assertEquals("""{"discountId":"d","reason":null,"reasonComment":null}""",
            Json { encodeDefaults = true; explicitNulls = true }.encodeToString(ApplyOrderDiscountRequest.serializer(), ApplyOrderDiscountRequest("d")))
    }

    private fun http(codigo: Int) = retrofit2.HttpException(retrofit2.Response.error<Any>(codigo, "{}".toResponseBody()))
}
