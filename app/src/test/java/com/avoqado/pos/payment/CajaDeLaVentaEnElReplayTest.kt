package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.payment.data.PaymentSyncService
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * A3 (efectivo sin red en el turno correcto, 21-oct-2026) — la caja de la venta viaja en el replay, traducida al id del
 * servidor, en los tres caminos de la cola de cobros: `POST /orders` (el pedido congelado), `/orders/:o/pay` y `/fast`.
 *
 * Servicio, HTTP (MockWebServer, `ServidorFalso`) y la fila en SQL reales (`Q16PrecioCapturadoTest.Fixture`); la caja la
 * escribe el escritor real (`CashPaymentRepository.queueCashPayment`). Sin caja, o con una caja local sin alias, el campo NO
 * viaja: el cuerpo queda como hoy (Review Focus #1).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CajaDeLaVentaEnElReplayTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val tope: org.junit.rules.Timeout = org.junit.rules.Timeout.builder()
        .withTimeout(90, java.util.concurrent.TimeUnit.SECONDS).withLookingForStuckThread(true).build()

    private fun Q16PrecioCapturadoTest.Fixture.arrancar(): ServidorFalso {
        val falso = ServidorFalso()
        server.dispatcher = falso
        service.usarContextoDeSincronizacion(Dispatchers.Unconfined)
        return falso
    }
    private suspend fun PaymentSyncService.primera() { start(); esperarSincronizacionActualQ16() }

    @Test fun `P1 la venta sin red sube con la caja traducida en POST orders y en pay`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            every { f.drawer.idDeCajaParaElServidor("caja-A-local", any()) } returns "srv-A"
            every { f.drawer.cajaDelCobroParaElServidor("caja-A-local", any()) } returns "srv-A"
            val key = f.venta("venta-A", caja = "caja-A-local")
            f.service.primera()
            f.service.stop()

            val orden = falso.de("orders").single()
            assertEquals("srv-A", orden.getString("cashDrawerSessionId"))
            assertEquals(true, orden.getBoolean("isOfflineReplay"))
            val pago = falso.de("pay").single()
            assertEquals(key, pago.getString("idempotencyKey"))
            assertEquals("srv-A", pago.getString("cashDrawerSessionId"))
            assertEquals(true, pago.getBoolean("isOfflineReplay"))
            assertEquals("la fila conserva la caja con la que se capturó", "caja-A-local", f.row(key)["original"]
                .let { org.json.JSONObject(it as String).getString("caja") })
        }
    }

    @Test fun `P1 la venta rapida sube con la caja traducida en fast`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            every { f.drawer.idDeCajaParaElServidor("caja-A-local", any()) } returns "srv-A"
            every { f.drawer.cajaDelCobroParaElServidor("caja-A-local", any()) } returns "srv-A"
            f.importeLibre("rapida-A", 5_000, caja = "caja-A-local")
            f.service.primera()
            f.service.stop()

            val rapida = falso.de("fast").single()
            assertEquals("srv-A", rapida.getString("cashDrawerSessionId"))
            assertEquals(true, rapida.getBoolean("isOfflineReplay"))
        }
    }

    @Test fun `P1 una caja local sin alias no viaja`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            every { f.drawer.idDeCajaParaElServidor("caja-sin-alias", any()) } returns null
            every { f.drawer.cajaDelCobroParaElServidor("caja-sin-alias", any()) } returns null
            f.venta("venta-A", caja = "caja-sin-alias")
            f.service.primera()
            f.service.stop()

            assertFalse(falso.de("orders").single().has("cashDrawerSessionId"))
            assertFalse(falso.de("pay").single().has("cashDrawerSessionId"))
        }
    }

    /** hz:d412f812:D1: cobrada después de contar la caja, con el cierre por subir. La fila no cambia: el cierre todavía cuenta con su caja. */
    @Test fun `P1 lo cobrado tras contar la caja sube sin caja y la fila conserva la suya`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            coEvery { f.drawer.seCobroTrasContar(any(), any(), "PRINCIPAL", any()) } returns true
            f.importeLibre("rapida-A", 5_000, delAparato = "PRINCIPAL")
            f.venta("venta-A", delAparato = "PRINCIPAL")
            f.service.primera()
            f.service.stop()

            assertEquals("NINGUNA", falso.de("fast").single().getString("cajaDelCobro"))
            assertEquals("NINGUNA", falso.de("pay").single().getString("cajaDelCobro"))
        }
    }

    @Test fun `una transferencia tras contar la caja sube como siempre`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            coEvery { f.drawer.seCobroTrasContar(any(), any(), any(), any()) } returns true
            f.importeLibre("rapida-A", 5_000, delAparato = "PRINCIPAL", manual = com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER)
            f.service.primera()
            f.service.stop()

            assertEquals("PRINCIPAL", falso.de("fast").single().getString("cajaDelCobro"))
        }
    }

    @Test fun `una fila sin caja sube como hoy y no pregunta por ningun alias`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            f.venta("venta-A")
            f.service.primera()
            f.service.stop()

            assertFalse(falso.de("orders").single().has("cashDrawerSessionId"))
            assertFalse(falso.de("pay").single().has("cashDrawerSessionId"))
            coVerify(exactly = 0) { f.drawer.cajaDelCobroParaElServidor(any(), any()) }
        }
    }

    /**
     * D12 (Codex r1 #4): el cobro de una cuenta abierta hecho con la copia viaja en el PRIMER envío como captura previa y con la caja
     * del servidor, igual que el replay. vc-r7 #2: un cobro en línea que no es captura previa también la manda (sin `isOfflineReplay`),
     * para que el SERVIDOR no la cambie por la gaveta que esté abierta al recibirlo.
     */
    /** El repositorio real con un cliente que guarda cada cuerpo del `/pay` (y contesta 500: nada se escribe en disco). */
    private fun repoQueGuarda(cuerpos: MutableList<org.json.JSONObject>): com.avoqado.pos.payment.data.OrderRepository {
        val cliente = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = okio.Buffer().also { chain.request().body!!.writeTo(it) }
            cuerpos += org.json.JSONObject(buffer.readUtf8())
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(500).message("x")
                .body("{}".toResponseBody()).build()
        }.build()
        return com.avoqado.pos.payment.data.OrderRepository(io.mockk.mockk(relaxed = true), cliente)
    }

    /** Ronda 1 (Minor 3b): una caja en blanco o de más de 64 caracteres sería un 400 permanente: no viaja, el cobro sí. */
    @Test fun `D12 una caja en blanco o demasiado larga no viaja en el primer envio`() = runTest {
        val cuerpos = mutableListOf<org.json.JSONObject>()
        val repo = repoQueGuarda(cuerpos)
        for (previa in listOf(true, false)) {
            cuerpos.clear()
            for (caja in listOf("", "   ", "c".repeat(65))) {
                repo.recordCashPayment(orderId = "o1", amount = 10000, staffId = "s", capturaPrevia = previa,
                    cashDrawerSessionId = caja, capturedVenueId = "v1")
            }
            repo.recordCashPayment(orderId = "o1", amount = 10000, staffId = "s", capturaPrevia = previa,
                cashDrawerSessionId = "c".repeat(64), capturedVenueId = "v1")

            assertEquals(4, cuerpos.size)
            cuerpos.take(3).forEach { assertFalse(it.has("cashDrawerSessionId")); assertEquals(previa, it.optBoolean("isOfflineReplay")) }
            assertEquals("64 sí cabe (previa=$previa)", "c".repeat(64), cuerpos.last().getString("cashDrawerSessionId"))
        }
    }

    /** vc-r7 #2: el `/fast` en línea lleva la gaveta del toque; sin gaveta («Ninguna»), en blanco o de más de 64, no viaja. */
    @Test fun `el fast en linea lleva la gaveta del toque y sin gaveta no la manda`() = runTest {
        val cuerpos = mutableListOf<org.json.JSONObject>()
        val repo = repoQueGuarda(cuerpos)
        repo.recordFastCashPayment(10000, "s", capturedVenueId = "v1", cajaDelCobro = "PRINCIPAL", cashDrawerSessionId = "srv-A")
        for (caja in listOf(null, "", "   ", "c".repeat(65))) {
            repo.recordFastCashPayment(10000, "s", capturedVenueId = "v1", cajaDelCobro = "NINGUNA", cashDrawerSessionId = caja)
        }

        assertEquals(5, cuerpos.size)
        assertEquals("srv-A", cuerpos.first().getString("cashDrawerSessionId"))
        assertFalse("en línea no es replay", cuerpos.first().has("isOfflineReplay"))
        cuerpos.drop(1).forEach { assertFalse(it.has("cashDrawerSessionId")); assertEquals("NINGUNA", it.getString("cajaDelCobro")) }
    }

    @Test fun `D12 el primer envio de una captura previa lleva la caja del servidor`() = runTest {
        val cuerpos = mutableListOf<org.json.JSONObject>()
        val repo = repoQueGuarda(cuerpos)

        repo.recordCashPayment(orderId = "o1", amount = 10000, staffId = "s", capturaPrevia = true,
            cashDrawerSessionId = "caja-servidor", capturedVenueId = "v1")
        repo.recordCashPayment(orderId = "o1", amount = 10000, staffId = "s", capturaPrevia = false,
            cashDrawerSessionId = "caja-servidor", capturedVenueId = "v1")

        val (previa, normal) = cuerpos
        assertTrue(previa.getBoolean("isOfflineReplay"))
        assertEquals("caja-servidor", previa.getString("cashDrawerSessionId"))
        assertEquals("vc-r7 #2: en línea también", "caja-servidor", normal.getString("cashDrawerSessionId"))
        assertFalse(normal.has("isOfflineReplay"))
    }

    @Test fun `el cuerpo del replay sin caja es identico al de hoy y con caja la agrega`() {
        val fila = com.avoqado.pos.core.data.local.database.PendingPaymentEntity(
            id = "llave", venueId = "v1", staffId = "s1", amountCents = 10_000, tipCents = 500, method = "CASH", paymentType = "FAST",
            customerId = "cliente",
        )
        val hoy = PaymentSyncService.buildReplayBody(fila, "v1", esCobroDeOrden = false)
        assertEquals(hoy, PaymentSyncService.buildReplayBody(fila, "v1", esCobroDeOrden = false, cajaParaElServidor = null))
        assertFalse(hoy.contains("cashDrawerSessionId"))
        val conCaja = org.json.JSONObject(PaymentSyncService.buildReplayBody(fila, "v1", esCobroDeOrden = true, cajaParaElServidor = "srv-A"))
        assertEquals("srv-A", conCaja.getString("cashDrawerSessionId"))
        assertTrue(conCaja.getBoolean("isOfflineReplay"))

        val pedido = """{"externalId":"llave","isOfflineReplay":true,"items":[]}"""
        assertEquals("sin caja el pedido es el MISMO texto", pedido, PaymentSyncService.pedidoConLaCaja(pedido, null))
        assertEquals("srv-A", org.json.JSONObject(PaymentSyncService.pedidoConLaCaja(pedido, "srv-A")).getString("cashDrawerSessionId"))
        assertEquals("un pedido ilegible no se toca", "no-es-json", PaymentSyncService.pedidoConLaCaja("no-es-json", "srv-A"))
        // hz:20d9a92c:D1: quién cobró, con caja o sin ella; lo demás del pedido no cambia.
        val conOperador = org.json.JSONObject(PaymentSyncService.pedidoConLaCaja(pedido, null, "staff-ana"))
        assertEquals("staff-ana", conOperador.remove("operadorId"))
        assertEquals(org.json.JSONObject(pedido).toString(), conOperador.toString())
        assertEquals("srv-A", org.json.JSONObject(PaymentSyncService.pedidoConLaCaja(pedido, "srv-A", "staff-ana")).getString("cashDrawerSessionId"))
    }
}
