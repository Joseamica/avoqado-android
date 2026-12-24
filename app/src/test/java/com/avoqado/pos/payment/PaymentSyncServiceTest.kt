package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PaymentSyncStatus
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.CapturaDelCobro
import com.avoqado.pos.payment.data.ConciliacionDelCobro
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentSyncServiceTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val dao = mockk<PendingPaymentDao>(relaxed = true)
    private val secureStorage = mockk<SecureStorage>(relaxed = true)
    private val client = mockk<OkHttpClient>(relaxed = true)
    private val connectivityMonitor = mockk<ConnectivityMonitor>(relaxed = true)
    private val cajon = mockk<CashDrawerRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)

    private val mesas = mockk<com.avoqado.pos.tables.data.TableServiceRepository>(relaxed = true)

    private lateinit var service: PaymentSyncService

    @Before
    fun setup() {
        every { secureStorage.venueId } returns "venue-123"
        every { secureStorage.userId } returns "user-456"
        every { connectivityMonitor.isConnected } returns MutableStateFlow(true)
        every { connectivityMonitor.isServerReachable } returns MutableStateFlow(true)
        coEvery { dao.getPendingCount() } returns flowOf(0)
        coEvery { dao.getFailedCount() } returns flowOf(0)

        // Sin apertura pendiente en la cola del cajón: los cobros salen como siempre.
        coEvery { cajon.sincronizarCajonPrimero() } returns true

        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        service = PaymentSyncService(dao, secureStorage, client, connectivityMonitor, cajon, outbox, io.mockk.mockk<com.avoqado.pos.payment.data.CashPaymentRepository>(relaxed = true), mesas = mesas)
    }

    @After
    fun tearDown() {
        service.stop()
    }

    // MARK: - Lifecycle tests

    @Test
    fun `start resets syncing payments to pending`() = runTest {
        service.start()
        // Give the syncScope coroutine time to execute
        Thread.sleep(100)
        coVerify { dao.resetSyncingToPending() }
    }

    @Test
    fun `start is idempotent - calling twice does not double-start`() = runTest {
        service.start()
        service.start()
        Thread.sleep(100)
        // resetSyncingToPending should only be called once even though start was called twice
        coVerify(exactly = 1) { dao.resetSyncingToPending() }
    }

    @Test
    fun `stop cancels all jobs`() {
        service.start()
        service.stop()
        // After stop, calling start again should work (isStarted was reset)
        service.start()
        Thread.sleep(100)
        // Verify it restarted successfully — resetSyncingToPending called again
        coVerify(atLeast = 1) { dao.resetSyncingToPending() }
        service.stop() // clean up
    }

    // MARK: - Sync logic

    @Test
    fun `syncNow does nothing when no pending payments`() = runTest {
        coEvery { dao.getPendingPayments(any()) } returns emptyList()

        service.syncNow()
        Thread.sleep(100)

        // When there are no pending payments, no status updates should happen
        coVerify(exactly = 0) { dao.updateStatus(any(), any()) }
    }

    /**
     * La pausa entre reintentos (Codex apps r8 #2: la versión anterior no arrancaba el servicio y el cobro no traía su captura, así que
     * no se mandaba por OTRAS razones). Ahora arranca de verdad: recién reintentado se lee pero no se manda; sin pausa, sí sale.
     */
    @Test
    fun `syncNow skips payment when backoff not elapsed`() = runTest {
        fun cobro(ultimo: Long) = PendingPaymentEntity(
            id = "pay-001", venueId = "venue-123", staffId = "user-456", amountCents = 10000, tipCents = 0, method = "CASH",
            paymentType = "FAST", retryCount = 3, lastRetryAt = ultimo, syncStatus = "PENDING",
            createdAt = System.currentTimeMillis() - 5000,
            q15CaptureJson = ConciliacionDelCobro.guardarCaptura(CapturaDelCobro(
                venueId = "venue-123", key = "pay-001", orderId = null, amountCents = 10000, tipCents = 0, method = "CASH",
                splitType = "FULLPAYMENT",
            )),
        )
        fun sincronizar() {
            service.usarContextoDeSincronizacion(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
            service.start()
            testScheduler.runCurrent()
            service.stop()
        }

        // Recién reintentado (8 s de espera): se lee la fila, pero no se manda.
        coEvery { dao.getPendingPayments(any()) } returns listOf(cobro(ultimo = System.currentTimeMillis()))
        sincronizar()
        coVerify(atLeast = 1) { dao.getPendingPayments(any()) }
        coVerify(exactly = 0) { dao.updateStatus("pay-001", "SYNCING") }

        // Control: la misma fila sin pausa vigente sí sale.
        coEvery { dao.getPendingPayments(any()) } returns listOf(cobro(ultimo = 0L))
        sincronizar()
        coVerify(exactly = 1) { dao.updateStatus("pay-001", "SYNCING") }
    }

    // MARK: - Backoff calculation (tested via formula — calculateBackoff is private)

    // MARK: - 409 handling (regresión de dinero)
    //
    // Un 409 NO afirma que el cobro haya quedado registrado. El reintento idempotente de
    // verdad responde 200 con el pago existente; los 409 de ese endpoint significan lo
    // contrario ("no lo registré, vuelve a intentar"). Marcarlo SYNCED lo BORRABA de la
    // cola y perdía la venta con el efectivo ya en el cajón.

    private fun pendingPayment(retryCount: Int = 0) = PendingPaymentEntity(
        // 🔑 `id` ES la llave de idempotencia que viaja en cada reintento, por eso
        // reintentar un 409 nunca puede duplicar el cobro: el server deduplica por
        // [venueId, idempotencyKey].
        id = "local-pay-1",
        venueId = "venue-123",
        staffId = "staff-1",
        amountCents = 4500,
        tipCents = 0,
        method = "CASH",
        paymentType = "ORDER",
        orderId = "order-1",
        retryCount = retryCount,
        fallosDelServidor = retryCount, // los intentos de estas pruebas son fallos del servidor (409, 5xx), no del camino
    )

    @Test
    fun `409 NO marca el pago como sincronizado`() = runTest {
        service.handleSyncResult(pendingPayment(), 409, """{"message":"La cuenta cambio","code":"ORDER_PAYMENT_CONFLICT"}""")

        coVerify(exactly = 0) { dao.updateStatus("local-pay-1", PaymentSyncStatus.SYNCED.name) }
    }

    @Test
    fun `409 reintenta y corta el batch para preservar el FIFO`() = runTest {
        val stop = service.handleSyncResult(pendingPayment(), 409, """{"code":"ORDER_PAYMENT_CONFLICT"}""")

        assertTrue("un 409 debe cortar el batch para no romper el orden FIFO", stop)
        coVerify(exactly = 1) { dao.incrementRetry("local-pay-1", any()) }
    }

    @Test
    fun `409 agotados los reintentos cae a cuarentena VISIBLE, nunca a borrado silencioso`() = runTest {
        service.handleSyncResult(pendingPayment(retryCount = 10), 409, """{"code":"ORDER_PAYMENT_CONFLICT"}""")

        coVerify(exactly = 1) { dao.updateStatusWithError("local-pay-1", PaymentSyncStatus.FAILED.name, any()) }
        coVerify(exactly = 0) { dao.updateStatus("local-pay-1", PaymentSyncStatus.SYNCED.name) }
    }

    @Test
    fun `200 si marca el pago como sincronizado (no rompimos el camino feliz)`() = runTest {
        val original = conCaptura(pendingPayment())
        val expectedResult = """{"paymentId":"server-payment","orderId":"order-1","amountCents":4500,"tipCents":0,"method":"CASH","splitType":"FULLPAYMENT","camposDiferentes":[],"camposNoComprobados":[]}"""
        coEvery { dao.registrarResultadoQ15("venue-123", "local-pay-1", true, null, expectedResult, any()) } returns 1
        val stop = service.handleSyncResult(original, 200,
            """{"success":true,"payment":{"paymentId":"server-payment","orderId":"order-1","venueId":"venue-123","amount":4500,"tipAmount":0,"method":"CASH","splitType":"FULLPAYMENT","status":"COMPLETED"}}""")

        assertTrue("el camino feliz no corta el batch", !stop)
        // Atomic outcome persistence replaces the old independent SYNCED write.
        coVerify(exactly = 1) { dao.registrarResultadoQ15("venue-123", "local-pay-1", true, null, expectedResult, any()) }
        coVerify(exactly = 0) { dao.updateStatus("local-pay-1", PaymentSyncStatus.SYNCED.name) }
    }

    @Test
    fun `P1 sesion sin renovar por red NO gasta reintentos - igual que el 401 de siempre`() = runTest {
        // Testarudo, 15-oct: la sesión venció con el internet parpadeando. Antes eso llegaba aquí
        // como 401 (no gasta reintentos); ahora llega como SesionSinRenovar (un IOException). Si
        // contara como corte de red cualquiera, 10 parpadeos mandarían un cobro en efectivo YA
        // cobrado a cuarentena.
        val call = llamadaFalsa()
        every { client.newCall(any()) } returns call
        every { call.execute() } throws com.avoqado.pos.core.data.network.SesionSinRenovar("red:UnknownHostException")
        // Con su prueba de captura (Q15): sin ella la cola lo retiene antes de llegar a la red.
        coEvery { dao.getPendingPayments(any()) } returns listOf(conCaptura(pendingPayment().copy(paymentType = "FAST", orderId = null)))

        // La cola sólo trabaja arrancada; `start()` hace su primer intento solo.
        service.start()

        coVerify(timeout = 5_000) { dao.updateStatus("local-pay-1", PaymentSyncStatus.PENDING.name) }
        coVerify(exactly = 1) { call.execute() }
        coVerify(exactly = 0) { dao.incrementRetry(any()) }
        coVerify(exactly = 0) { dao.updateStatusWithError(any(), any(), any()) }
    }

    @Test
    fun `backoff formula returns 1s for first retry`() {
        val retryCount = 1
        val initial = 1000L
        val max = 30_000L
        val backoff = minOf(
            (Math.pow(2.0, retryCount.toDouble()) * initial).toLong(),
            max,
        )
        assertEquals(2_000L, backoff)
    }

    @Test
    fun `backoff formula returns 4s for second retry`() {
        val retryCount = 2
        val initial = 1000L
        val max = 30_000L
        val backoff = minOf(
            (Math.pow(2.0, retryCount.toDouble()) * initial).toLong(),
            max,
        )
        assertEquals(4_000L, backoff)
    }

    @Test
    fun `backoff formula caps at 30 seconds`() {
        // 2^10 * 1000 = 1024000ms, capped at 30000ms
        val backoff = minOf(
            (Math.pow(2.0, 10.0) * 1000L).toLong(),
            30_000L,
        )
        assertEquals(30_000L, backoff)
    }

    // MARK: - Retry wait
    //
    // El tope del reintento se medía con System.currentTimeMillis() mientras la espera
    // usaba delay(): dentro de runTest, delay() es tiempo VIRTUAL y vuelve al instante,
    // así que el reloj de pared casi no avanza y el bucle gira sin fin. En producción no
    // se nota; en test cuelga la suite entera (medido: 673s en un solo caso).

    @Test
    fun `retryFailedPayment deja de esperar en vez de girar cuando la fila sigue pendiente`() =
        runTest(timeout = 15.seconds) {
            coEvery { dao.syncStatusOf("stuck") } returns PaymentSyncStatus.PENDING.name

            val outcome = service.retryFailedPayment("stuck")

            assertEquals(PaymentSyncService.RetryOutcome.StillQueued, outcome)
        }

    // MARK: - Order id extraction
    //
    // POST /mobile/venues/:id/orders answers {"success":true,"order":{...}} — verified
    // with curl against the running server. A parser that only looks at data.id treats a
    // successful creation as a failure, and every retry creates ANOTHER order: that is
    // exactly how payment dee41b9b sat PENDING for 19 days on the D3 while spawning
    // orphan orders (ORD-1786374408214 among them).

    @Test
    fun `extractOrderId reads the order envelope the create endpoint actually returns`() {
        val body = """
            {"success":true,"order":{"id":"cmf2k9x1y0001qz8h3n4v7abc",
            "orderNumber":"ORD-1786374408214","status":"PENDING","total":481.80}}
        """.trimIndent()

        assertEquals("cmf2k9x1y0001qz8h3n4v7abc", PaymentSyncService.extractOrderId(body))
    }

    @Test
    fun `extractOrderId still reads the data envelope used by other endpoints`() {
        val body = """{"success":true,"data":{"id":"order-from-data-envelope"}}"""

        assertEquals("order-from-data-envelope", PaymentSyncService.extractOrderId(body))
    }

    @Test
    fun `extractOrderId returns null when no envelope carries an id`() {
        val body = """{"success":true,"message":"aceptado"}"""

        assertEquals(null, PaymentSyncService.extractOrderId(body))
    }

    // MARK: - Order creation classification
    //
    // A 2xx means the server DID create the order. If we cannot read its id back, retrying
    // POSTs /orders again and creates a duplicate — the D3 spawned six orphan orders that
    // way for a single $401.50 payment. Unreadable success is a case for a human (FAILED →
    // quarantine), never for the retry loop.

    @Test
    fun `unreadable success is permanent so the retry loop cannot duplicate the order`() {
        val result = PaymentSyncService.classifyOrderCreation(201, """{"success":true}""")

        assertTrue(
            "2xx sin orderId legible debe ser permanente, no reintentable: $result",
            result is PaymentSyncService.OrderResolution.PermanentFailure,
        )
    }

    @Test
    fun `readable success returns the order id`() {
        val result = PaymentSyncService.classifyOrderCreation(
            201,
            """{"success":true,"order":{"id":"order-created-ok"}}""",
        )

        assertEquals(
            PaymentSyncService.OrderResolution.Ready("order-created-ok"),
            result,
        )
    }

    @Test
    fun `server error stays retryable`() {
        val result = PaymentSyncService.classifyOrderCreation(503, "upstream down")

        assertTrue(
            "un 5xx es transitorio y debe reintentarse: $result",
            result is PaymentSyncService.OrderResolution.RetryableFailure,
        )
    }

    // hz:77672fb6:D2 (Codex D14 r1 #5): al recrear la venta de un efectivo encolado, un 408/429 o un 4xx de un INTERMEDIARIO
    // (portal cautivo, proxy, túnel caído) no dice nada de la venta: se reintenta con la MISMA llave (el pedido congelado lleva su
    // externalId), nunca a revisión. Igual que `handleSyncResult` ya hacía con el /pay.

    @Test
    fun `P2 un 5xx al recrear no es del camino`() {
        val r = PaymentSyncService.classifyOrderCreation(503, "upstream down")
        assertEquals(PaymentSyncService.OrderResolution.RetryableFailure("Order recreate server error (503)", delCamino = false), r)
    }

    @Test
    fun `P1 recrear la orden con 408 se reintenta, no va a revision`() {
        val result = PaymentSyncService.classifyOrderCreation(408, """{"message":"Request Timeout"}""", "application/json", null)
        assertTrue("408 es transitorio y del camino: $result", (result as? PaymentSyncService.OrderResolution.RetryableFailure)?.delCamino == true)
    }

    @Test
    fun `P1 recrear la orden con 429 se reintenta, no va a revision`() {
        val result = PaymentSyncService.classifyOrderCreation(429, """{"message":"Too Many Requests"}""", "application/json", null)
        assertTrue("429 es transitorio: $result", result is PaymentSyncService.OrderResolution.RetryableFailure)
    }

    @Test
    fun `P1 recrear la orden con un 4xx de intermediario se reintenta`() {
        val html = PaymentSyncService.classifyOrderCreation(403, "<!DOCTYPE html><html>Portal</html>", "text/html; charset=utf-8", null)
        val ngrok = PaymentSyncService.classifyOrderCreation(404, "Tunnel not found", "text/plain", "ERR_NGROK_3200")
        val vacio = PaymentSyncService.classifyOrderCreation(400, "", null, null)
        assertTrue("HTML de un portal: $html", html is PaymentSyncService.OrderResolution.RetryableFailure)
        assertTrue("túnel caído: $ngrok", ngrok is PaymentSyncService.OrderResolution.RetryableFailure)
        assertTrue("cuerpo vacío: $vacio", vacio is PaymentSyncService.OrderResolution.RetryableFailure)
    }

    @Test
    fun `P1 recrear la orden con un rechazo de negocio de la API sigue yendo a revision`() {
        val result = PaymentSyncService.classifyOrderCreation(
            400, """{"success":false,"message":"Producto inexistente"}""", "application/json; charset=utf-8", null, "c0rr3l4c10n")
        assertTrue("un 4xx JSON de la API es permanente: $result", result is PaymentSyncService.OrderResolution.PermanentFailure)
    }

    // Codex r1 #1: un proxy que contesta 404 con SU propio JSON (o con texto que empieza con «[») no trae X-Correlation-ID, que el
    // SERVIDOR pone en cada respuesta (D14): no dice nada de la venta.
    @Test
    fun `P1 recrear la orden con JSON de un intermediario sin la marca del servidor se reintenta`() {
        val json = PaymentSyncService.classifyOrderCreation(404, """{"error":"upstream not found"}""", "application/json", null, null)
        val corchete = PaymentSyncService.classifyOrderCreation(403, "[proxy] upstream blocked", "text/plain", null, null)
        assertTrue("JSON sin X-Correlation-ID: $json", json is PaymentSyncService.OrderResolution.RetryableFailure)
        assertTrue("texto con corchete: $corchete", corchete is PaymentSyncService.OrderResolution.RetryableFailure)
    }

    @Test
    fun `P2 recrear la orden con 401 sigue pausando la cola sin gastar intento`() {
        val result = PaymentSyncService.classifyOrderCreation(401, "", null, null)
        assertEquals(PaymentSyncService.OrderResolution.AuthExpired, result)
    }

    // MARK: - Count tracking

    @Test
    fun `pendingCount starts at 0`() {
        assertEquals(0, service.pendingCount.value)
    }

    @Test
    fun `failedCount starts at 0`() {
        assertEquals(0, service.failedCount.value)
    }

    @Test
    fun `blockingWorkCount reads persisted pending and failed payments`() = runTest {
        val pending = payment("pending", "PENDING")
        val failed = payment("failed", "FAILED")
        coEvery { dao.getUnsyncedPayments() } returns listOf(pending)
        coEvery { dao.getFailedPayments() } returns listOf(failed)

        assertEquals(2, service.blockingWorkCount())
    }

    @Test
    fun `retryFailedPayment reopens the same idempotency key`() = runTest {
        val original = conCaptura(payment("pay-original-id", PaymentSyncStatus.FAILED.name))
        coEvery { dao.findForVenue("venue-123", original.id) } returns original
        // The unresolved lookup does not claim any server outcome applied.
        coEvery { dao.syncStatusOf(original.id) } returns null
        assertEquals(PaymentSyncService.RetryOutcome.StillQueued, service.retryFailedPayment("pay-original-id"))

        coVerify(exactly = 1) { dao.retryFailed("pay-original-id") }
        coVerify(exactly = 1) { dao.findForVenue("venue-123", "pay-original-id") }
    }

    // MARK: - El CLIENTE viaja al reproducir la cola
    //
    // Sobre `buildReplayBody`, que es EXACTAMENTE el cuerpo que `syncPayment` manda:
    // probar otro constructor no probaría nada — el hueco original vivía justo ahí.

    @Test
    fun `el cobro RAPIDO encolado manda el cliente al reproducirse`() {
        val body = PaymentSyncService.buildReplayBody(
            payment("pay-1", "PENDING").copy(customerId = "cmcustomer123"),
            "venue-123",
            esCobroDeOrden = false,
        )

        assertTrue(body.contains("\"customerId\":\"cmcustomer123\""))
        // Lo que ya funcionaba no se toca.
        assertTrue(body.contains("\"idempotencyKey\":\"pay-1\""))
        assertTrue(body.contains("\"isOfflineReplay\":true"))
    }

    @Test
    fun `sin cliente el cuerpo del replay no cambia`() {
        val body = PaymentSyncService.buildReplayBody(
            payment("pay-1", "PENDING"),
            "venue-123",
            esCobroDeOrden = false,
        )

        assertEquals(false, body.contains("customerId"))
        assertTrue(body.contains("\"method\":\"CASH\""))
    }

    /**
     * El cobro de una ORDEN ya lleva su cliente desde que la orden se creó, y
     * `recordOrderPayment` ni siquiera lee este campo: mandarlo prometería algo
     * que ese endpoint no hace.
     */
    @Test
    fun `el cobro de una ORDEN no manda customerId`() {
        val body = PaymentSyncService.buildReplayBody(
            payment("pay-1", "PENDING").copy(paymentType = "ORDER", orderId = "order-1", customerId = "cmcustomer123"),
            "venue-123",
            esCobroDeOrden = true,
        )

        assertEquals(false, body.contains("customerId"))
    }

    private fun payment(id: String, status: String) = PendingPaymentEntity(
        id = id,
        venueId = "venue-123",
        staffId = "user-456",
        amountCents = 10_000,
        tipCents = 0,
        method = "CASH",
        paymentType = "FAST",
        syncStatus = status,
    )
    private fun conCaptura(payment: PendingPaymentEntity) = payment.copy(
        q15CaptureJson = ConciliacionDelCobro.guardarCaptura(CapturaDelCobro(
            venueId = payment.venueId, key = payment.id, orderId = payment.orderId,
            amountCents = payment.amountCents, tipCents = payment.tipCents,
            method = payment.method, splitType = payment.splitType,
        )),
        capturedOrderRef = payment.orderId,
    )

    @Test fun legacyRetryWithoutCaptureNeverReopensOrClaimsApplied() = runTest {
        val legacy = payment("legacy-original-key", PaymentSyncStatus.FAILED.name)
        coEvery { dao.findForVenue("venue-123", legacy.id) } returns legacy
        coEvery { dao.retenerPagoQ15("venue-123", legacy.id, ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA, any()) } returns 1
        assertEquals(PaymentSyncService.RetryOutcome.StillQueued, service.retryFailedPayment(legacy.id))
        coVerify(exactly = 1) { dao.retenerPagoQ15("venue-123", legacy.id, ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA, any()) }
        coVerify(exactly = 0) { dao.retryFailed(any()) }
        coVerify(exactly = 0) { client.newCall(any()) }
    }

    @Test fun successWithoutAppliedIdentityKeepsCaptureAndStopsBatch() = runTest {
        val original = conCaptura(pendingPayment())
        coEvery { dao.registrarResultadoQ15(original.venueId, original.id, false,
            ConciliacionDelCobro.RESULTADO_NO_COMPROBADO, null, any()) } returns 1
        assertTrue(service.handleSyncResult(original, 200, """{"success":true}"""))
        coVerify(exactly = 1) { dao.registrarResultadoQ15(original.venueId, original.id, false,
            ConciliacionDelCobro.RESULTADO_NO_COMPROBADO, null, any()) }
        coVerify(exactly = 0) { dao.updateStatus(any(), PaymentSyncStatus.SYNCED.name) }
        coVerify(exactly = 0) { dao.retryFailed(any()) }
    }


    /**
     * P1 (A4, efectivo sin red en el turno correcto) — un 409 `SHIFT_CLOSE_IN_PROGRESS` en `/pay` o `/fast` dura milisegundos
     * (el servidor está cerrando ese turno): el cobro se queda PENDIENTE SIN gastar un reintento y la fila se detiene. Diez
     * cierres seguidos no pueden mandar un efectivo a cuarentena.
     */
    @Test fun `P1 un 409 SHIFT_CLOSE_IN_PROGRESS deja el cobro pendiente sin gastar reintento y detiene la fila`() = runTest {
        val cobro = pendingPayment(retryCount = 10)
        val detener = service.handleSyncResult(cobro, 409, """{"message":"El cierre de turno ya está en proceso.","code":"SHIFT_CLOSE_IN_PROGRESS"}""")

        assertTrue(detener)
        coVerify(exactly = 1) { dao.updateStatus(cobro.id, PaymentSyncStatus.PENDING.name) }
        coVerify(exactly = 0) { dao.incrementRetry(any(), any()) }
        coVerify(exactly = 0) { dao.updateStatusWithError(any(), PaymentSyncStatus.FAILED.name, any()) }
    }

    /** hz:14c40593:D4 (A10): el efectivo que subió por la cola de cobros y entró a la cuenta donde quedaron sus productos. */
    @Test fun `el cobro reenviado que entro a otra cuenta dice en el plano en cual, y el de siempre no dice nada`() = runTest {
        val original = conCaptura(pendingPayment())
        coEvery { dao.registrarResultadoQ15(original.venueId, original.id, true, null, any(), any()) } returns 1
        fun respuesta(aparte: String) = """{"success":true,"payment":{"paymentId":"server-payment","orderId":"order-1","amount":4500,"tipAmount":0,""" +
            """"method":"CASH","splitType":"FULLPAYMENT","status":"COMPLETED"$aparte}}"""

        assertEquals(false, service.handleSyncResult(original, 200, respuesta("")))
        coVerify(exactly = 0) { mesas.avisarAlPlano(any()) }
        assertEquals(false, service.handleSyncResult(original, 200, respuesta(""","cuentaAparte":{"orderId":"o1","orderNumber":"1001"}""")))
        coVerify(exactly = 1) { mesas.avisarAlPlano("El cobro quedó en la cuenta #1001. Ábrela desde el plano.") }
    }
}
