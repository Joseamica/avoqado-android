package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.payment.data.PaymentSyncService
import io.mockk.every
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:d4a69b04:D1: el efectivo guardado sin internet y la ronda de su MISMA mesa se esperaban uno al otro y no subía ninguno.
 *
 * **CAJERA** abre el cobro de la mesa 1 → se cae el WiFi → cobra $100 en efectivo: «Cobro guardado sin conexión» → el **MESERO** manda otra
 * ronda a esa mesa → vuelve el WiFi y el cobro esperaba a la ronda y la ronda al cobro. Cada mitad se probaba por separado; aquí corren las
 * dos colas de verdad sobre la misma base, contra un servidor que anota en qué orden le llega cada cosa.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CobroYRondaDeLaMismaMesaTest {
    private val venue = Q16PrecioCapturadoTest.VENUE

    private fun efectivo(en: Long, id: String = "cobro", mesa: String = "mesa-1") = PendingPaymentEntity(
        id, venue, "cajera", 10_000, 0, "CASH", "ORDER", orderId = mesa, capturedOrderRef = mesa, createdAt = en,
        q15CaptureJson = ConciliacionDelCobro.guardarCaptura(CapturaDelCobro(venue, id, mesa, 10_000, 0, method = "CASH")),
    )

    /** Lo que le llegó al SERVIDOR, en orden, tras volver el internet. */
    private suspend fun alVolverLaRed(preparar: Q16OutboxPrecioTest.Fixture.() -> Unit): List<String> = Q16OutboxPrecioTest.Fixture().use { f ->
        val llego = java.util.Collections.synchronizedList(mutableListOf<String>())
        val cobros = ServidorFalso().apply { listOf("mesa-1", "mesa-2").forEach { mercancia[it] = 10_000 } }
        f.disk.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val cuerpo = JSONObject(request.body.clone().readUtf8().ifBlank { "{}" })
                fun ok(datos: String) = MockResponse().setResponseCode(200).setBody(datos)
                return when {
                    request.path!!.endsWith("/sync/intents") -> cuerpo.getJSONArray("intents").let { mandados ->
                        val ids = (0 until mandados.length()).map { mandados.getJSONObject(it).getString("id") }
                        llego += ids
                        ok("""{"success":true,"data":[${ids.joinToString(",") { """{"id":"$it","status":"ACKED"}""" }}]}""")
                    }
                    cuerpo.has("intentIds") -> ok("""{"data":{"intents":[],"orders":[]}}""")
                    else -> {
                        if (request.path!!.endsWith("/pay")) llego += cuerpo.getString("idempotencyKey")
                        cobros.dispatch(request)
                    }
                }
            }
        }
        f.preparar()
        every { f.disk.network.isConnected } returns MutableStateFlow(true)
        val servicio = PaymentSyncService(f.disk.dao, f.disk.storage, f.disk.client, f.disk.network, f.disk.drawer, f.outbox, f.cobros)
        try {
            servicio.usarContextoDeSincronizacion(Dispatchers.Unconfined)
            servicio.start()
            servicio.esperarSincronizacionActualQ16()
        } finally { servicio.stop() }
        llego.toList()
    }

    private fun Q16OutboxPrecioTest.Fixture.ronda(id: String, seq: Int, en: Long, mesa: String = "mesa-1") = add(id, seq, ref = mesa, llave = "orderId", en = en)

    @Test fun `P1 el efectivo sin red sube y luego la ronda que se mando despues`() = runTest {
        assertEquals(listOf("cobro", "ronda"), alVolverLaRed { disk.insertCaptured(efectivo(en = 10)); ronda("ronda", 1, en = 20) })
    }

    @Test fun `P1 la ronda que se mando antes sube antes que el efectivo`() = runTest {
        assertEquals(listOf("ronda", "cobro"), alVolverLaRed { ronda("ronda", 1, en = 5); disk.insertCaptured(efectivo(en = 10)) })
    }

    @Test fun `P1 cada mesa sube en el orden en que paso`() = runTest {
        val llego = alVolverLaRed {
            ronda("antes", 1, en = 5)
            disk.insertCaptured(efectivo(en = 10))
            ronda("despues", 2, en = 20)
            ronda("otra-mesa", 3, en = 30, mesa = "mesa-2")
            disk.insertCaptured(efectivo(en = 40, id = "cobro-2", mesa = "mesa-2"))
            ronda("otra-despues", 4, en = 50, mesa = "mesa-2")
        }
        assertEquals(listOf("antes", "cobro", "despues", "otra-mesa", "cobro-2", "otra-despues"), llego)
    }

    /** El reloj del aparato se atrasa entre dos rondas: manda el lugar en la fila, así que la de atrás no detiene al cobro que la primera espera. */
    @Test fun `P1 con el reloj atrasado tampoco se esperan para siempre`() = runTest {
        assertEquals(listOf("cobro", "ronda", "reloj-atrasado"), alVolverLaRed {
            disk.insertCaptured(efectivo(en = 10))
            ronda("ronda", 1, en = 20)
            ronda("reloj-atrasado", 2, en = 5)
        })
        assertEquals(listOf("cobro-2", "cobro", "ronda", "reloj-atrasado"), alVolverLaRed {
            disk.insertCaptured(efectivo(en = 10, id = "cobro-2", mesa = "mesa-2"))
            disk.insertCaptured(efectivo(en = 15))
            ronda("ronda", 1, en = 20)
            ronda("reloj-atrasado", 2, en = 5, mesa = "mesa-2")
        })
    }

    /** Los aparatos que ya están así: la app nueva los suelta sin que nadie haga nada. */
    @Test fun `P1 lo que ya estaba atorado se suelta solo`() = runTest {
        assertEquals(listOf("cobro", "ronda"), alVolverLaRed { disk.insertCaptured(efectivo(en = 10)); ronda("ronda", 1, en = 20); hold("ronda") })
    }

    /** Un borrador de antes no sabe los otros folios de su mesa: ahí se mira toda la sucursal, y tampoco se pueden esperar uno al otro. */
    @Test fun `P1 sin el historial de la mesa tampoco se esperan uno al otro`() = runTest {
        assertEquals(listOf("antes", "cobro", "despues"), alVolverLaRed {
            historical("mesa-1")
            ronda("antes", 1, en = 5)
            disk.insertCaptured(efectivo(en = 10))
            ronda("despues", 2, en = 20)
        })
    }

    /** …y el cobro puede estar a nombre de otro folio de la misma mesa: la ronda de después lo espera aunque la de antes ya haya pasado. */
    @Test fun `P1 sin el historial cada ronda se decide por su hora`() = runTest {
        assertEquals(listOf("antes", "cobro", "despues"), alVolverLaRed {
            historical("folio-local")
            ronda("antes", 1, en = 5, mesa = "folio-local")
            disk.insertCaptured(efectivo(en = 10))
            ronda("despues", 2, en = 20, mesa = "folio-local")
        })
    }
}
