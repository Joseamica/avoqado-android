package com.avoqado.pos.onlineorders

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.sello
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.ResultadoImpresion
import com.avoqado.pos.onlineorders.domain.AccionResultado
import com.avoqado.pos.onlineorders.domain.ConfirmacionDeComanda
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.ReclamoDeImpresion
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.domain.dijoQueNo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import com.avoqado.pos.onlineorders.domain.ClienteDelFolio
import com.avoqado.pos.onlineorders.domain.PrecioDeRenglon
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import com.avoqado.pos.onlineorders.domain.ResultadoCancelarGuardado
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlegoPagado
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Las rutas de «Pedidos en línea» contra un servidor HTTP de verdad (MockWebServer). Contrato: inbox.service.ts y el controlador móvil. */
class OnlineOrdersRepositoryTest {

    private val server = MockWebServer()
    private val secureStorage = mockk<SecureStorage>()
    /** El caché del aparato, en memoria: lo que `save` guarda lo devuelve `load` (como `cached_payloads`). */
    private val guardado = mutableMapOf<String, String>()
    private val cache = mockk<PayloadCache>().also { c ->
        coEvery { c.save(any(), any(), any()) } answers { guardado["${firstArg<String>()}|${secondArg<String>()}"] = thirdArg() }
        coEvery { c.load(any(), any()) } answers { guardado["${firstArg<String>()}|${secondArg<String>()}"]?.let { PayloadCache.Cached(it, 0L) } }
    }
    private lateinit var repo: OnlineOrdersRepository

