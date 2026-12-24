package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import com.avoqado.pos.payment.data.PaymentSyncService
import io.mockk.coEvery
import io.mockk.every
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * hz:2218efb2:D3: el efectivo de una mesa abierta sin internet que se guardó con el id de este aparato.
 *
 * **MESERO** abre la mesa sin WiFi y toca «Pagar» → vuelve la red unos segundos y la cuenta sube → se va otra vez → la **CAJERA** cobra. Las
 * versiones publicadas guardaban ese cobro con el id de aquí: no subía nunca y la mesa se cobraba otra vez. Corren las dos colas de verdad
 * sobre la misma base; el acuse de la apertura está en disco, como lo deja la app.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EfectivoDeMesaSinRedTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val tope: org.junit.rules.Timeout = org.junit.rules.Timeout.builder()
        .withTimeout(90, java.util.concurrent.TimeUnit.SECONDS).withLookingForStuckThread(true).build()

    private val venue = Q16PrecioCapturadoTest.VENUE
    private val deAqui = "mesa-local"
    private val delServidor = "orden-R"

    /** Como la dejó la versión publicada: el id de aquí en la fila y en la captura, sin pedido. */
    private fun efectivo(id: String = "cobro", estado: String = "PENDING", motivo: String? = ConciliacionDelCobro.PRICE_PROOF_PENDING,
        en: Long = 10, importe: Int = 10_000, propina: Int = 500, pedido: String? = null, cuenta: String = deAqui) = PendingPaymentEntity(
        id, venue, "cajera-A", importe, propina, "CASH", "ORDER", orderId = cuenta, capturedOrderRef = cuenta, createdAt = en, syncStatus = estado,
        q15Reason = motivo, cashTenderedCents = 20_000, changeCents = 9_500, cashDrawerSessionId = "caja-A", orderRequestJson = pedido,
        q15CaptureJson = ConciliacionDelCobro.guardarCaptura(CapturaDelCobro(venue, id, cuenta, importe, propina, method = "CASH",
            cashTenderedCents = 20_000, changeCents = 9_500, orderRequestJson = pedido, daPorCobradaAlAbandonar = true)),
    )

    /** El SERVIDOR: sólo conoce la cuenta por SU id (con el de aquí, 404) y anota en qué orden le llega cada cosa. */
    private class Servidor(private val cuenta: String, total: Int) : Dispatcher() {
        val cobros = ServidorFalso().apply { mercancia[cuenta] = total }
        val llego: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf<String>())
        var contestaAlCobro: MockResponse? = null
        override fun dispatch(request: RecordedRequest): MockResponse {
            val cuerpo = JSONObject(request.body.clone().readUtf8().ifBlank { "{}" })
            return when {
                // La cola de Mesas pregunta por una ronda que esperaba al cobro: el SERVIDOR no la tiene.
                cuerpo.has("intentIds") -> MockResponse().setResponseCode(200).setBody("""{"data":{"intents":[],"orders":[]}}""")
                request.path!!.endsWith("/sync/intents") -> cuerpo.getJSONArray("intents").let { mandados ->
                    val ids = (0 until mandados.length()).map { mandados.getJSONObject(it).getString("id") }
                    llego += ids
                    MockResponse().setResponseCode(200)
                        .setBody("""{"success":true,"data":[${ids.joinToString(",") { """{"id":"$it","status":"ACKED"}""" }}]}""")
                }
                request.path!!.endsWith("/pay") -> {
                    llego += cuerpo.getString("idempotencyKey")
                    if (!request.path!!.endsWith("/orders/$cuenta/pay")) return deLaApi(404, """{"message":"Order not found"}""")
                    contestaAlCobro ?: cobros.dispatch(request)
                }
                else -> cobros.dispatch(request)
            }
        }
        companion object {
            fun deLaApi(codigo: Int, cuerpo: String): MockResponse = MockResponse().setResponseCode(codigo)
                .setHeader("Content-Type", "application/json").setHeader("X-Correlation-ID", "c0rr3l4c10n").setBody(cuerpo)
        }
    }

    private fun con(subioLaMesa: Boolean = true, total: Int = 10_000, prueba: suspend Q16OutboxPrecioTest.Fixture.(Servidor) -> Unit) = runTest {
        Q16OutboxPrecioTest.Fixture().use { f ->
            val servidor = Servidor(delServidor, total)
            f.disk.server.dispatcher = servidor
            f.disk.realWriters()
            every { f.disk.network.isConnected } returns MutableStateFlow(true)
            if (subioLaMesa) f.drafts.promote(venue, deAqui, delServidor)
            f.prueba(servidor)
        }
    }

    /** La app abierta: un servicio nuevo sobre el disco, y lo que hace al arrancar. [veces] = cuántas pasadas. */
    private suspend fun Q16OutboxPrecioTest.Fixture.abrirLaApp(veces: Int = 1, usar: suspend (PaymentSyncService) -> Unit = {}) {
        val cobros = CashPaymentRepository(disk.storage, disk.dao)
        val servicio = PaymentSyncService(disk.dao, disk.storage, disk.client, disk.network, disk.drawer, outbox, cobros)
        try {
            servicio.usarContextoDeSincronizacion(Dispatchers.Unconfined)
            servicio.start(); servicio.esperarSincronizacionActualQ16()
            repeat(veces - 1) { servicio.syncNow(); servicio.esperarSincronizacionActualQ16() }
            usar(servicio)
        } finally { servicio.stop() }
    }

    private fun Q16OutboxPrecioTest.Fixture.fila(id: String = "cobro") = disk.decode(disk.row(id))

    /** Lo único que cambia en la fila es su cuenta: quién cobró, en qué caja, cuánto, con qué captura. */
    private fun comprobarQueEsElMismoCobro(antes: PendingPaymentEntity, ahora: PendingPaymentEntity) = assertEquals(
        antes.copy(orderId = delServidor, syncStatus = "SYNCED", q15Reason = null, q15ResultJson = ahora.q15ResultJson,
            q15InitialResultJson = ahora.q15InitialResultJson), ahora)

    @Test fun `P1 un efectivo de mesa atorado por una version anterior sube solo, una vez y con su llave`() = con { servidor ->
        val antes = efectivo(); disk.insertCaptured(antes)
        abrirLaApp(veces = 3)
        comprobarQueEsElMismoCobro(antes, fila())
        assertEquals(listOf("cobro"), servidor.llego)
        val pago = servidor.cobros.de("pay").single()
        assertEquals(10_000 to 500, pago.getInt("amount") to pago.getInt("tip"))
        assertEquals("cajera-A", pago.getString("staffId"))
        assertTrue("dinero ya recibido: el SERVIDOR no lo rechaza por llegar tarde", pago.getBoolean("isOfflineReplay"))
    }

    @Test fun `P1 un efectivo de mesa sin retener sube en la primera pasada`() = con { servidor ->
        val antes = efectivo(motivo = null); disk.insertCaptured(antes)
        abrirLaApp()
        comprobarQueEsElMismoCobro(antes, fila())
        assertEquals(listOf("cobro"), servidor.llego)
    }

    @Test fun `P1 muere la app entre el toque y la subida y el efectivo no se pierde`() = con { servidor ->
        val antes = efectivo(estado = "EN_VUELO", motivo = null); disk.insertCaptured(antes)
        coEvery { disk.dao.enVueloDeTodas() } answers { disk.query("SELECT * FROM pending_payments WHERE syncStatus='EN_VUELO'").map(disk::decode) }
        coEvery { disk.dao.enVueloAPendiente(any()) } answers {
            disk.sql("UPDATE pending_payments SET syncStatus='PENDING' WHERE id=:id AND syncStatus='EN_VUELO'", mapOf("id" to firstArg<String>()))
        }
        abrirLaApp()
        comprobarQueEsElMismoCobro(antes, fila())
        assertEquals(listOf("cobro"), servidor.llego)
    }

    @Test fun `P1 con la respuesta perdida se reintenta con la misma llave y queda un solo pago`() = con { servidor ->
        disk.insertCaptured(efectivo())
        servidor.cobros.cortePago = ServidorFalso.Corte.DESPUES_DEL_COMMIT
        abrirLaApp()
        assertEquals("PENDING", fila().syncStatus)
        servidor.cobros.cortePago = null
        disk.reopen(); disk.sql("UPDATE pending_payments SET lastRetryAt=0")
        abrirLaApp()
        assertEquals("SYNCED", fila().syncStatus)
        assertEquals(listOf("cobro"), servidor.cobros.pagos.keys.toList())
    }

    @Test fun `P1 dos cobros parciales de la mesa suben los dos, cada uno con su llave`() = con(total = 10_000) { servidor ->
        disk.insertCaptured(efectivo("parte-1", importe = 6_000, en = 10))
        // Una parte de la mesa dividida lleva un pedido que nadie mandó: la cuenta ya existía.
        disk.insertCaptured(efectivo("parte-2", importe = 4_000, propina = 0, en = 20, pedido = """{"externalId":"offline-order:parte-2"}"""))
        abrirLaApp()
        assertEquals(listOf("parte-1", "parte-2"), servidor.llego)
        assertEquals(listOf(6_000, 4_000), servidor.cobros.de("pay").map { it.getInt("amount") })
        assertEquals(setOf("SYNCED" to delServidor), listOf("parte-1", "parte-2").map { fila(it).syncStatus to fila(it).orderId }.toSet())
    }

    @Test fun `P1 las rondas de la mesa conservan su lugar y nadie se espera para siempre`() = con { servidor ->
        add("ronda-antes", 1, ref = deAqui, en = 5)
        disk.insertCaptured(efectivo(motivo = null, en = 10))
        add("ronda-despues", 2, ref = deAqui, en = 20)
        add("ronda-con-el-id-nuevo", 3, ref = delServidor, llave = "orderId", en = 30)
        abrirLaApp(veces = 2)
        assertEquals(listOf("ronda-antes", "cobro", "ronda-despues", "ronda-con-el-id-nuevo"), servidor.llego)
    }

    @Test fun `P1 otro aparato ya cobro la mesa y el dinero de aqui no se descarta`() {
        // El SERVIDOR registra el dinero que ya se recibió y lo deja de más.
        con { servidor ->
            disk.insertCaptured(efectivo())
            servidor.contestaAlCobro = Servidor.deLaApi(200, """{"success":true,"payment":{"paymentId":"pago-2","orderId":"$delServidor","status":"COMPLETED",
                "amount":10000,"tipAmount":500,"method":"CASH","splitType":"FULLPAYMENT","orderTotalCents":10500,"totalPaidCents":20500,"remainingBalanceCents":0}}""")
            abrirLaApp(veces = 2)
            assertEquals("SYNCED" to delServidor, fila().syncStatus to fila().orderId)
            assertEquals(listOf("cobro"), servidor.llego)
        }
        // Uno que lo rechace no lo borra: queda para el gerente.
        con { servidor ->
            disk.insertCaptured(efectivo())
            servidor.contestaAlCobro = Servidor.deLaApi(400, """{"message":"Order is already paid"}""")
            abrirLaApp(veces = 2)
            assertEquals("FAILED" to delServidor, fila().syncStatus to fila().orderId)
            assertEquals(listOf("cobro"), servidor.llego)
        }
    }

    @Test fun `P1 Reintentar manda el efectivo rechazado en vez de volver a retenerlo`() = con { servidor ->
        val rechazado = efectivo(estado = "FAILED", motivo = null).copy(lastError = "Error 404"); disk.insertCaptured(rechazado)
        coEvery { disk.dao.syncStatusOf(any()) } answers { disk.row(firstArg())["syncStatus"] as String }
        coEvery { disk.dao.retryFailed(any()) } answers {
            disk.sql("UPDATE pending_payments SET syncStatus='PENDING',lastError=NULL WHERE id=:id AND syncStatus='FAILED' AND q15Reason IS NULL",
                mapOf("id" to firstArg<String>())); Unit
        }
        abrirLaApp { servicio ->
            assertEquals("nadie lo manda sin el gerente", emptyList<String>(), servidor.llego)
            servicio.retryFailedPayment("cobro"); servicio.esperarSincronizacionActualQ16()
        }
        assertEquals("SYNCED" to delServidor, fila().syncStatus to fila().orderId)
        assertEquals(listOf("cobro"), servidor.llego)
    }

    /** Auditoría r1 #1: ya con la cuenta del SERVIDOR, un tropiezo al mandarlo lo volvía a retener y nada lo soltaba. */
    @Test fun `P1 el efectivo que se vuelve a retener ya con la cuenta del servidor sale en la siguiente pasada`() = con { servidor ->
        val antes = efectivo().copy(orderId = delServidor); disk.insertCaptured(antes)
        abrirLaApp()
        comprobarQueEsElMismoCobro(antes, fila())
        assertEquals(listOf("cobro"), servidor.llego)
    }

    /** Retenido y con una cuenta que no es ni la de aquí ni la que dice el acuse: no se toca. */
    @Test fun `el efectivo retenido con otra cuenta que la del acuse se queda como estaba`() = con { servidor ->
        val antes = efectivo().copy(orderId = "orden-ajena"); disk.insertCaptured(antes)
        abrirLaApp(veces = 2)
        assertEquals(antes, fila()); assertTrue(servidor.llego.isEmpty())
    }

    /** Lo que la espera protege no se afloja: sin el acuse de la apertura, o con un pedido que sí pudo crear una cuenta, nada sale. */
    @Test fun `sin el acuse de la mesa, o con un pedido propio, el efectivo se queda como estaba`() {
        con(subioLaMesa = false) { servidor ->
            val antes = efectivo(); disk.insertCaptured(antes)
            abrirLaApp(veces = 2)
            assertEquals("sin acuse", antes, fila()); assertTrue(servidor.llego.isEmpty())
        }
        con { servidor ->
            val antes = efectivo(pedido = """{"externalId":"venta-9","items":[{"productId":"p","quantity":1}]}"""); disk.insertCaptured(antes)
            abrirLaApp(veces = 2)
            assertEquals("con un pedido que pudo crear otra cuenta", antes, fila()); assertTrue(servidor.llego.isEmpty())
        }
        con { servidor ->
            val antes = efectivo().copy(q15CaptureJson = null); disk.insertCaptured(antes)
            abrirLaApp(veces = 2)
            assertEquals("sin captura", antes, fila()); assertTrue(servidor.llego.isEmpty())
        }
        con { servidor ->
            val antes = efectivo(); disk.insertCaptured(antes)
            File(disk.directory, "table-round-drafts").listFiles()!!.forEach { it.writeText("roto") }
            abrirLaApp(veces = 2)
            assertEquals("sin poder leer el acuse", antes, fila()); assertTrue(servidor.llego.isEmpty())
        }
    }

    /** El camino de hoy: el cobro sale por la cola de Mesas con el id de aquí. Tras reabrir la mesa, «Pagar» pregunta con el del SERVIDOR. */
    @Test fun `el efectivo que espera en la cola de Mesas se encuentra por cualquiera de los dos ids`() = con {
        add("cobro-de-mesa", 1, ref = deAqui, type = SyncIntentTypes.PAY_CASH)
        disk.sql("""UPDATE pos_sync_intents SET payload_json='{"localOrderId":"$deAqui","amountCents":10000,"tipCents":0}'""")
        for (id in listOf(deAqui, delServidor)) {
            val trabajo = outbox.trabajoSinResolverDeLaOrden(venue, setOf(id))
            assertEquals(id, setOf(SyncIntentTypes.PAY_CASH) to 10_000, trabajo.tipos to trabajo.cobradoEnColaCents)
        }
        assertNull(outbox.trabajoSinResolverDeLaOrden(venue, setOf("otra")).tipos.firstOrNull())
    }
}