    @Before
    fun arrancar() {
        server.start()
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString().trimEnd('/'))
        every { secureStorage.venueId } returns "v1"
        every { secureStorage.accessToken } returns "tok"
        repo = OnlineOrdersRepository(secureStorage, OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).retryOnConnectionFailure(false).build(), cache)
    }

    @After
    fun apagar() {
        System.clearProperty("avoqado.test.baseUrl")
        runCatching { server.shutdown() }
    }

    private fun pedido(status: String = "PENDING_ACCEPTANCE", total: String = "185.50", remaining: String = "185.50") =
        """{"orderId":"o1","onlineOrderId":"oo1","orderNumber":"W-101","status":"$status","paymentMode":"PAY_AT_PICKUP",
        "customerName":"Ana","customerPhone":null,"note":null,"createdAt":"2026-10-21T12:00:00.000Z",
        "acceptDeadlineAt":"2026-10-21T12:05:00.000Z","estimatedReadyAt":null,"total":$total,"remaining":$remaining,
        "paymentStatus":"PENDING","needsPrint":true,
        "items":[{"productId":"p1","categoryId":null,"name":"Taco","quantity":2,"note":"sin cebolla","modifiers":[{"name":"Queso","quantity":1}]},
        {"productId":null,"creditPackId":"pack-1","categoryId":null,"name":"5 clases","quantity":1,"note":null,"modifiers":[]}]}"""

    private fun bandeja(orders: String = pedido(), store: String = """{"status":"OPEN"}""", extra: String = "") =
        """{"success":true,"data":{"serverTime":"2026-10-21T12:00:30.000Z","counts":{"pending":3,"active":2,"done":7,"accepted":1,"ready":1},
        "orders":[$orders],"truncated":false,"nextCursor":null$extra,"store":$store}}"""

    /** hz:a5bfc2b4:D1: con la sesión de recepción el SERVIDOR niega el reclamo. No lo sacó otra caja: su papel no sale y hay que decirlo. */
    @Test
    fun `P1 un 403 al reclamar la comanda de uno adelantado aqui termina en el aviso de que no salio`() = runTest {
        var ahora = 0L
        val impresion = ImpresionDePedidoEnLinea(repo, { true }, { "v1" }, { _, _, _, _, _, _ -> error("sin reclamo no hay papel") }, relojMonotono = { ahora })
        server.enqueue(MockResponse().setBody(bandeja(pedido(status = "ACCEPTED", remaining = "0"))))
        val adelantado = repo.inbox("all", comoBandeja = true).getOrThrow().orders.single()
        impresion.adelantadoAqui(adelantado)
        impresion.revisarAdelantados(setOf("o1"))

        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"Forbidden","message":"Permission 'orders:update' required"}"""))
        assertEquals("para la app es lo mismo que si lo hubiera ganado otra", ResultadoImpresion.OtroAparato, impresion.imprimirSiToca(adelantado, "dev-9"))
        ahora += 45_000
        impresion.revisarAdelantados(setOf("o1")) // el SERVIDOR la sigue pidiendo: nadie la sacó
        assertEquals(listOf("W-101" to emptyList<String>()), impresion.incompletas.value.map { it.pedido.orderNumber to it.faltan })
    }

    private fun conflicto(status: String) =
        MockResponse().setResponseCode(409).setBody("""{"success":false,"code":"ORDER_STATE_CHANGED","status":"$status","error":"cambió"}""")

    @Test
    fun `parses inbox pesos to exact cents`() = runTest {
        // Con Double*100, 185.5 salta bien pero 0.29 -> 28; se usa la cadena decimal exacta.
        server.enqueue(MockResponse().setBody(bandeja(pedido(total = "185.50", remaining = "0.29"))))
        val inbox = repo.inbox("all", comoBandeja = true).getOrThrow()
        val o = inbox.orders.single()
        assertEquals(18550L, o.totalCents)
        assertEquals(29L, o.remainingCents)
        val taco = o.items.first()
        assertEquals("Taco", taco.name)
        assertEquals("Queso", taco.modifiers.single().name)
        assertNull(taco.categoryId)
        // hz:3a184f5b:D7: un paquete de clases se reconoce por `creditPackId`; un producto no lo trae.
        assertNull(taco.creditPackId)
        assertEquals("pack-1", o.items.last().creditPackId)
        assertTrue(o.needsPrint)
        assertEquals(OnlineOrderStatus.PENDING_ACCEPTANCE, o.status)
        assertEquals(3, inbox.pending); assertEquals(2, inbox.active); assertEquals(7, inbox.done)
        assertFalse(inbox.storeOff)
    }

    @Test
    fun `exact money conversion including E-notation`() = runTest {
        server.enqueue(MockResponse().setBody(bandeja(
            pedido(total = "0.10", remaining = "185.5") + "," + pedido(total = "12345678.9", remaining = "0"))))
        val (a, b) = repo.inbox("all", true).getOrThrow().orders
        assertEquals(10L, a.totalCents); assertEquals(18550L, a.remainingCents)
        assertEquals(1234567890L, b.totalCents); assertEquals(0L, b.remainingCents)
    }

    @Test
    fun `a malformed order is skipped and the rest of the inbox survives`() = runTest {
        val sinId = pedido().replace("\"orderId\":\"o1\",", "")
        val malaFecha = pedido().replace("2026-10-21T12:00:00.000Z", "ayer")
        server.enqueue(MockResponse().setBody(bandeja(sinId + "," + pedido() + "," + malaFecha)))
        val inbox = repo.inbox("pending", true).getOrThrow()
        assertEquals(1, inbox.orders.size)
        assertEquals("o1", inbox.orders.single().orderId)
        assertEquals(3, inbox.pending); assertEquals(2, inbox.active)
    }

    @Test
    fun `unknown status maps to UNKNOWN`() = runTest {
        assertEquals(OnlineOrderStatus.UNKNOWN, OnlineOrderStatus.from("ALGO_NUEVO"))
        assertEquals(OnlineOrderStatus.UNKNOWN, OnlineOrderStatus.from(null))
        assertEquals(OnlineOrderStatus.READY, OnlineOrderStatus.from("READY"))
        server.enqueue(MockResponse().setBody(bandeja(pedido(status = "ALGO_NUEVO"))))
        assertEquals(OnlineOrderStatus.UNKNOWN, repo.inbox("all", true).getOrThrow().orders.single().status)
    }

    @Test
    fun `tray header only when comoBandeja`() = runTest {
        server.enqueue(MockResponse().setBody(bandeja()))
        server.enqueue(MockResponse().setBody(bandeja()))
        repo.inbox("all", comoBandeja = true).getOrThrow()
        repo.inbox("all", comoBandeja = false).getOrThrow()
        assertEquals("1", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-online-orders-tray"))
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-online-orders-tray"))
    }

    @Test
    fun `background header always on inbox`() = runTest {
        server.enqueue(MockResponse().setBody(bandeja()))
        server.enqueue(MockResponse().setBody(bandeja()))
        repo.inbox("pending", comoBandeja = false).getOrThrow()
        repo.inbox("pending", comoBandeja = true).getOrThrow()
        val a = server.takeRequest(1, TimeUnit.SECONDS)!!
        val b = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("1", a.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        assertEquals("1", b.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
        assertEquals("/api/v1/mobile/venues/v1/online-orders/inbox", a.requestUrl!!.encodedPath)
        assertEquals("pending", a.requestUrl!!.queryParameter("status"))
    }

    @Test
    fun `status pending response still carries pending and active counts`() = runTest {
        server.enqueue(MockResponse().setBody(bandeja(orders = "")))
        val inbox = repo.inbox("pending", comoBandeja = false).getOrThrow()
        assertEquals(3, inbox.pending); assertEquals(2, inbox.active)
    }

    @Test
    fun `D662 autoPaused comes from store autoPausedAt and an old server without it is not paused`() = runTest {
        server.enqueue(MockResponse().setBody(bandeja(store = """{"status":"PAUSED","reason":"MANUAL_PAUSE","autoPausedAt":"2026-11-18T20:00:00.000Z"}""")))
        assertEquals(true, repo.inbox("pending", true).getOrThrow().autoPaused)
        server.enqueue(MockResponse().setBody(bandeja(store = """{"status":"PAUSED","reason":"MANUAL_PAUSE","autoPausedAt":null}""")))
        assertEquals(false, repo.inbox("pending", true).getOrThrow().autoPaused)
        server.enqueue(MockResponse().setBody(bandeja(store = """{"status":"OPEN"}""")))
        assertEquals(false, repo.inbox("pending", true).getOrThrow().autoPaused)        // Codex p2-r7 #3: el SERVIDOR no pudo leer el estado (`store: null`): no se sabe, y la caja conserva lo último.
        server.enqueue(MockResponse().setBody(bandeja(store = "null")))
        assertEquals(null, repo.inbox("pending", true).getOrThrow().autoPaused)
    }

    @Test
    fun `D662 Reanudar with the manager pause still on says so instead of resumed`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"pausedUntil":null,"manualPause":true}}"""))
        assertEquals(AccionResultado.Error(TextosPedidosEnLinea.SIGUE_PAUSA_DEL_GERENTE), repo.pause(null))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"pausedUntil":null,"manualPause":false}}"""))
        assertEquals(AccionResultado.Hecho, repo.pause(null))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"pausedUntil":"2026-11-18T20:15:00.000Z","manualPause":true}}"""))
        assertEquals("pausar 15 min no es «reanudar»: no cambia", AccionResultado.Hecho, repo.pause(15))
    }

    @Test
    fun `storeOff is true only when the store is disabled`() = runTest {
        server.enqueue(MockResponse().setBody(bandeja(store = """{"status":"DISABLED","reason":"NOT_ENABLED"}""")))
        assertTrue(repo.inbox("pending", false).getOrThrow().storeOff)
        server.enqueue(MockResponse().setBody(bandeja(store = """{"status":"OFFLINE","reason":"NO_DEVICE"}""")))
        assertFalse(repo.inbox("pending", false).getOrThrow().storeOff)
        server.enqueue(MockResponse().setBody(bandeja(store = "null")))
        assertFalse(repo.inbox("pending", false).getOrThrow().storeOff)
    }

    @Test
    fun `409 ORDER_STATE_CHANGED with wanted status is Hecho`() = runTest {
        server.enqueue(conflicto("ACCEPTED"))
        assertEquals(AccionResultado.Hecho, repo.accept("o1", 15))
        server.enqueue(conflicto("REJECTED"))
        assertEquals(AccionResultado.Hecho, repo.reject("o1", "CLOSED", null))
        server.enqueue(conflicto("READY"))
        assertEquals(AccionResultado.Hecho, repo.ready("o1"))
        server.enqueue(conflicto("COMPLETED"))
        assertEquals(AccionResultado.Hecho, repo.delivered("o1"))
        server.enqueue(conflicto("CANCELLED_BY_STAFF"))
        assertEquals(AccionResultado.Hecho, repo.cancel("o1"))
    }

    @Test
    fun `409 with other status is YaNoDisponible`() = runTest {
        server.enqueue(conflicto("EXPIRED"))
        assertEquals(AccionResultado.YaNoDisponible(OnlineOrderStatus.EXPIRED), repo.accept("o1", 15))
    }

    @Test
    fun `other 409 codes are Error with the server message`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"success":false,"code":"PAYMENT_REQUIRED","error":"Cobra el pedido antes de entregarlo."}"""))
        val r = repo.delivered("o1")
        assertEquals(AccionResultado.Error("Cobra el pedido antes de entregarlo."), r)
    }

    // hz:b81d3c03:D2: el 403 del permiso trae `error: "Forbidden"` y `message: "Permission '…' required"`; la franja los pintaba crudos en inglés.
    @Test
    fun `403 por permiso se dice en español y nombra la accion, nunca Forbidden`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"Forbidden","message":"Permission 'payments:create' required"}"""))
        assertEquals(
            AccionResultado.Error("No tienes permiso para hacer esto. Pídele a un administrador que te active «cobrar»."),
            repo.accept("o1", 15),
        )
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"Forbidden"}"""))
        assertEquals(AccionResultado.Error("No tienes permiso para hacer esto."), repo.ready("o1"))
    }

    @Test
    fun `card order fields are read and an old server without them parses as null`() = runTest {
        val tarjeta = pedido().replace("\"paymentMode\":\"PAY_AT_PICKUP\"", "\"paymentMode\":\"CARD_ONLINE\",\"cardStatus\":\"CONFIRMING\"," +
            "\"card\":{\"status\":\"CAPTURED\",\"amount\":185.5,\"capturedAmount\":185.5,\"authorizedAt\":null,\"capturedAt\":null},\"rejectReason\":\"PAYMENT_FAILED\"")
        server.enqueue(MockResponse().setBody(bandeja(tarjeta + "," + pedido())))
        val (a, b) = repo.inbox("all", true).getOrThrow().orders
        assertEquals("CARD_ONLINE", a.paymentMode)
        assertEquals("CONFIRMING", a.cardStatus)
        assertEquals("CAPTURED", a.cardChargeStatus)
        assertEquals("PAYMENT_FAILED", a.rejectReason)
        assertNull(b.cardStatus); assertNull(b.cardChargeStatus); assertNull(b.rejectReason)
    }

    @Test
    fun `409 ONLINE_ORDER_CONFIRMING_PAYMENT is ConfirmandoPago with the server text`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"success":false,"code":"ONLINE_ORDER_CONFIRMING_PAYMENT","error":"El banco aún confirma el pago."}"""))
        assertEquals(AccionResultado.ConfirmandoPago("El banco aún confirma el pago."), repo.accept("o1", 15))
    }

    @Test
    fun `409 ONLINE_ORDER_PAID_BY_CARD is an Error with the server text`() = runTest {
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"success":false,"code":"ONLINE_ORDER_PAID_BY_CARD","message":"Ya se pagó con tarjeta."}"""))
        assertEquals(AccionResultado.Error("Ya se pagó con tarjeta."), repo.delivered("o1"))
    }

    @Test
    fun `IOException is SinConexion`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(AccionResultado.SinConexion, repo.ready("o1"))
        server.shutdown()
        assertTrue(repo.inbox("all", true).exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun `accept reject and pause send the expected bodies`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{}}"""))
        assertEquals(AccionResultado.Hecho, repo.accept("o1", 20))
        assertEquals(AccionResultado.Hecho, repo.reject("o1", "TOO_BUSY", "  "))
        assertEquals(AccionResultado.Hecho, repo.pause(30))
        assertEquals(AccionResultado.Hecho, repo.pause(null))
        val a = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/online-orders/o1/accept", a.requestUrl!!.encodedPath)
        assertEquals(20, JSONObject(a.body.readUtf8()).getInt("estimatedMinutes"))
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        val rb = JSONObject(r.body.readUtf8())
        assertEquals("TOO_BUSY", rb.getString("reason")); assertFalse(rb.has("note"))
        val p = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/online-orders/pause", p.requestUrl!!.encodedPath)
        assertEquals(30, JSONObject(p.body.readUtf8()).getInt("minutes"))
        val p2 = JSONObject(server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
        assertTrue(p2.has("minutes") && p2.isNull("minutes"))
    }

    @Test
    fun `print routes send x-device-id`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"claimed":true}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"ok":false}}"""))
        assertTrue(repo.reclamarComanda("o1", "dev-9").reclamado)
        assertEquals(false, repo.confirmPrint("o1", "dev-9"))
        val c = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/online-orders/o1/print/claim", c.requestUrl!!.encodedPath)
        assertEquals("dev-9", c.getHeader("x-device-id"))
        val k = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/online-orders/o1/print/confirm", k.requestUrl!!.encodedPath)
        assertEquals("dev-9", k.getHeader("x-device-id"))
    }

    @Test
    fun `opening sends abrirPagadoEnLinea true`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{}}"""))
        assertEquals(AccionResultado.Hecho, repo.abrirPagadoEnLinea("o1"))
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertEquals("/api/v1/mobile/venues/v1/online-orders/o1/accept", r.requestUrl!!.encodedPath)
        // El cuerpo es EXACTAMENTE la apertura explícita del contrato (task-3b-report, «Contract»): nada de minutos.
        assertEquals("""{"abrirPagadoEnLinea":true}""", r.body.readUtf8())
        // La caja explica su propio error (nunca el PIN del gerente por un 403).
        assertEquals("1", r.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))

        // Otra caja ya lo abrió (STALE con el pedido ACCEPTED): para esta caja es hecho, sin error.
        server.enqueue(conflicto("ACCEPTED"))
        assertEquals(AccionResultado.Hecho, repo.abrirPagadoEnLinea("o1"))
        // El banco lo está cobrando por otra caja: no es error, es «confirmando».
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"success":false,"code":"ONLINE_ORDER_CONFIRMING_PAYMENT","error":"Se está confirmando el pago"}"""))
        assertTrue(repo.abrirPagadoEnLinea("o1") is AccionResultado.ConfirmandoPago)
        // Nadie lo abrió a tiempo y se liberó: ya no está disponible.
        server.enqueue(conflicto("EXPIRED"))
        assertEquals(AccionResultado.YaNoDisponible(OnlineOrderStatus.EXPIRED), repo.abrirPagadoEnLinea("o1"))
        // Sin red a media llamada: no se encola (es un cobro con tarjeta). DISCONNECT_AFTER_REQUEST y no AT_START: esta petición reusa la
        // conexión de las anteriores y MockWebServer sólo mira AT_START al aceptar una conexión nueva.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(AccionResultado.SinConexion, repo.abrirPagadoEnLinea("o1"))
    }

    @Test
    fun `P1 opening a paid online order reads a 502 503 504 and any 2xx exactly as today`() = runTest {
        // Permisos 4e-1 (hz:1c2e2347:D7): «Abrir y cobrar» no cambia en 4e-1: un 5xx de pasarela sigue siendo el error de hoy.
        for (codigo in 502..504) {
            server.enqueue(MockResponse().setResponseCode(codigo).setBody("<html>bad gateway</html>"))
            assertEquals(AccionResultado.Error("Error del servidor ($codigo)"), repo.abrirPagadoEnLinea("o1"))
        }
        // Y todo 2xx es hecho, aunque traiga `aplicadoAqui` con otro estado (eso es del reenvío con PIN, que esta acción no manda).
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"status":"COMPLETED","aplicadoAqui":true}}"""))
        assertEquals(AccionResultado.Hecho, repo.abrirPagadoEnLinea("o1"))
    }

    @Test
    fun `Ruling 14 one order is read through the mobile route with its items`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":${pedido(status = "COMPLETED", remaining = "0")}}"""))
        val o = repo.pedidoEnLinea("o1").getOrThrow()
        assertEquals("o1", o.orderId)
        assertEquals(OnlineOrderStatus.COMPLETED, o.status)
        assertEquals("Taco", o.items.first().name)
        assertTrue(o.needsPrint)
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", r.method)
        assertEquals("/api/v1/mobile/venues/v1/online-orders/o1", r.requestUrl!!.encodedPath)
        // 404 «no es un pedido en línea»: falla, nunca un pedido inventado.
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"success":false,"error":"Esta cuenta no es un pedido en línea."}"""))
        assertTrue(repo.pedidoEnLinea("o9").isFailure)
    }

    @Test
    fun `Ruling 9 the print claim reads posibleRepetida`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"claimed":true,"posibleRepetida":true}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"claimed":true}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"claimed":false}}"""))
        assertEquals(ReclamoDeImpresion(true, posibleRepetida = true), repo.reclamarComanda("o1", "dev-9"))
        assertEquals(ReclamoDeImpresion(true, posibleRepetida = false), repo.reclamarComanda("o1", "dev-9"))
        assertEquals(ReclamoDeImpresion(false), repo.reclamarComanda("o1", "dev-9"))
        assertEquals("dev-9", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-device-id"))
    }

    @Test
    fun `print failure is false never a throw`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        assertFalse(repo.reclamarComanda("o1", "dev-9").reclamado)
    }

    @Test
    fun `keeps truncated and nextCursor and sends the cursor`() = runTest {
        server.enqueue(MockResponse().setBody(
            bandeja().replace("\"truncated\":false", "\"truncated\":true").replace("\"nextCursor\":null", "\"nextCursor\":\"2026-10-21T11:00:00.000Z_abc\"")))
        val inbox = repo.inbox("active", true, cursor = "2026-10-21T12:00:00.000Z_zzz").getOrThrow()
        assertTrue(inbox.truncated)
        assertEquals("2026-10-21T11:00:00.000Z_abc", inbox.nextCursor)
        assertEquals("2026-10-21T12:00:00.000Z_zzz", server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!.queryParameter("cursor"))
    }

    @Test
    fun `saldoDelPedido reads preBillBalance remainingBalanceCents from the order detail`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"order":{"id":"o1","preBillBalance":{"orderTotalCents":20000,"totalPaidCents":5000,"remainingBalanceCents":15000,"tipAmountCents":0}}}"""))
        assertEquals(15000L, repo.saldoDelPedido("o1").getOrThrow().saldoCents)
        val pedida = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/orders/o1", pedida.requestUrl!!.encodedPath)
        // 🔴 DINERO (PR #53): un 403 con PIN de gerente no se espera DENTRO de la llamada de 8 s; si no, muere como `IOException`
        // y «Cobrar» lo toma por «sin red» y cobra el saldo viejo de la bandeja.
        assertEquals("1", pedida.getHeader(ForbiddenInterceptor.FAIL_FAST_HEADER))
    }

    @Test
    fun `PlanManager maps ONLINE_ORDERING to PRO`() {
        assertEquals(PlanTier.PRO, PlanManager.FEATURE_REQUIRED_TIER["ONLINE_ORDERING"])
    }

    // MARK: - Rappi 2b: «Rappi · por cobrar»

    private fun porCobrar(extra: String = "", fila: String = filaPorCobrar(), total: Int = 1, truncated: Boolean = false, cursor: String? = null) =
        """{"success":true,"data":{"orders":[$fila$extra],"total":$total,"truncated":$truncated,"nextCursor":${cursor?.let { "\"$it\"" } ?: "null"}}}"""

    private fun filaPorCobrar(id: String = "o9") =
        """{"orderId":"$id","orderNumber":"881655210","provider":"RAPPI","status":"CONFIRMED","kitchenStatus":"PENDING","customerName":"Ana",
        "createdAt":"2026-10-23T18:00:00.000Z","remainingBalanceCents":20500,"saleCents":17500,"tipCents":2000,"thirdPartyCents":1000,"thirdPartyLabel":"Rappi"}"""

    @Test
    fun `porCobrar reads the delivery cash list in cents with its breakdown`() = runTest {
        server.enqueue(MockResponse().setBody(porCobrar()))
        val lista = repo.porCobrar().getOrThrow()
        val p = lista.pedidos.single()
        assertEquals("o9", p.orderId); assertEquals("881655210", p.orderNumber); assertEquals("Ana", p.customerName)
        assertEquals(20500L, p.remainingBalanceCents); assertEquals(17500L, p.saleCents); assertEquals(2000L, p.tipCents)
        assertEquals(1000L, p.thirdPartyCents); assertEquals("Rappi", p.thirdPartyLabel)
        assertEquals(1, lista.total); assertFalse(lista.truncated); assertNull(lista.nextCursor); assertTrue(lista.disponible)
        assertEquals("/api/v1/mobile/venues/v1/online-orders/delivery-cash", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
    }

    @Test
    fun `porCobrar skips a malformed row and keeps the rest`() = runTest {
        val sinSaldo = filaPorCobrar("o8").replace("\"remainingBalanceCents\":20500,", "")
        server.enqueue(MockResponse().setBody(porCobrar(extra = ",$sinSaldo", total = 2)))
        assertEquals(listOf("o9"), repo.porCobrar().getOrThrow().pedidos.map { it.orderId })
    }

    @Test
    fun `porCobrar sends the cursor and keeps truncated and nextCursor`() = runTest {
        server.enqueue(MockResponse().setBody(porCobrar(total = 60, truncated = true, cursor = "abc")))
        server.enqueue(MockResponse().setBody(porCobrar(total = 60)))
        val primera = repo.porCobrar().getOrThrow()
        assertTrue(primera.truncated); assertEquals("abc", primera.nextCursor); assertEquals(60, primera.total)
        repo.porCobrar(cursor = primera.nextCursor).getOrThrow()
        server.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("/api/v1/mobile/venues/v1/online-orders/delivery-cash?cursor=abc", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
    }

    @Test
    fun `porCobrar on an old server or without permission is not available, without error`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"success":false,"error":"Not found"}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"success":false,"error":"Forbidden"}"""))
        for (i in 0..1) {
            val lista = repo.porCobrar().getOrThrow()
            assertFalse(lista.disponible); assertTrue(lista.pedidos.isEmpty())
        }
    }

    @Test
    fun `porCobrar saves page one in the device and a network failure keeps it`() = runTest {
        server.enqueue(MockResponse().setBody(porCobrar()))
        repo.porCobrar().getOrThrow()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(repo.porCobrar().isFailure)
        assertEquals(listOf("o9"), repo.porCobrarGuardado()!!.pedidos.map { it.orderId })
    }

    @Test
    fun `porCobrar does not overwrite the saved list with a later page`() = runTest {
        server.enqueue(MockResponse().setBody(porCobrar()))
        server.enqueue(MockResponse().setBody(porCobrar(fila = filaPorCobrar("o7"))))
        repo.porCobrar().getOrThrow()
        repo.porCobrar(cursor = "abc").getOrThrow()
        assertEquals(listOf("o9"), repo.porCobrarGuardado()!!.pedidos.map { it.orderId })
    }

    @Test
    fun `porCobrarGuardado is null when nothing was ever saved`() = runTest {
        assertNull(repo.porCobrarGuardado())
    }

    // MARK: - D4 (28-oct): el precio de cada producto, sólo para «Ver productos»

    private fun detalle(saldo: Int, items: String, pagado: Int = 0) =
        """{"success":true,"order":{"id":"o1","preBillBalance":{"orderTotalCents":${saldo + pagado},"totalPaidCents":$pagado,"remainingBalanceCents":$saldo,"tipAmountCents":0},"items":[$items]}}"""

    @Test
    fun `D2 saldoDelPedido trae a la clienta ligada - sin nombre lo dice, y sin id no hay clienta`() = runTest {
        suspend fun leer(campos: String) = run {
            server.enqueue(MockResponse().setBody(detalle(10000, "").replace(""""id":"o1",""", """"id":"o1",$campos""")))
            repo.saldoDelPedido("o1").getOrThrow().cliente
        }
        assertEquals(ClienteDelFolio("c1", "Ana López"), leer(""""customerId":"c1","customerDisplayName":"Ana López","""))
        assertEquals(ClienteDelFolio("c1", "Cliente sin nombre"), leer(""""customerId":"c1","customerDisplayName":null,"""))
        assertNull("la etiqueta no es una clienta", leer(""""customerId":null,"customerName":"Ana","""))
        assertNull("un SERVIDOR que no lo manda", leer(""))
    }

    @Test
    fun `saldoDelPedido trae el precio de cada producto`() = runTest {
        server.enqueue(MockResponse().setBody(detalle(10850,
            """{"productName":"Tacos de Pollo","quantity":2,"unitPrice":39.5,"total":79,"weightQuantity":null,"notes":"sin cebolla","modifiers":[]},""" +
            """{"productName":"Agua de Jamaica","quantity":1,"unitPrice":25,"total":29.5,"weightQuantity":null,"notes":null,"modifiers":[{"name":"Grande","price":4.5}]}""")))
        val leido = repo.saldoDelPedido("o1").getOrThrow()
        assertEquals(10850L, leido.saldoCents)
        assertEquals(
            listOf(PrecioDeRenglon("Tacos de Pollo", 2, 7900, "sin cebolla"), PrecioDeRenglon("Agua de Jamaica", 1, 2950, null, listOf("Grande"))),
            leido.precios,
        )
    }

    @Test
    fun `D13 saldoDelPedido trae los ids de los pagos COMPLETADOS de la misma respuesta - y null si no viene la lista`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"success":true,"order":{"id":"o1","preBillBalance":{"orderTotalCents":13400,"totalPaidCents":3500,"remainingBalanceCents":9900,""" +
                """"tipAmountCents":0},"items":[],"payments":[{"id":"p-ok","status":"COMPLETED","amount":35},""" +
                """{"id":"p-falla","status":"FAILED","amount":10}]}}"""))
        assertEquals(setOf("p-ok"), repo.saldoDelPedido("o1").getOrThrow().pagos)

        server.enqueue(MockResponse().setBody(detalle(10000, """{"productName":"A","quantity":1,"total":100,"weightQuantity":null}""")))
        assertNull("sin lista no se inventa una vacía", repo.saldoDelPedido("o1").getOrThrow().pagos)
    }

    @Test
    fun `saldoDelPedido con un abono previo no trae precios aunque cuadren`() = runTest {
        // Codex r2 #2: cargo por servicio de $20 y abono de $20 dejan el saldo igual a los productos por casualidad.
        server.enqueue(MockResponse().setBody(detalle(10000, """{"productName":"A","quantity":1,"total":100,"weightQuantity":null}""", pagado = 2000)))
        val leido = repo.saldoDelPedido("o1").getOrThrow()
        assertEquals(10000L, leido.saldoCents)
        assertNull(leido.precios)
    }

    @Test
    fun `saldoDelPedido sin el total de un producto no inventa un cero y el saldo sale igual`() = runTest {
        // Codex r1 #3: un `total` ausente se leía como $0 y un renglón gratis cuadraba la suma.
        server.enqueue(MockResponse().setBody(detalle(10000,
            """{"productName":"A","quantity":1,"total":100,"weightQuantity":null},{"productName":"B","quantity":1,"weightQuantity":null}""")))
        val leido = repo.saldoDelPedido("o1").getOrThrow()
        assertEquals(10000L, leido.saldoCents)
        assertNull(leido.precios)
    }

    @Test
    fun `saldoDelPedido con un producto ilegible sigue dando el saldo`() = runTest {
        server.enqueue(MockResponse().setBody(detalle(7900, """{"quantity":"x"}""")))
        val leido = repo.saldoDelPedido("o1").getOrThrow()
        assertEquals(7900L, leido.saldoCents)
        assertNull(leido.precios)
    }

    // MARK: - Ronda 2 (Codex r1)

    /** R2-3 (Ruling 37): el reclamo dice que esta caja imprime «POSIBLE REPETIDA»; con un SERVIDOR viejo la cabecera se ignora. */
    @Test
    fun `R2-3 the print claim says this register prints the POSIBLE REPETIDA mark`() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"claimed":true}}"""))
        repo.reclamarComanda("o1", "dev-9")
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/online-orders/o1/print/claim", r.requestUrl!!.encodedPath)
        assertEquals("1", r.getHeader("x-online-orders-card-alert"))
        assertEquals("dev-9", r.getHeader("x-device-id"))
    }

    /** R2-2 (Ruling 36): las tres marcas del pedido (task-4-report, «Contract»); un SERVIDOR viejo no las manda. */
    @Test
    fun `R2-2 reads the refund and not picked up marks of an order`() = runTest {
        val conMarcas = pedido(status = "COMPLETED", remaining = "0").trimEnd().dropLast(1) +
            ""","notPickedUpAt":"2026-11-21T10:00:05.000Z","refundRequestedAt":null,"refundedAt":"2026-11-21T11:00:00.000Z"}"""
        server.enqueue(MockResponse().setBody("""{"success":true,"data":$conMarcas}"""))
        val o = repo.pedidoEnLinea("o1").getOrThrow()
        assertEquals(java.time.Instant.parse("2026-11-21T10:00:05Z"), o.notPickedUpAt)
        assertNull(o.refundRequestedAt)
        assertEquals(java.time.Instant.parse("2026-11-21T11:00:00Z"), o.refundedAt)
        server.enqueue(MockResponse().setBody("""{"success":true,"data":${pedido()}}"""))
        val viejo = repo.pedidoEnLinea("o1").getOrThrow()
        assertNull(viejo.notPickedUpAt); assertNull(viejo.refundRequestedAt); assertNull(viejo.refundedAt)
    }

    /** R2-2: «Entregado» contestado con una marca NO es «hecho»: se dice lo del SERVIDOR (y la pantalla relee). */
    @Test
    fun `R2-2 a deliver refused because the order was refunded or not picked up is never Hecho`() = runTest {
        fun marcado(status: String, marca: String, texto: String) = MockResponse().setResponseCode(409).setBody(
            """{"success":false,"code":"ORDER_STATE_CHANGED","status":"$status","$marca":"2026-11-21T10:00:05.000Z","error":"$texto"}""")
        val devuelto = "Este pedido ya se devolvió («Devuelto»): no se marca entregado. No se aplicó nada."
        val noRecogido = "Este pedido se cerró como «No lo recogió» al terminar el día: no se marca entregado. No se aplicó nada."
        val devolviendo = "Este pedido se está devolviendo: no se marca entregado. No se aplicó nada."
        server.enqueue(marcado("COMPLETED", "refundedAt", devuelto))
        assertEquals(AccionResultado.Error(devuelto), repo.delivered("o1"))
        server.enqueue(marcado("COMPLETED", "notPickedUpAt", noRecogido))
        assertEquals(AccionResultado.Error(noRecogido), repo.delivered("o1"))
        server.enqueue(marcado("READY", "refundRequestedAt", devolviendo))
        assertEquals(AccionResultado.Error(devolviendo), repo.delivered("o1"))
        // Un COMPLETED sin marcas sigue siendo «ya estaba entregado» (el segundo toque): hecho, como siempre.
        server.enqueue(conflicto("COMPLETED"))
        assertEquals(AccionResultado.Hecho, repo.delivered("o1"))
        server.enqueue(MockResponse().setResponseCode(409).setBody(
            """{"success":false,"code":"ORDER_STATE_CHANGED","status":"COMPLETED","refundedAt":null,"notPickedUpAt":null,"error":"cambió"}"""))
        assertEquals(AccionResultado.Hecho, repo.delivered("o1"))
    }

    /**
     * Ruling 71: el SERVIDOR contesta una acción sobre un pedido cerrado sin entregar (devuelto, devolviéndose o «No lo recogió») con su
     * propio código `ORDER_CLOSED_NOT_DELIVERED` —mismo cuerpo: el estado y las tres marcas— para que las apps viejas no digan «Hecho».
     * Esta app lo trata igual que un 409 marcado: nunca «Hecho» ni «ya no disponible», se dice su texto.
     */
    @Test
    fun `R71 ORDER_CLOSED_NOT_DELIVERED is a marked refusal, never Hecho`() = runTest {
        fun cerrado(status: String, marca: String, texto: String) = MockResponse().setResponseCode(409).setBody(
            """{"success":false,"code":"ORDER_CLOSED_NOT_DELIVERED","status":"$status","$marca":"2026-11-21T10:00:05.000Z","error":"$texto"}""")
        val devuelto = "Este pedido ya se devolvió («Devuelto»): no se marca entregado. No se aplicó nada."
        val noRecogido = "Este pedido se cerró como «No lo recogió» al terminar el día: no se marca entregado. No se aplicó nada."
        val devolviendo = "Este pedido se está devolviendo: no se marca entregado. No se aplicó nada."
        server.enqueue(cerrado("COMPLETED", "refundedAt", devuelto))
        assertEquals(AccionResultado.Error(devuelto), repo.delivered("o1"))
        server.enqueue(cerrado("COMPLETED", "notPickedUpAt", noRecogido))
        assertEquals(AccionResultado.Error(noRecogido), repo.delivered("o1"))
        server.enqueue(cerrado("COMPLETED", "refundRequestedAt", devolviendo))
        assertEquals(AccionResultado.Error(devolviendo), repo.delivered("o1"))
        // «Listo» sobre el mismo pedido: tampoco es «ya no disponible» (que escondería la tarjeta), es su texto.
        server.enqueue(cerrado("COMPLETED", "refundedAt", devuelto))
        assertEquals(AccionResultado.Error(devuelto), repo.ready("o1"))
    }

    /** Ronda 3 (menor de la re-revisión): una marca presente pero ilegible cuenta como presente (no vuelve «Entregado»). */
    @Test
    fun `R3 a present but unreadable mark counts as present`() = runTest {
        val rota = pedido(status = "READY", remaining = "0").trimEnd().dropLast(1) + ""","refundRequestedAt":"no-es-fecha"}"""
        server.enqueue(MockResponse().setBody("""{"success":true,"data":$rota}"""))
        val o = repo.pedidoEnLinea("o1").getOrThrow()
        assertTrue(o.refundRequestedAt != null)
        assertEquals("Devolviendo…", com.avoqado.pos.onlineorders.presentation.marcaDelPedido(o))
        assertFalse(com.avoqado.pos.onlineorders.presentation.sePuedeEntregar(o))
    }

    // --- «Se prepara al llegar» (guardados) ---

    private fun guardado(extra: String = "", lines: String = """[{"name":"Café","quantity":2,"note":null,"modifiers":[{"name":"Leche de avena","quantity":1}]}]""") =
        """{"guardadoId":"g1","folio":"W4K7","customerName":"Ana","total":84.5,"lines":$lines,
        "valeHasta":"2026-12-05T18:00:00.000Z","abrimos":null,"createdAt":"2026-12-04T23:10:00.000Z","desenlace":null$extra}"""

    private fun toPay(alLlegar: String? = null, counts: String = """{"toPay":0,"toDeliver":0}""", cursores: String = "{}") =
        """{"success":true,"data":{"showTile":false,"pollSeconds":600,"counts":$counts,"toPay":[],"toDeliver":[],
        "nextCursors":$cursores${if (alLlegar != null) ""","alLlegar":$alLlegar""" else ""}}}"""

    @Test
    fun `cabeceraAlLlegarEnCadaLectura`() = runTest {
        repeat(3) { server.enqueue(MockResponse().setBody(toPay())) }
        repo.porPagar(conLatido = true).getOrThrow()
        repo.porPagar(conLatido = false).getOrThrow()
        repo.porPagar(conLatido = true, seccion = "alLlegar", cursor = "c1").getOrThrow()
        repeat(3) { assertEquals("1", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("x-online-orders-al-llegar")) }
    }

    @Test
    fun `cabeceraAlLlegarSinPermisoDeCobro`() = runTest {
        server.enqueue(MockResponse().setBody(toPay()))
        repo.porPagar(conLatido = false).getOrThrow()
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertNull(r.getHeader("x-online-orders-to-pay"))
        assertEquals("1", r.getHeader("x-online-orders-al-llegar"))
    }

    @Test
    fun `leeLaSeccionAlLlegar`() = runTest {
        server.enqueue(MockResponse().setBody(toPay("[${guardado()}]", """{"toPay":0,"toDeliver":0,"alLlegar":1}""", """{"alLlegar":"c2"}""")))
        val l = repo.porPagar(conLatido = false).getOrThrow()
        val g = l.alLlegar.single()
        assertEquals("g1", g.guardadoId)
        assertEquals("W4K7", g.folio)
        assertEquals("Ana", g.nombre)
        assertEquals(8450L, g.totalCents)
        assertEquals(2, g.renglones[0].cantidad)
        assertEquals(listOf("Leche de avena" to 1), g.renglones[0].extras)
        assertEquals(java.time.Instant.parse("2026-12-05T18:00:00Z"), g.valeHasta)
        assertNull(g.abrimos)
        assertNull(g.desenlace)
        assertEquals(1, l.counts.alLlegar)
        assertEquals("c2", l.nextCursors.alLlegar)
    }

    @Test
    fun `listaSinAlLlegarEsSeccionVacia`() = runTest {
        server.enqueue(MockResponse().setBody(toPay()))
        server.enqueue(MockResponse().setBody(toPay().replace(""""nextCursors":{}""", """"nextCursors":{},"alLlegar":null""")))
        repeat(2) {
            val l = repo.porPagar(conLatido = false).getOrThrow()
            assertTrue(l.alLlegar.isEmpty())
            assertEquals(0, l.counts.alLlegar)
            assertNull(l.counts.alLlegarCoincidencias)
            assertNull(l.nextCursors.alLlegar)
        }
    }

    @Test
    fun `guardadoRaroSeDescartaSinTumbarLaLista`() = runTest {
        val sinId = guardado().replace(""""guardadoId":"g1",""", "")
        val otro = guardado(""","desenlace2":1""").replace(""""desenlace":null""", """"desenlace":"OTRO"""")
        val bueno = guardado().replace("g1", "g9").replace(""""desenlace":null""", """"desenlace":"VENCIDO"""")
        server.enqueue(MockResponse().setBody(toPay("[$sinId,$otro,$bueno]")))
        val l = repo.porPagar(conLatido = false).getOrThrow()
        assertEquals(listOf("g9"), l.alLlegar.map { it.guardadoId })
        assertEquals(com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado.VENCIDO, l.alLlegar[0].desenlace)
    }

    @Test
    fun `nombresNulosNoTumbanLaTarjeta`() = runTest {
        val lines = """[{"name":null,"quantity":1,"modifiers":[{"name":null,"quantity":1},{"name":"Avena","quantity":1}]}]"""
        server.enqueue(MockResponse().setBody(toPay("[${guardado(lines = lines)}]")))
        val g = repo.porPagar(conLatido = false).getOrThrow().alLlegar.single()
        assertNull(g.renglones[0].nombre)
        assertNull(g.renglones[0].nota)
        assertEquals(listOf("Avena" to 1), g.renglones[0].extras)
    }

    @Test
    fun `busquedaMandaQConSeccion`() = runTest {
        server.enqueue(MockResponse().setBody(toPay("[${guardado()}]", """{"toPay":0,"toDeliver":0,"alLlegar":4,"alLlegarCoincidencias":1}""")))
        val l = repo.porPagar(conLatido = false, seccion = "alLlegar", q = "ana").getOrThrow()
        val url = server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!
        assertEquals("alLlegar", url.queryParameter("section"))
        assertEquals("ana", url.queryParameter("q"))
        assertEquals(1, l.counts.alLlegarCoincidencias)
    }

    @Test
    fun `qSinSeccionAlLlegarNoSeManda`() = runTest {
        server.enqueue(MockResponse().setBody(toPay()))
        repo.porPagar(conLatido = false, seccion = "toPay", q = "ana").getOrThrow()
        assertNull(server.takeRequest(1, TimeUnit.SECONDS)!!.requestUrl!!.queryParameter("q"))
    }

    @Test
    fun `guardadoIdNuloSeDescarta`() = runTest {
        val nulo = guardado().replace(""""guardadoId":"g1"""", """"guardadoId":null""")
        val sinFolio = guardado().replace("g1", "g8").replace(""""folio":"W4K7"""", """"folio":null""")
        val bueno = guardado().replace("g1", "g9")
        server.enqueue(MockResponse().setBody(toPay("[$nulo,$sinFolio,$bueno]")))
        assertEquals(listOf("g9"), repo.porPagar(conLatido = false).getOrThrow().alLlegar.map { it.guardadoId })
    }

    // --- «Ya llegó» y cancelar ---

    private fun yaLlegoCon(data: String) = MockResponse().setBody("""{"success":true,"data":$data}""")

    private suspend fun yaLlego(data: String): ResultadoYaLlego {
        server.enqueue(yaLlegoCon(data))
        return repo.yaLlego("g1")
    }

    @Test
    fun `yaLlegoOkAbreCobro`() = runTest {
        assertEquals(ResultadoYaLlego.Cobrar("o1", "W4K7"), yaLlego("""{"outcome":"OK","orderId":"o1","folio":"W4K7"}"""))
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertTrue(r.path!!.endsWith("/mobile/venues/v1/online-orders/guardados/g1/ya-llego"))
        assertEquals("{}", r.body.readUtf8())
    }

    @Test
    fun `yaLlegoOkEnCero`() = runTest {
        assertEquals(
            ResultadoYaLlego.Entregar("o1", "W4K7", enCero = true),
            yaLlego("""{"outcome":"OK","orderId":"o1","folio":"W4K7","pagado":true}"""),
        )
    }

    @Test
    fun `productoNoDisponibleSinNombres`() = runTest {
        assertEquals(ResultadoYaLlego.NoDisponible(emptyList()), yaLlego("""{"outcome":"PRODUCTO_NO_DISPONIBLE"}"""))
        assertEquals(ResultadoYaLlego.NoDisponible(emptyList()), yaLlego("""{"outcome":"PRODUCTO_NO_DISPONIBLE","productos":[]}"""))
        assertEquals(
            ResultadoYaLlego.NoDisponible(listOf("Café americano", "Pan")),
            yaLlego("""{"outcome":"PRODUCTO_NO_DISPONIBLE","productos":["Café americano","Pan"]}"""),
        )
    }

    @Test
    fun `yaLlegoRepetido`() = runTest {
        fun y(estado: String) = """{"outcome":"YA_LLEGO","orderId":"o1","folio":"W4K7","estadoFolio":"$estado"}"""
        assertEquals(ResultadoYaLlego.Cobrar("o1", "W4K7"), yaLlego(y("POR_PAGAR")))
        assertEquals(ResultadoYaLlego.Entregar("o1", "W4K7", enCero = false), yaLlego(y("POR_ENTREGAR")))
        assertEquals(ResultadoYaLlego.YaEntregado, yaLlego(y("ENTREGADO")))
        assertEquals(ResultadoYaLlego.SeCancelo, yaLlego(y("CANCELADO")))
        assertEquals(ResultadoYaLlego.Desconocido, yaLlego(y("NUEVO_ESTADO")))
    }

    @Test
    fun `cambioDeTotalLeeAntesAhoraYQuitar`() = runTest {
        assertEquals(
            ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false),
            yaLlego("""{"outcome":"CAMBIO_DE_TOTAL","antes":"84.00","ahora":"90.00","quitar":["PUNTOS"]}"""),
        )
        assertEquals(
            ResultadoYaLlego.CambioDeTotal("84.00", "90.00", emptyList(), true),
            yaLlego("""{"outcome":"CAMBIO_DE_TOTAL","antes":"84.00","ahora":"90.00","quitar":[],"motivo":"FICHA_INACTIVA"}"""),
        )
    }

    @Test
    fun `reenvioConTotalAceptado`() = runTest {
        server.enqueue(yaLlegoCon("""{"outcome":"OK","orderId":"o1","folio":"W4K7"}"""))
        repo.yaLlego("g1", "90.00", listOf("PUNTOS"))
        assertEquals("""{"totalAceptado":"90.00","quitarBeneficios":["PUNTOS"]}""", server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
    }

    @Test
    fun `outcomeDesconocido`() = runTest {
        assertEquals(ResultadoYaLlego.Desconocido, yaLlego("""{"outcome":"OTRO"}"""))
        assertEquals(ResultadoYaLlego.NoSePuede, yaLlego("""{"outcome":"NO_SE_PUEDE_CONVERTIR","motivo":"PLAN_NUEVO"}"""))
        assertEquals(ResultadoYaLlego.SeCancelo, yaLlego("""{"outcome":"CANCELADO"}"""))
        assertEquals(ResultadoYaLlego.Vencido, yaLlego("""{"outcome":"VENCIDO"}"""))
    }

    @Test
    fun `guardadoNoEncontrado`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"success":false,"code":"GUARDADO_NOT_FOUND","error":"no existe"}"""))
        assertEquals(ResultadoYaLlego.YaNoEsta, repo.yaLlego("g1"))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"success":false,"code":"GUARDADO_NOT_FOUND"}"""))
        assertEquals(ResultadoCancelarGuardado.YA_NO_ESTA, repo.cancelarGuardado("g1"))
    }

    @Test
    fun `yaLlegoConTiempoAgotadoEsSinRespuesta`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals(ResultadoYaLlego.SinRespuesta, repo.yaLlego("g1"))
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"Service Unavailable"}"""))
        assertEquals(ResultadoYaLlego.SinRespuesta, repo.yaLlego("g1"))
        server.enqueue(MockResponse().setBody("no es json"))
        assertEquals(ResultadoYaLlego.SinRespuesta, repo.yaLlego("g1"))
    }

    @Test
    fun `cuatrocientosTresRealEsSinPermiso`() = runTest {
        val real = """{"error":"Forbidden","message":"Permission 'orders:update' required","required":"orders:update","userRole":"CASHIER"}"""
        for (cuerpo in listOf(real, real.replace("orders:update", "payments:create"), real.dropLast(1) + ""","overridable":true}""")) {
            server.enqueue(MockResponse().setResponseCode(403).setBody(cuerpo))
            assertEquals(ResultadoYaLlego.SinPermiso, repo.yaLlego("g1"))
        }
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"Bad Request","message":"totalAceptado inválido"}"""))
        assertEquals(ResultadoYaLlego.Rechazo("totalAceptado inválido"), repo.yaLlego("g1"))
    }

    @Test
    fun `cancelarGuardadoTabla`() = runTest {
        for (o in listOf("CANCELADO", "CANCELADO_POR_CLIENTA", "YA_LLEGO", "VENCIDO")) {
            server.enqueue(yaLlegoCon("""{"outcome":"$o"}"""))
            assertEquals(ResultadoCancelarGuardado.valueOf(o), repo.cancelarGuardado("g1"))
            val r = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("POST", r.method)
            assertTrue(r.path!!.endsWith("/mobile/venues/v1/online-orders/guardados/g1/cancel"))
            assertEquals("{}", r.body.readUtf8())
        }
        server.enqueue(yaLlegoCon("""{"outcome":"OTRO"}"""))
        assertEquals(ResultadoCancelarGuardado.RECHAZO, repo.cancelarGuardado("g1"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals(ResultadoCancelarGuardado.SIN_RESPUESTA, repo.cancelarGuardado("g1"))
        server.enqueue(MockResponse().setResponseCode(403).setBody(
            """{"error":"Forbidden","message":"Permission 'orders:cancel-unpaid' required","required":"orders:cancel-unpaid","userRole":"CASHIER"}""",
        ))
        assertEquals(ResultadoCancelarGuardado.SIN_PERMISO, repo.cancelarGuardado("g1"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"message":"x"}"""))
        assertEquals(ResultadoCancelarGuardado.RECHAZO, repo.cancelarGuardado("g1"))
    }

    // MARK: - Un pedido para la salida de una clase (hz:a5bfc2b4:D1)

    private val yoga = """"salida":{"hora":"2026-12-24T15:00:00.000Z","clase":"Yoga"}"""

    /** El folio de siempre más los campos que agrega el SERVIDOR. */
    private fun folioCon(campos: String, id: String = "o1") = pedido().replace("\"o1\"", "\"$id\"").dropLast(1) + ",$campos}"

    private fun conFolios(porPagar: String = "", porEntregar: String = "", alLlegar: String = "", counts: String = """{"toPay":0,"toDeliver":0}""") = MockResponse().setBody(
        toPay("[$alLlegar]", counts).replace(""""toPay":[]""", """"toPay":[$porPagar]""").replace(""""toDeliver":[]""", """"toDeliver":[$porEntregar]"""),
    )

    @Test
    fun `P1 Por pagar, Por entregar y Se prepara al llegar traen para que salida es`() = runTest {
        server.enqueue(conFolios(
            porPagar = folioCon(""""esDeSalida":true,$yoga"""), porEntregar = folioCon(""""esDeSalida":true,$yoga""", id = "o2"), alLlegar = guardado(",$yoga"),
        ))
        val l = repo.porPagar(conLatido = false).getOrThrow()
        val salida = SalidaDeClase(Instant.parse("2026-12-24T15:00:00Z"), "Yoga")
        assertEquals(listOf("o1" to true, "o2" to true), (l.porPagar + l.porEntregar).map { it.orderId to it.esDeSalida })
        assertEquals(listOf(salida, salida), (l.porPagar + l.porEntregar).map { it.salida })
        assertEquals(salida, l.alLlegar.single().salida)
    }

    /** Con esta cabecera la tienda empieza a ofrecer estos pedidos: va en TODA lectura de esa lista (la 1, «Cargar más», la búsqueda, con y sin
     *  permiso de cobro) y en ninguna otra. Igual la de los ya pagados que se preparan al llegar (hz:be9ff982:D1), siempre junto a la suya. */
    @Test
    fun `P1 cada lectura de Por pagar dice que esta caja sabe de los que esperan su salida y de los ya pagados`() = runTest {
        repeat(5) { server.enqueue(MockResponse().setBody(toPay())) }
        repo.porPagar(conLatido = true).getOrThrow()
        repo.porPagar(conLatido = false).getOrThrow()
        repo.porPagar(conLatido = false, seccion = "toDeliver", cursor = "c1").getOrThrow()
        repo.porPagar(conLatido = true, seccion = "toPay", cursor = "c1").getOrThrow()
        repo.porPagar(conLatido = false, seccion = "alLlegar", q = "ana").getOrThrow()
        repeat(5) { i ->
            val r = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("lectura $i", "1", r.getHeader("x-online-orders-salida"))
            assertEquals("lectura $i", "1", r.getHeader("x-online-orders-al-llegar"))
            assertEquals("lectura $i", "1", r.getHeader("x-online-orders-pagados-al-llegar"))
        }
        server.enqueue(MockResponse().setBody(bandeja()))
        repo.inbox("all", comoBandeja = true).getOrThrow()
        val inbox = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertNull("la bandeja no es esa lista", inbox.getHeader("x-online-orders-salida"))
        assertNull(inbox.getHeader("x-online-orders-pagados-al-llegar"))
    }

    private val espera = """"esDeSalida":true,"salida":{"hora":"2026-12-24T15:00:00.000Z","clase":"Yoga","sale":"2026-12-24T14:45:00.000Z"}"""

    /** Una lista de más de una página: dos que esperan y uno que ya toca entregar, con los conteos que diga el SERVIDOR. */
    private fun conEspera(counts: String) =
        conFolios(porEntregar = folioCon(espera) + "," + pedido().replace("\"o1\"", "\"o2\"") + "," + folioCon(espera, id = "o3"), counts = counts)

    @Test
    fun `P1 la lista trae los que esperan su salida, a que hora salen y cuantos son en total`() = runTest {
        server.enqueue(conEspera("""{"toPay":0,"toDeliver":70,"enEspera":61}"""))
        val l = repo.porPagar(conLatido = false).getOrThrow()
        assertEquals(listOf("o1", "o2", "o3"), l.porEntregar.map { it.orderId })
        assertEquals(listOf(Instant.parse("2026-12-24T14:45:00Z"), null, Instant.parse("2026-12-24T14:45:00Z")), l.porEntregar.map { it.salida?.sale })
        assertEquals(70, l.counts.toDeliver)
        assertEquals(61, l.counts.enEspera)
    }

    @Test
    fun `P1 sin enEspera o sin que se entienda cuenta los de esta pagina, y nunca mas de los que hay por entregar`() = runTest {
        for ((counts, esperan) in listOf(
            """{"toPay":0,"toDeliver":70}""" to 2, """{"toPay":0,"toDeliver":70,"enEspera":null}""" to 2, """{"toPay":0,"toDeliver":70,"enEspera":"dos"}""" to 2,
            """{"toPay":0,"toDeliver":3,"enEspera":9}""" to 3, """{"toPay":0,"toDeliver":3,"enEspera":-1}""" to 0, """{"toPay":0,"toDeliver":3,"enEspera":0}""" to 0,
        )) {
            server.enqueue(conEspera(counts))
            assertEquals(counts, esperan, repo.porPagar(conLatido = false).getOrThrow().counts.enEspera)
        }
        // Un SERVIDOR viejo: ni conteo ni renglones que esperen.
        server.enqueue(conFolios(porEntregar = pedido()))
        assertEquals(0, repo.porPagar(conLatido = false).getOrThrow().counts.enEspera)
    }

    @Test
    fun `P1 Preparar ya va a su ruta con el cuerpo de Listo y lee lo que contesta el SERVIDOR`() = runTest {
        server.enqueue(ok("""{"status":"ACCEPTED","estimatedReadyAt":"2026-12-24T14:20:00.000Z"}"""))
        assertEquals(AccionResultado.Hecho, repo.prepararYa("o1"))
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertEquals("/api/v1/mobile/venues/v1/online-orders/o1/preparar-ya", r.requestUrl!!.encodedPath)
        assertEquals("{}", r.body.readUtf8())
        // Otra caja lo mandó un segundo antes (409): ya está donde se quería, es hecho. Si ya va más adelante, se dice y se relee.
        server.enqueue(conflicto("ACCEPTED"))
        assertEquals(AccionResultado.Hecho, repo.prepararYa("o1"))
        for (estado in listOf(OnlineOrderStatus.READY, OnlineOrderStatus.COMPLETED, OnlineOrderStatus.CANCELLED_BY_STAFF)) {
            server.enqueue(conflicto(estado.name))
            assertEquals(AccionResultado.YaNoDisponible(estado), repo.prepararYa("o1"))
        }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals("respuesta perdida", AccionResultado.SinConexion, repo.prepararYa("o1"))
    }

    /** Se devolvió completa mientras esperaba: el SERVIDOR la cierra sin prepararla y contesta 2xx. Con PIN y sin él, y si el toque se repite. */
    @Test
    fun `P1 Preparar ya de uno devuelto nunca es hecho`() = runTest {
        for (pin in listOf(null, "tok")) {
            server.enqueue(ok("""{"status":"COMPLETED","refundedAt":"2026-12-24T14:00:00.000Z"}"""))
            assertEquals("$pin", AccionResultado.Error("Devuelto: este pedido ya no se prepara."), repo.prepararYa("o1", pin))
            server.enqueue(ok("""{"status":"ACCEPTED","refundedAt":"2026-12-24T14:00:00.000Z"}"""))
            assertEquals("$pin", AccionResultado.Error("Devuelto: este pedido ya no se prepara."), repo.prepararYa("o1", pin))
        }
        val texto = "Este pedido ya se devolvió («Devuelto»): no se prepara. No se aplicó nada."
        server.enqueue(MockResponse().setResponseCode(409).setBody(
            """{"success":false,"code":"ORDER_CLOSED_NOT_DELIVERED","status":"COMPLETED","refundedAt":"2026-12-24T14:00:00.000Z","error":"$texto"}"""))
        assertEquals(AccionResultado.Error(texto), repo.prepararYa("o1"))
        // Las otras acciones no miran ese campo: como hoy.
        server.enqueue(ok("""{"status":"READY","refundedAt":"2026-12-24T14:00:00.000Z"}"""))
        assertEquals(AccionResultado.Hecho, repo.ready("o1"))
    }

    @Test
    fun `P1 un folio ya pagado que espera, leido por su id, trae a que hora se prepara solo`() = runTest {
        val conSale = yoga.dropLast(1) + ""","sale":"2026-12-24T14:45:00.000Z"}"""
        server.enqueue(MockResponse().setBody("""{"success":true,"data":${folioCon(""""esDeSalida":true,$conSale""")}}"""))
        val o = repo.pedidoEnLinea("o1").getOrThrow()
        assertTrue(o.esDeSalida)
        assertEquals(SalidaDeClase(Instant.parse("2026-12-24T15:00:00Z"), "Yoga", sale = Instant.parse("2026-12-24T14:45:00Z")), o.salida)
    }

    /** Sin red, con esta hora se sabe cuándo tocaba prepararlo si se cobra aquí. No es `sale`: uno por pagar no espera nada. */
    @Test
    fun `P1 uno por pagar trae a que hora se prepararia, y sin ella es como hoy`() = runTest {
        for ((valor, hora) in listOf("\"2026-12-24T14:45:00.000Z\"" to Instant.parse("2026-12-24T14:45:00Z"), "\"pronto\"" to null, "null" to null)) {
            server.enqueue(conFolios(porPagar = folioCon(yoga.dropLast(1) + ",\"prepararA\":$valor}")))
            val salida = repo.porPagar(conLatido = false).getOrThrow().porPagar.single().salida
            assertEquals(valor, SalidaDeClase(Instant.parse("2026-12-24T15:00:00Z"), "Yoga", prepararA = hora), salida)
        }
    }

    @Test
    fun `P1 Preparar ya distingue un no del SERVIDOR de no saber si se hizo`() = runTest {
        fun codigo(c: Int) = MockResponse().setResponseCode(c).setBody("{}")
        val dicenQueNo = listOf(
            conflicto("READY"), conflicto("CANCELLED_BY_STAFF"), codigo(400), codigo(404),
            ok("{\"status\":\"COMPLETED\",\"refundedAt\":\"2026-12-24T14:00:00.000Z\"}"),
        )
        for ((i, r) in dicenQueNo.withIndex()) { server.enqueue(r); assertTrue("no #$i", dijoQueNo(repo.prepararYa("o1"))) }
        // hz:be9ff982:D1: un 403 habla del permiso, no del pedido: el toque de antes, sin respuesta, pudo entrar.
        val noSeSabe = listOf(500, 408, 429, 502, 503, 504, 403).map(::codigo) +
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) + ok() + conflicto("ACCEPTED")
        for ((i, r) in noSeSabe.withIndex()) { server.enqueue(r); assertFalse("no se sabe #$i", dijoQueNo(repo.prepararYa("o1"))) }
        assertFalse("el PIN tampoco", dijoQueNo(AccionResultado.PinNoSirve("x")))
        assertTrue(dijoQueNo(AccionResultado.ConfirmandoPago("x")))
    }

    @Test
    fun `P1 sin los campos nuevos es como hoy, y con la clase cancelada es de salida sin decir de cual`() = runTest {
        server.enqueue(conFolios(porPagar = pedido() + "," + folioCon(""""esDeSalida":true""", id = "o2"), alLlegar = guardado()))
        val l = repo.porPagar(conLatido = false).getOrThrow()
        assertEquals(listOf("o1" to false, "o2" to true), l.porPagar.map { it.orderId to it.esDeSalida })
        assertEquals(listOf(null, null), l.porPagar.map { it.salida })
        assertNull(l.alLlegar.single().salida)
    }

    @Test
    fun `P1 una salida que no se entiende nunca esconde el renglon`() = runTest {
        for (rara in listOf("""{"hora":"ayer","clase":"Yoga"}""", """{"clase":"Yoga"}""", """{"hora":null}""", """{"hora":["9"]}""", """"9:00"""", "[]", "7", "null")) {
            server.enqueue(conFolios(porPagar = folioCon(""""esDeSalida":true,"salida":$rara"""), alLlegar = guardado(""","salida":$rara""")))
            val l = repo.porPagar(conLatido = false).getOrThrow()
            assertEquals(rara, listOf("o1" to true), l.porPagar.map { it.orderId to it.esDeSalida })
            assertEquals(rara, listOf("g1"), l.alLlegar.map { it.guardadoId })
            assertNull(rara, l.porPagar.single().salida)
            assertNull(rara, l.alLlegar.single().salida)
        }
        // Con su hora buena, una clase vacía o un «sale» ilegible no la tiran.
        for (clase in listOf("null", "\"  \"")) {
            server.enqueue(conFolios(porPagar = folioCon(""""esDeSalida":true,"salida":{"hora":"2026-12-24T15:00:00.000Z","clase":$clase,"sale":"pronto"}""")))
            assertEquals(clase, SalidaDeClase(Instant.parse("2026-12-24T15:00:00Z")), repo.porPagar(conLatido = false).getOrThrow().porPagar.single().salida)
        }
    }

    @Test
    fun `P1 la lista dice la hora mas proxima de lo que espera, y sin ella o ilegible es como hoy`() = runTest {
        for ((campo, esperada) in listOf(
            ""","proximaSalida":"2026-12-24T15:45:00.000Z"""" to Instant.parse("2026-12-24T15:45:00Z"),
            "" to null, ""","proximaSalida":null""" to null, ""","proximaSalida":"al rato"""" to null, ""","proximaSalida":945""" to null,
        )) {
            server.enqueue(MockResponse().setBody(toPay().replace(""""pollSeconds":600""", """"pollSeconds":600$campo""")))
            val l = repo.porPagar(conLatido = false).getOrThrow()
            assertEquals(campo, esperada, l.proximaSalida)
            assertEquals("la lista se lee igual", 600, l.pollSeconds)
        }
    }

    @Test
    fun `P1 Ya llego de uno que se queda esperando dice a que hora sale, con PIN o sin el`() = runTest {
        val espera = """"orderId":"o1","folio":"W4K7","pagado":true,"estadoFolio":"EN_ESPERA",${yoga.dropLast(1)},"sale":"2026-12-24T14:45:00.000Z"}"""
        val enEspera = ResultadoYaLlego.EnEspera(Instant.parse("2026-12-24T14:45:00Z"))
        assertEquals(enEspera, yaLlego("""{"outcome":"YA_LLEGO",$espera}"""))
        assertEquals(enEspera, yaLlego("""{"outcome":"OK","aplicadoAqui":true,$espera}"""))
        assertEquals("pagado y en espera nunca es «no hay nada por cobrar»", enEspera, yaLlego("""{"outcome":"OK",$espera}"""))
    }

    @Test
    fun `P2 en espera sin una hora que se entienda sigue en espera y no inventa la hora`() = runTest {
        for (salida in listOf("null", yoga.substringAfter(":"), """{"hora":"2026-12-24T15:00:00.000Z","sale":"pronto"}""", """{"sale":"2026-12-24T14:45:00.000Z"}""")) {
            val d = """{"outcome":"YA_LLEGO","orderId":"o1","folio":"W4K7","pagado":true,"estadoFolio":"EN_ESPERA","salida":$salida}"""
            assertEquals(salida, ResultadoYaLlego.EnEspera(null), yaLlego(d))
        }
    }

    // MARK: - Permisos 4e-1 (hz:1c2e2347:D7): el PIN del gerente en las ocho acciones y en la comanda

    private val textoNoSirve = "La autorización ya no sirve para este pedido. Pide el PIN otra vez."

    private fun noSirve() = MockResponse().setResponseCode(403).setBody("""{"message":"$textoNoSirve","code":"AUTORIZACION_NO_SIRVE"}""")

    private fun ok(data: String = "{}") = MockResponse().setBody("""{"success":true,"data":$data}""")

    private fun cuerpoDe() = JSONObject(server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())

    /** Una de las ocho acciones que aceptan el PIN, con lo que contesta cuando no se sabe cómo quedó. */
    private class Accion(val nombre: String, val desconocido: Any, val llamar: suspend (String?) -> Any)

    private fun acciones() = listOf(
        Accion("aceptar", AccionResultado.SinConexion) { repo.accept("o1", 15, it) },
        Accion("rechazar", AccionResultado.SinConexion) { repo.reject("o1", "TOO_BUSY", null, it) },
        Accion("listo", AccionResultado.SinConexion) { repo.ready("o1", it) },
        Accion("entregado", AccionResultado.SinConexion) { repo.delivered("o1", it) },
        Accion("cancelar", AccionResultado.SinConexion) { repo.cancel("o1", it) },
        Accion("preparar ya", AccionResultado.SinConexion) { repo.prepararYa("o1", it) },
        Accion("ya llegó", ResultadoYaLlego.SinRespuesta) { repo.yaLlego("g1", null, null, it) },
        Accion("cancelar guardado", ResultadoCancelarGuardado.SIN_RESPUESTA) { repo.cancelarGuardado("g1", it) },
    )

    @Test
    fun `P1 con PIN cada accion manda la autorizacion y sin PIN el cuerpo de hoy`() = runTest {
        for (a in acciones()) {
            server.enqueue(ok("""{"outcome":"CANCELADO"}"""))
            a.llamar("tok")
            assertEquals(a.nombre, "tok", cuerpoDe().getString("autorizacion"))
            server.enqueue(ok("""{"outcome":"CANCELADO"}"""))
            a.llamar(null)
            assertFalse(a.nombre, cuerpoDe().has("autorizacion"))
        }
        server.enqueue(ok())
        repo.ready("o1", "tok")
        assertEquals("""{"autorizacion":"tok"}""", server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
        server.enqueue(ok())
        repo.ready("o1")
        assertEquals("{}", server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
        server.enqueue(ok())
        repo.accept("o1", 15, "tok")
        val aceptar = cuerpoDe()
        assertEquals(15, aceptar.getInt("estimatedMinutes"))
        assertEquals("tok", aceptar.getString("autorizacion"))
        server.enqueue(ok())
        repo.reject("o1", "TOO_BUSY", "sin gas", "tok")
        val rechazar = cuerpoDe()
        assertEquals("TOO_BUSY", rechazar.getString("reason"))
        assertEquals("sin gas", rechazar.getString("note"))
        assertEquals("tok", rechazar.getString("autorizacion"))
        server.enqueue(ok("""{"outcome":"OK","orderId":"o1","folio":"W4K7"}"""))
        repo.yaLlego("g1", "90.00", listOf("PUNTOS"), "tok")
        val llego = cuerpoDe()
        assertEquals("90.00", llego.getString("totalAceptado"))
        assertEquals("PUNTOS", llego.getJSONArray("quitarBeneficios").getString(0))
        assertEquals("tok", llego.getString("autorizacion"))
    }

    @Test
    fun `P1 con PIN la peticion sale con el sello de la sesion que lo pidio y sin sello como hoy`() = runTest {
        // Permisos 4e-1 (hz:1c2e2347:D7): el sello viaja en un tag que lee `AuthInterceptor` (si entró otra persona, no sale).
        val sellos = mutableListOf<Long?>()
        val conSello = OnlineOrdersRepository(
            secureStorage,
            OkHttpClient.Builder().addInterceptor { c -> sellos += c.request().sello; c.proceed(c.request()) }
                .readTimeout(2, TimeUnit.SECONDS).retryOnConnectionFailure(false).build(),
            cache,
        )
        repeat(6) { server.enqueue(ok()) }
        repeat(2) { server.enqueue(ok("""{"outcome":"CANCELADO"}""")) }
        conSello.accept("o1", 15, "tok", 7L)
        conSello.reject("o1", "TOO_BUSY", null, "tok", 7L)
        conSello.ready("o1", "tok", 7L)
        conSello.delivered("o1", "tok", 7L)
        conSello.cancel("o1", "tok", 7L)
        conSello.prepararYa("o1", "tok", 7L)
        conSello.yaLlego("g1", null, null, "tok", 7L)
        conSello.cancelarGuardado("g1", "tok", 7L)
        assertEquals(List(8) { 7L }, sellos)
        server.enqueue(ok())
        conSello.ready("o1")
        assertNull(sellos.last())
    }

    @Test
    fun `P1 403 AUTORIZACION_NO_SIRVE dice el texto del SERVIDOR en cada accion`() = runTest {
        for (a in acciones().take(6)) {
            server.enqueue(noSirve())
            assertEquals(a.nombre, AccionResultado.PinNoSirve(textoNoSirve), a.llamar("tok"))
        }
        server.enqueue(noSirve())
        assertEquals(ResultadoYaLlego.NoSirveElPin(textoNoSirve), repo.yaLlego("g1", null, null, "tok"))
        server.enqueue(noSirve())
        assertEquals(ResultadoCancelarGuardado.NO_SIRVE_EL_PIN, repo.cancelarGuardado("g1", "tok"))
        // El lector de siempre también entiende el texto en `error`.
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"$textoNoSirve","code":"AUTORIZACION_NO_SIRVE"}"""))
        assertEquals(AccionResultado.PinNoSirve(textoNoSirve), repo.ready("o1", "tok"))
        // Un 403 sin el código del PIN sigue siendo el de permisos.
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"Forbidden"}"""))
        assertEquals(ResultadoYaLlego.SinPermiso, repo.yaLlego("g1", null, null, "tok"))
    }

    @Test
    fun `P1 502 503 y 504 en las seis acciones son sin conexion`() = runTest {
        for (codigo in listOf(502, 503, 504)) for (a in acciones().take(6)) {
            server.enqueue(MockResponse().setResponseCode(codigo).setBody("""{"error":"Bad Gateway"}"""))
            assertEquals("${a.nombre} $codigo", AccionResultado.SinConexion, a.llamar(null))
        }
    }

    @Test
    fun `P1 el reenvio con el mismo PIN que trae otro estado no es hecho`() = runTest {
        suspend fun con(estado: String, aplicado: Boolean = true, llamar: suspend () -> AccionResultado): AccionResultado {
            server.enqueue(ok("""{"status":"$estado"${if (aplicado) ""","aplicadoAqui":true""" else ""}}"""))
            return llamar()
        }
        assertEquals(AccionResultado.YaNoDisponible(OnlineOrderStatus.COMPLETED), con("COMPLETED") { repo.ready("o1", "tok") })
        assertEquals(AccionResultado.Hecho, con("READY") { repo.ready("o1", "tok") })
        assertEquals(AccionResultado.Hecho, con("COMPLETED") { repo.delivered("o1", "tok") })
        assertEquals(AccionResultado.YaNoDisponible(OnlineOrderStatus.CANCELLED_BY_STAFF), con("CANCELLED_BY_STAFF") { repo.delivered("o1", "tok") })
        assertEquals(AccionResultado.Hecho, con("CANCELLED_BY_STAFF") { repo.cancel("o1", "tok") })
        assertEquals(AccionResultado.Hecho, con("CANCELLED_BY_CUSTOMER") { repo.cancel("o1", "tok") })
        assertEquals(AccionResultado.YaNoDisponible(OnlineOrderStatus.COMPLETED), con("COMPLETED") { repo.cancel("o1", "tok") })
        for (e in listOf("ACCEPTED", "READY", "COMPLETED")) assertEquals(e, AccionResultado.Hecho, con(e) { repo.accept("o1", 15, "tok") })
        assertEquals(
            AccionResultado.YaNoDisponible(OnlineOrderStatus.CANCELLED_BY_CUSTOMER),
            con("CANCELLED_BY_CUSTOMER") { repo.accept("o1", 15, "tok") },
        )
        assertEquals(AccionResultado.Hecho, con("REJECTED") { repo.reject("o1", "TOO_BUSY", null, "tok") })
        assertEquals(AccionResultado.YaNoDisponible(OnlineOrderStatus.ACCEPTED), con("ACCEPTED") { repo.reject("o1", "TOO_BUSY", null, "tok") })
        // hz:a5bfc2b4:D1: el que se mandó a preparar y ya va más adelante tampoco es «se está preparando».
        assertEquals(AccionResultado.Hecho, con("ACCEPTED") { repo.prepararYa("o1", "tok") })
        for (e in listOf(OnlineOrderStatus.READY, OnlineOrderStatus.COMPLETED)) {
            assertEquals(AccionResultado.YaNoDisponible(e), con(e.name) { repo.prepararYa("o1", "tok") })
        }
        // Sin `aplicadoAqui` (la primera vez o un SERVIDOR viejo): hecho, como hoy.
        assertEquals(AccionResultado.Hecho, con("COMPLETED", aplicado = false) { repo.ready("o1", "tok") })
        assertEquals(AccionResultado.Hecho, con("COMPLETED", aplicado = false) { repo.ready("o1") })
    }

    @Test
    fun `P1 con PIN un 2xx sin estado legible es sin conexion y sin PIN sigue siendo hecho`() = runTest {
        val seis = listOf<suspend (String?) -> AccionResultado>(
            { repo.accept("o1", 15, it) }, { repo.reject("o1", "TOO_BUSY", null, it) }, { repo.ready("o1", it) },
            { repo.delivered("o1", it) }, { repo.cancel("o1", it) }, { repo.prepararYa("o1", it) },
        )
        for ((i, llamar) in seis.withIndex()) {
            for (cuerpo in listOf("{}", """{"status":null}""")) {
                server.enqueue(ok(cuerpo))
                assertEquals("accion $i con PIN $cuerpo", AccionResultado.SinConexion, llamar("tok"))
                server.enqueue(ok(cuerpo))
                assertEquals("accion $i sin PIN $cuerpo", AccionResultado.Hecho, llamar(null))
            }
        }
        // Un estado que la app no conoce (UNKNOWN) tampoco dice cómo quedó: con PIN conserva el PIN, sin PIN es hecho.
        for ((i, llamar) in seis.withIndex()) {
            server.enqueue(ok("""{"status":"ALGO_NUEVO"}"""))
            assertEquals("accion $i con PIN y estado nuevo", AccionResultado.SinConexion, llamar("tok"))
            server.enqueue(ok("""{"status":"ALGO_NUEVO"}"""))
            assertEquals("accion $i sin PIN y estado nuevo", AccionResultado.Hecho, llamar(null))
        }
        // Con estado legible y sin `aplicadoAqui`, con PIN sigue siendo hecho.
        server.enqueue(ok("""{"status":"READY"}"""))
        assertEquals(AccionResultado.Hecho, repo.ready("o1", "tok"))
    }

    @Test
    fun `P1 cancelar guardado con PIN y un outcome desconocido es sin respuesta y sin PIN sigue siendo rechazo`() = runTest {
        server.enqueue(yaLlegoCon("""{"outcome":"OTRO"}"""))
        assertEquals(ResultadoCancelarGuardado.SIN_RESPUESTA, repo.cancelarGuardado("g1", "tok"))
        server.enqueue(yaLlegoCon("""{"outcome":"OTRO"}"""))
        assertEquals(ResultadoCancelarGuardado.RECHAZO, repo.cancelarGuardado("g1"))
        // Un outcome conocido con PIN sigue siendo el suyo.
        server.enqueue(yaLlegoCon("""{"outcome":"CANCELADO"}"""))
        assertEquals(ResultadoCancelarGuardado.CANCELADO, repo.cancelarGuardado("g1", "tok"))
    }

    @Test
    fun `P1 ya llego reenviado con el mismo PIN se lee por el estado de hoy del folio`() = runTest {
        fun y(estado: String) = """{"outcome":"OK","orderId":"o1","folio":"W4K7","pagado":true,"aplicadoAqui":true,"estadoFolio":"$estado"}"""
        assertEquals(ResultadoYaLlego.YaEntregado, yaLlego(y("ENTREGADO")))
        assertEquals(ResultadoYaLlego.Entregar("o1", "W4K7", enCero = false), yaLlego(y("POR_ENTREGAR")))
        assertEquals(ResultadoYaLlego.Cobrar("o1", "W4K7"), yaLlego(y("POR_PAGAR")))
        assertEquals(ResultadoYaLlego.SeCancelo, yaLlego(y("CANCELADO")))
        assertEquals(ResultadoYaLlego.Desconocido, yaLlego(y("OTRO")))
    }

    @Test
    fun `P1 ya llego lee puedeCobrar y sin el campo es null`() = runTest {
        assertEquals(
            ResultadoYaLlego.Cobrar("o1", "W4K7", puedeCobrar = false),
            yaLlego("""{"outcome":"OK","orderId":"o1","folio":"W4K7","puedeCobrar":false}"""),
        )
        assertEquals(
            ResultadoYaLlego.Cobrar("o1", "W4K7", puedeCobrar = true),
            yaLlego("""{"outcome":"OK","orderId":"o1","folio":"W4K7","puedeCobrar":true}"""),
        )
        assertEquals(ResultadoYaLlego.Cobrar("o1", "W4K7", puedeCobrar = null), yaLlego("""{"outcome":"OK","orderId":"o1","folio":"W4K7"}"""))
        assertEquals(
            ResultadoYaLlego.Cobrar("o1", "W4K7", puedeCobrar = false),
            yaLlego("""{"outcome":"YA_LLEGO","orderId":"o1","folio":"W4K7","estadoFolio":"POR_PAGAR","puedeCobrar":false}"""),
        )
    }

    @Test
    fun `P1 con PIN todo desenlace desconocido conserva el PIN en las ocho acciones`() = runTest {
        val desconocidos = listOf<() -> MockResponse>(
            { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) },
            { MockResponse().setResponseCode(408).setBody("{}") },
            { MockResponse().setResponseCode(429).setBody("""{"error":"Too Many Requests"}""") },
            { MockResponse().setResponseCode(500).setBody("""{"error":"Internal"}""") },
            { MockResponse().setResponseCode(502).setBody("") },
            { MockResponse().setResponseCode(503).setBody("") },
            { MockResponse().setResponseCode(504).setBody("") },
            { MockResponse().setBody("no es json") },
            { MockResponse().setBody("""{"success":true}""") },
        )
        for (a in acciones()) for ((i, respuesta) in desconocidos.withIndex()) {
            server.enqueue(respuesta())
            assertEquals("${a.nombre} #$i", a.desconocido, a.llamar("tok"))
        }
    }

    @Test
    fun `sin PIN lo de hoy y con PIN un 4xx es definitivo`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"Internal"}"""))
        assertEquals(AccionResultado.Error("Internal"), repo.ready("o1"))
        server.enqueue(MockResponse().setResponseCode(408).setBody("""{"error":"Request Timeout"}"""))
        assertEquals(AccionResultado.Error("Request Timeout"), repo.ready("o1"))
        server.enqueue(MockResponse().setBody("no es json"))
        assertEquals(AccionResultado.Hecho, repo.ready("o1"))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"message":"x"}"""))
        assertEquals(ResultadoYaLlego.Rechazo("x"), repo.yaLlego("g1"))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"message":"x"}"""))
        assertEquals(ResultadoCancelarGuardado.RECHAZO, repo.cancelarGuardado("g1"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"message":"x"}"""))
        assertEquals(AccionResultado.Error("x"), repo.ready("o1", "tok"))
        server.enqueue(conflicto("EXPIRED"))
        assertEquals(AccionResultado.YaNoDisponible(OnlineOrderStatus.EXPIRED), repo.accept("o1", 15, "tok"))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"success":false,"code":"ONLINE_ORDER_CONFIRMING_PAYMENT","error":"El banco aún confirma el pago."}"""))
        assertEquals(AccionResultado.ConfirmandoPago("El banco aún confirma el pago."), repo.accept("o1", 15, "tok"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"message":"x"}"""))
        assertEquals(ResultadoYaLlego.Rechazo("x"), repo.yaLlego("g1", null, null, "tok"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"message":"x"}"""))
        assertEquals(ResultadoCancelarGuardado.RECHAZO, repo.cancelarGuardado("g1", "tok"))
    }

    @Test
    fun `P1 la comanda con PIN manda la autorizacion y distingue el PIN que ya no sirve`() = runTest {
        server.enqueue(ok("""{"claimed":true}"""))
        assertEquals(ReclamoDeImpresion(true), repo.reclamarComanda("o1", "dev-9", "tok"))
        assertEquals("""{"autorizacion":"tok"}""", server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
        server.enqueue(ok("""{"claimed":true}"""))
        repo.reclamarComanda("o1", "dev-9")
        assertEquals("{}", server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
        server.enqueue(noSirve())
        assertEquals(ReclamoDeImpresion(false, pinNoSirve = true), repo.reclamarComanda("o1", "dev-9", "tok"))
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(ReclamoDeImpresion(false), repo.reclamarComanda("o1", "dev-9", "tok"))
        server.takeRequest(1, TimeUnit.SECONDS)
        server.takeRequest(1, TimeUnit.SECONDS)

        server.enqueue(ok("""{"ok":true}"""))
        assertEquals(true, repo.confirmPrint("o1", "dev-9", "tok"))
        val confirmar = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/mobile/venues/v1/online-orders/o1/print/confirm", confirmar.requestUrl!!.encodedPath)
        assertEquals("""{"autorizacion":"tok"}""", confirmar.body.readUtf8())
        server.enqueue(ok("""{"ok":true}"""))
        assertEquals(ConfirmacionDeComanda.CONFIRMADA, repo.confirmarComanda("o1", "dev-9", "tok"))
        server.enqueue(ok("""{"ok":false}"""))
        assertEquals(ConfirmacionDeComanda.NO_QUEDO, repo.confirmarComanda("o1", "dev-9", "tok"))
        server.enqueue(noSirve())
        assertEquals(ConfirmacionDeComanda.PIN_NO_SIRVE, repo.confirmarComanda("o1", "dev-9", "tok"))
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(ConfirmacionDeComanda.SIN_CONFIRMAR, repo.confirmarComanda("o1", "dev-9", "tok"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(ConfirmacionDeComanda.SIN_CONFIRMAR, repo.confirmarComanda("o1", "dev-9", "tok"))
    }

    /** hz:a5bfc2b4:D1: «contestó» (diga sí o no, o un 4xx) contra «no contestó»: lo segundo se vuelve a confirmar. */
    @Test
    fun `P1 confirmar una comanda distingue el no del SERVIDOR de la falta de respuesta`() = runTest {
        for (codigo in listOf(400, 403, 404, 409)) {
            server.enqueue(MockResponse().setResponseCode(codigo).setBody("""{"message":"x"}"""))
            assertEquals("$codigo", false, repo.confirmPrint("o1", "dev-9"))
        }
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(null, repo.confirmPrint("o1", "dev-9"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(null, repo.confirmPrint("o1", "dev-9"))
        // El portal de un WiFi contesta 200 con su página: no la contestó el SERVIDOR.
        server.enqueue(MockResponse().setBody("<html>Acepta las condiciones</html>"))
        assertEquals(null, repo.confirmPrint("o1", "dev-9"))
    }

    // MARK: - hz:be9ff982:D1: los ya pagados en línea que esperan a que la clienta llegue

    private fun pagadoAlLlegar(orderId: String = "o1", extra: String = ""","pagado":true""") =
        """{"clave":"p:$orderId","guardadoId":null,"orderId":"$orderId","folio":"W4K7","customerName":"Ana","total":84.5,"lines":[],"desenlace":null$extra}"""

    private suspend fun alLlegar(vararg renglones: String): List<GuardadoParaCaja> {
        server.enqueue(MockResponse().setBody(toPay("[${renglones.joinToString(",")}]", """{"toPay":0,"toDeliver":0,"alLlegar":${renglones.size}}""")))
        return repo.porPagar(conLatido = false).getOrThrow().alLlegar
    }

    @Test
    fun `P1 que renglon es lo dice orderId y nunca pagado`() = runTest {
        val l = alLlegar(
            pagadoAlLlegar("o1"),
            pagadoAlLlegar("o2", ""","pagado":false"""),
            guardado(),
            // Imposible hoy; si llega, sin cuenta no hay nada pagado que entregar.
            guardado(""","orderId":null,"pagado":true""").replace("g1", "g2"),
        )
        assertEquals(listOf("p:o1", "p:o2", "g:g1", "g:g2"), l.map { it.clave })
        assertEquals(listOf(null, null, "g1", "g2"), l.map { it.guardadoId })
        assertEquals(listOf("o1", "o2", null, null), l.map { it.orderId })
        assertEquals(listOf(true, false, false, false), l.map { it.pagado })
        assertEquals("con cuenta no se queda con el id del guardado: por él se cobra y se cancela",
            null, alLlegar(pagadoAlLlegar().replace(""""guardadoId":null""", """"guardadoId":"g9"""")).single().guardadoId)
    }

    @Test
    fun `P1 con un SERVIDOR viejo el renglon es el guardado de siempre`() = runTest {
        val g = alLlegar(guardado()).single()
        assertEquals("g1", g.guardadoId)
        assertEquals("g:g1", g.clave)
        assertNull(g.orderId)
        assertFalse(g.pagado)
    }

    @Test
    fun `un pagado vencido o cancelado trae su desenlace y uno sin cuenta ni guardado se salta`() = runTest {
        val l = alLlegar(
            pagadoAlLlegar("o1", ""","pagado":true,"vencido":true""").replace(""""desenlace":null""", """"desenlace":"VENCIDO""""),
            pagadoAlLlegar("o2").replace(""""desenlace":null""", """"desenlace":"CANCELADO""""),
            """{"guardadoId":null,"orderId":null,"folio":"X1X1","total":1,"lines":[],"desenlace":null}""",
        )
        assertEquals(
            listOf("o1" to DesenlaceDeGuardado.VENCIDO, "o2" to DesenlaceDeGuardado.CANCELADO),
            l.map { it.orderId to it.desenlace },
        )
    }

    private suspend fun yaLlegoPagado(data: String): ResultadoYaLlegoPagado {
        server.enqueue(yaLlegoCon(data))
        return repo.yaLlegoPagado("o1")
    }

    @Test
    fun `P1 Ya llego de un pagado va a la ruta de su cuenta, sin cuerpo o con el PIN`() = runTest {
        yaLlegoPagado("""{"outcome":"OK","orderId":"o1","folio":"W4K7","pagado":true,"estadoFolio":"POR_ENTREGAR"}""")
        val r = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertTrue(r.path!!.endsWith("/mobile/venues/v1/online-orders/o1/ya-llego"))
        assertEquals("{}", r.body.readUtf8())
        assertNull("sólo la llevan las lecturas", r.getHeader("x-online-orders-pagados-al-llegar"))

        server.enqueue(yaLlegoCon("""{"outcome":"CONFIRMANDO_PAGO","orderId":"o1","folio":"W4K7","pagado":false}"""))
        repo.yaLlegoPagado("o1", "tok", 1L)
        assertEquals("""{"autorizacion":"tok"}""", server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
    }

    @Test
    fun `P1 cada respuesta de Ya llego de un pagado, y ninguna es cobrar`() = runTest {
        fun y(outcome: String, estado: String?, pagado: Boolean? = true, extra: String = "") =
            """{"outcome":"$outcome","orderId":"o1","folio":"W4K7"${pagado?.let { ""","pagado":$it""" }.orEmpty()}${estado?.let { ""","estadoFolio":"$it"""" }.orEmpty()}$extra}"""
        val r = ResultadoYaLlegoPagado.Desconocido
        for ((data, esperado) in listOf(
            y("OK", "POR_ENTREGAR") to ResultadoYaLlegoPagado.Entregar,
            // El reenvío con el mismo PIN, y otra caja que ya lo había marcado.
            y("OK", "POR_ENTREGAR", extra = ""","aplicadoAqui":true""") to ResultadoYaLlegoPagado.Entregar,
            y("OK", "ENTREGADO", extra = ""","aplicadoAqui":true""") to ResultadoYaLlegoPagado.YaEntregado,
            y("YA_LLEGO", "POR_ENTREGAR") to ResultadoYaLlegoPagado.Entregar,
            y("YA_LLEGO", "ENTREGADO") to ResultadoYaLlegoPagado.YaEntregado,
            y("YA_LLEGO", "CANCELADO") to ResultadoYaLlegoPagado.SeCancelo,
            y("CANCELADO", null, pagado = null) to ResultadoYaLlegoPagado.SeCancelo,
            y("VENCIDO_PAGADO", null) to ResultadoYaLlegoPagado.Vencido,
            y("CONFIRMANDO_PAGO", null, pagado = false) to ResultadoYaLlegoPagado.ConfirmandoPago,
            // Lo que no puede ser no se adivina, y nunca invita a cobrar.
            y("YA_LLEGO", "POR_PAGAR") to r,
            y("OK", "POR_PAGAR", pagado = false, extra = ""","puedeCobrar":true""") to r,
            y("OK", "POR_ENTREGAR", pagado = false) to r,
            y("OK", "POR_ENTREGAR", pagado = null) to r,
            y("OK", null) to r,
            y("YA_LLEGO", "EN_ESPERA") to r,
            y("CAMBIO_DE_TOTAL", null, extra = ""","antes":"84.00","ahora":"90.00"""") to r,
            y("VENCIDO", null) to r,
            y("OTRO", null) to r,
        )) assertEquals(data, esperado, yaLlegoPagado(data))
    }

    @Test
    fun `P1 los rechazos y la falta de respuesta de Ya llego de un pagado`() = runTest {
        suspend fun con(codigo: Int, cuerpo: String): ResultadoYaLlegoPagado {
            server.enqueue(MockResponse().setResponseCode(codigo).setBody(cuerpo))
            return repo.yaLlegoPagado("o1", "tok", 1L)
        }
        val falta = "La cuenta de este pedido cambió y le falta un pago. Pídele al gerente que la revise en el panel."
        assertEquals(ResultadoYaLlegoPagado.FaltaUnPago(falta),
            con(409, """{"error":"Conflict","message":"$falta","code":"PAYMENT_REQUIRED"}"""))
        assertEquals(ResultadoYaLlegoPagado.YaNoEsta, con(404, """{"message":"x","code":"ORDER_NOT_FOUND"}"""))
        assertEquals(ResultadoYaLlegoPagado.SinPermiso, con(403, """{"error":"Forbidden","message":"Permission 'orders:update' required"}"""))
        assertEquals(ResultadoYaLlegoPagado.NoSirveElPin("Ese PIN ya no autoriza esta acción"),
            con(403, """{"error":"Ese PIN ya no autoriza esta acción","code":"AUTORIZACION_NO_SIRVE"}"""))
        for (codigo in listOf(400, 404, 409)) {
            assertEquals("$codigo", ResultadoYaLlegoPagado.Rechazo, con(codigo, """{"message":"otra cosa"}"""))
        }
        for (codigo in listOf(408, 429, 500, 503)) {
            assertEquals("$codigo", ResultadoYaLlegoPagado.SinRespuesta, con(codigo, "{}"))
        }
        for (cuerpo in listOf("", "no es json", """{"success":true}""")) {
            assertEquals("200 «$cuerpo»", ResultadoYaLlegoPagado.SinRespuesta, con(200, cuerpo))
        }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals(ResultadoYaLlegoPagado.SinRespuesta, repo.yaLlegoPagado("o1"))
    }
}
