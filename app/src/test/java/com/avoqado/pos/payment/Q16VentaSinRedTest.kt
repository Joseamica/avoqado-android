package com.avoqado.pos.payment

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.database.Q15_PAYMENT_REVIEW_SQL
import com.avoqado.pos.payment.Q16PrecioCapturadoTest.Companion.VENUE
import com.avoqado.pos.payment.data.*
import io.mockk.coEvery
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Servidor falso con la idempotencia del de verdad (`order.mobile.service.ts`): UNA orden por `externalId`
 * (`createOrderWithItems`) y UN pago por `idempotencyKey` (`payCashOrder`), aunque lleguen varias peticiones
 * con las mismas identidades. Los cortes simulan la respuesta perdida antes o después de que el servidor guarde.
 */
class ServidorFalso : Dispatcher() {
    enum class Corte { ANTES_DEL_COMMIT, DESPUES_DEL_COMMIT }
    val ordenes = linkedMapOf<String, String>()      // externalId → orderId
    val mercancia = mutableMapOf<String, Int>()      // orderId → total SIN propina, en centavos
    val pagos = linkedMapOf<String, JSONObject>()    // idempotencyKey → pago
    val peticiones = mutableListOf<Pair<String, JSONObject>>()
    var corteOrden: Corte? = null
    var cortePago: Corte? = null
    /** Precio con que el servidor valora la orden al crearla (cambió mientras no había red); null = el del pedido. */
    var precio: Int? = null
    var rechazoDeOrden: Int? = null
    /** hz:77672fb6:D2: `externalId` → código con que un INTERMEDIARIO (proxy, límite de peticiones) contesta `/orders` sin llegar al
     *  servidor: JSON propio y SIN `X-Correlation-ID`, que el servidor de verdad pone en cada respuesta. No crea nada. */
    val rechazosDelCamino: MutableMap<String, Int> = java.util.concurrent.ConcurrentHashMap() // D2: la prueba lo cambia y MockWebServer lo lee en su hilo
    /** Llaves cuyo `/pay` responde 2xx SIN el pago (identidad desconocida ⇒ la fila queda retenida, no aplicada). */
    val sinIdentidad = mutableSetOf<String>()
    /** Código con que responde `/sync/recovery` (500 persistente, sesión…); null = responde bien. */
    var recuperacionCaida: Int? = null
    /** `/sync/recovery` sin respuesta: lee la petición y corta la conexión sin contestar (IOException del lado del POS).
     *  Ojo: `DISCONNECT_AT_START` devuelto por un `Dispatcher` propio NO se aplica (MockWebServer contesta 200 vacío). */
    var recuperacionSinRespuesta = false
    /** Código con que responden `/pay` y `/fast` (servidor caído para cobros); null = responden bien. */
    var cobrosCaidos: Int? = null
    /** hz:77672fb6:D6: `idempotencyKey` → código con que un intermediario contesta SÓLO el `/pay` de esa venta (sin llegar al servidor). */
    val rechazosDelCaminoAlCobrar: MutableMap<String, Int> = java.util.concurrent.ConcurrentHashMap() // D2: la prueba lo cambia y MockWebServer lo lee en su hilo
    /** hz:7790b122:D2 (Codex r2 #3): los rechazos del camino llegan con sus encabezados y la conexión se corta a medio cuerpo. */
    @Volatile var caminoConCuerpoCortado = false
    private fun delCamino(code: Int) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json")
        .setBody("""{"message":"Too Many Requests","detalle":"${"x".repeat(4096)}"}""")
        .apply { if (caminoConCuerpoCortado) setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
    /** hz:7790b122:D3: `/pay` contesta 404 con JSON. `true` = nuestra API (trae `X-Correlation-ID`); `false` = un intermediario (no la trae). */
    @Volatile var cobro404EnJsonDeLaApi: Boolean? = null
    @Synchronized fun de(tipo: String) = peticiones.filter { it.first == tipo }.map { it.second }
    @Synchronized override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.path!!
        // clone(): la prueba vuelve a leer el mismo cuerpo con takeRequest().
        val body = request.body.clone().readUtf8().let { if (it.isBlank()) JSONObject() else JSONObject(it) }
        val corte = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        return when {
            path.endsWith("/sync/recovery") -> {
                peticiones += "recovery" to body
                if (recuperacionSinRespuesta) return corte
                recuperacionCaida?.let { return MockResponse().setResponseCode(it) }
                val ids = body.getJSONArray("externalOrderIds")
                val found = (0 until ids.length()).mapNotNull { i ->
                    ordenes[ids.getString(i)]?.let { JSONObject().put("externalId", ids.getString(i)).put("orderId", it) }
                }
                ok("""{"data":{"intents":[],"orders":${JSONArray(found)}}}""")
            }
            path.endsWith("/orders") -> {
                peticiones += "orders" to body
                rechazosDelCamino[body.optString("externalId")]?.let { return delCamino(it) }
                rechazoDeOrden?.let {
                    // El servidor de verdad pone `X-Correlation-ID` en CADA respuesta (`requestLogger.ts`, D14).
                    return MockResponse().setResponseCode(it).setHeader("Content-Type", "application/json; charset=utf-8")
                        .setHeader("X-Correlation-ID", "c0rr3l4c10n").setBody("""{"success":false,"message":"Producto no encontrado"}""")
                }
                if (corteOrden == Corte.ANTES_DEL_COMMIT) return corte
                val id = ordenes.getOrPut(body.getString("externalId")) { "orden-${ordenes.size + 1}" }
                mercancia.getOrPut(id) { precio ?: (body.optInt("total") - body.optInt("tip")) }
                if (corteOrden == Corte.DESPUES_DEL_COMMIT) corte else ok("""{"success":true,"order":{"id":"$id"}}""")
            }
            path.endsWith("/pay") -> {
                peticiones += "pay" to body
                cobro404EnJsonDeLaApi?.let { deLaApi ->
                    return MockResponse().setResponseCode(404).setHeader("Content-Type", "application/json")
                        .apply { if (deLaApi) setHeader("X-Correlation-ID", "c0rr3l4c10n") }.setBody("""{"message":"Not Found"}""")
                }
                cobrosCaidos?.let { return MockResponse().setResponseCode(it) }
                rechazosDelCaminoAlCobrar[body.optString("idempotencyKey")]?.let {
                    return if (caminoConCuerpoCortado) delCamino(it) else MockResponse().setResponseCode(it)
                }
                if (cortePago == Corte.ANTES_DEL_COMMIT) return corte
                if (body.getString("idempotencyKey") in sinIdentidad) return ok("""{"success":true}""")
                val orderId = path.substringBeforeLast("/pay").substringAfterLast("/orders/")
                val pago = pagos.getOrPut(body.getString("idempotencyKey")) {
                    val merch = mercancia.getValue(orderId); val tip = body.getInt("tip")
                    // Como `payCashOrder`: se registra a lo más lo que la cuenta debe; el resto es cambio.
                    val aplicado = minOf(body.getInt("amount"), merch)
                    JSONObject().put("paymentId", "pago-${pagos.size + 1}").put("orderId", orderId).put("status", "COMPLETED")
                        .put("amount", aplicado).put("tipAmount", tip).put("changeCents", body.getInt("amount") - aplicado)
                        .apply {
                            if (body.has("tenderTypeId")) put("tenderTypeId", body.getString("tenderTypeId")).put("tenderRevision", body.getInt("tenderRevision"))
                            else put("method", body.getString("method"))
                        }
                        .put("orderTotalCents", merch + tip).put("remainingBalanceCents", maxOf(0, merch - aplicado))
                        .put("orderPaymentStatus", if (aplicado >= merch) "PAID" else "PARTIAL")
                }
                if (cortePago == Corte.DESPUES_DEL_COMMIT) corte else ok(JSONObject().put("success", true).put("payment", pago).toString())
            }
            path.endsWith("/fast") -> {
                peticiones += "fast" to body
                cobrosCaidos?.let { return MockResponse().setResponseCode(it) }
                // Como `/fast`: un pago por llave; responde en PESOS (no centavos).
                fun pesos(cents: Int) = java.math.BigDecimal(cents).movePointLeft(2).toPlainString()
                val pago = pagos.getOrPut(body.getString("idempotencyKey")) {
                    JSONObject().put("id", "pago-${pagos.size + 1}").put("orderId", "rapida-${pagos.size + 1}").put("status", "COMPLETED")
                        .put("amount", pesos(body.getInt("amount"))).put("tipAmount", pesos(body.getInt("tip"))).put("method", body.getString("method"))
                }
                ok(JSONObject().put("success", true).put("data", pago).toString())
            }
            else -> MockResponse().setResponseCode(404)
        }
    }
    private fun ok(body: String) = MockResponse().setResponseCode(200).setBody(body)
}

/**
 * Despachador que DETIENE el primer arranque hasta que llega el segundo (o 1 s): abre, a propósito, la ventana entre
 * «¿hay un drenado activo?» y «lo asigno» de `syncNow` (N4). Hilos de fondo (daemon) para no retener la JVM de pruebas.
 */
class Portero : CoroutineDispatcher() {
    private val hilos = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
    private val segundo = java.util.concurrent.CountDownLatch(1)
    private val llegadas = java.util.concurrent.atomic.AtomicInteger()
    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        when (llegadas.incrementAndGet()) {
            1 -> segundo.await(1, java.util.concurrent.TimeUnit.SECONDS)
            2 -> segundo.countDown()
        }
        hilos.execute(block)
    }
}

/** Q16 (2.24.1): la venta de mostrador cobrada sin red se manda al volver la red. Servicio, HTTP y SQL en disco reales. */
@OptIn(ExperimentalCoroutinesApi::class)
class Q16VentaSinRedTest {
    @get:Rule val main = MainDispatcherRule()
    /** Una prueba de la cola que se cuelga FALLA con la pila del hilo atorado, en vez de colgar la corrida entera. */
    @get:Rule val tope: org.junit.rules.Timeout = org.junit.rules.Timeout.builder()
        .withTimeout(90, java.util.concurrent.TimeUnit.SECONDS).withLookingForStuckThread(true).build()

    private fun Q16PrecioCapturadoTest.Fixture.arrancar(falso: ServidorFalso = ServidorFalso()): ServidorFalso {
        server.dispatcher = falso
        service.usarContextoDeSincronizacion(Dispatchers.Unconfined)
        return falso
    }
    private suspend fun PaymentSyncService.vuelta() { syncNow(); esperarSincronizacionActualQ16() }
    private suspend fun PaymentSyncService.primera() { start(); esperarSincronizacionActualQ16() }

    /** El proceso muere y la app vuelve a abrir: servicio nuevo sobre el MISMO disco; el backoff ya pasó. */
    private suspend fun Q16PrecioCapturadoTest.Fixture.reiniciar(anterior: PaymentSyncService): PaymentSyncService {
        anterior.stop(); reopen(); sql("UPDATE pending_payments SET lastRetryAt=0")
        return PaymentSyncService(dao, storage, client, network, drawer, outbox, io.mockk.mockk<com.avoqado.pos.payment.data.CashPaymentRepository>(relaxed = true)).also {
            it.usarContextoDeSincronizacion(Dispatchers.Unconfined); it.primera()
        }
    }

    /** UNA orden y UN pago en el servidor, con la identidad de la fila en CADA petición, y la captura intacta. */
    private fun Q16PrecioCapturadoTest.Fixture.unaOrdenYUnPago(falso: ServidorFalso, key: String, antes: Map<String, Any?>) {
        assertEquals(listOf(key), falso.ordenes.keys.toList())
        assertEquals(listOf(key), falso.pagos.keys.toList())
        assertTrue(falso.de("orders").all { it.getString("externalId") == key })
        assertTrue(falso.de("pay").all { it.getString("idempotencyKey") == key && it.getInt("amount") == 10000 && it.getInt("tip") == 500 })
        val fila = row(key)
        assertEquals("SYNCED", fila["syncStatus"]); assertNull(fila["q15Reason"]); assertNull(fila["orderId"])
        assertEquals(antes["original"], fila["original"]); assertEquals(antes["q15CaptureJson"], fila["q15CaptureJson"])
    }

    @Test fun `FIFO A y B sin red se mandan en orden con su orden y su pago cada una`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar(); val a = f.venta("venta-A"); val b = f.venta("venta-B")
            f.service.primera()
            assertEquals(listOf("orders" to a, "pay" to a, "orders" to b, "pay" to b),
                falso.peticiones.map { (tipo, body) -> tipo to (if (tipo == "orders") body.getString("externalId") else body.getString("idempotencyKey")) })
            assertEquals("SYNCED", f.row(a)["syncStatus"]); assertEquals("SYNCED", f.row(b)["syncStatus"])
            assertEquals(2, falso.ordenes.size); assertEquals(2, falso.pagos.size)
        }
    }

    @Test fun `FIFO si A falla por red B no se adelanta`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { corteOrden = ServidorFalso.Corte.ANTES_DEL_COMMIT }
            val a = f.venta("venta-A"); val b = f.venta("venta-B"); val antesB = f.row(b)
            f.service.primera()
            assertTrue(falso.peticiones.isNotEmpty())
            assertTrue(falso.peticiones.all { (tipo, body) -> tipo == "orders" && body.getString("externalId") == a })
            assertTrue(falso.ordenes.isEmpty()); assertTrue(falso.pagos.isEmpty())
            // D67: el primer corte cuenta (arranca la ventana); los siguientes de la ventana ya no.
            assertEquals(1, (f.row(a)["retryCount"] as Number).toInt()); assertEquals("PENDING", f.row(a)["syncStatus"])
            assertEquals(antesB, f.row(b))
        }
    }

    @Test fun `C6 corte despues de guardar la orden y reinicio dan una orden y un pago`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { corteOrden = ServidorFalso.Corte.DESPUES_DEL_COMMIT }
            val key = f.venta("venta-A"); val antes = f.row(key)
            f.service.primera()
            assertEquals(1, falso.ordenes.size); assertTrue(falso.pagos.isEmpty()); assertEquals("PENDING", f.row(key)["syncStatus"])
            falso.corteOrden = null
            f.reiniciar(f.service).stop()
            assertTrue(falso.de("orders").size >= 2); assertEquals(1, falso.de("pay").size)
            f.unaOrdenYUnPago(falso, key, antes)
        }
    }

    @Test fun `C6 corte entre crear y pagar y reinicio dan una orden y un pago`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { cortePago = ServidorFalso.Corte.ANTES_DEL_COMMIT }
            val key = f.venta("venta-A"); val antes = f.row(key)
            f.service.primera()
            assertEquals(1, falso.ordenes.size); assertTrue(falso.pagos.isEmpty()); assertEquals("PENDING", f.row(key)["syncStatus"])
            falso.cortePago = null
            f.reiniciar(f.service).stop()
            assertEquals(2, falso.de("orders").size)
            f.unaOrdenYUnPago(falso, key, antes)
        }
    }

    @Test fun `C6 corte despues de guardar el pago y reinicio no cobran dos veces`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { cortePago = ServidorFalso.Corte.DESPUES_DEL_COMMIT }
            val key = f.venta("venta-A"); val antes = f.row(key)
            f.service.primera()
            assertEquals(1, falso.pagos.size); assertEquals("PENDING", f.row(key)["syncStatus"])
            falso.cortePago = null
            f.reiniciar(f.service).stop()
            assertTrue(falso.de("pay").size >= 2)
            f.unaOrdenYUnPago(falso, key, antes)
        }
    }

    // Ronda 1 (controlador): la fila que se suelta se manda en la MISMA vuelta, y la venta de detrás también.
    @Test fun `retenida por la 2240 con recuperacion vacia se suelta y se manda en la misma vuelta con la venta de detras`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar(); f.service.primera(); assertTrue(falso.peticiones.isEmpty())
            val a = f.venta("venta-A"); f.retenerComo2240(a); val b = f.venta("venta-B")
            val antesA = f.row(a); val antesB = f.row(b)
            f.service.vuelta()   // UNA sola llamada a syncNow
            assertEquals(listOf("recovery" to a, "orders" to a, "pay" to a, "orders" to b, "pay" to b), falso.peticiones.map { (tipo, body) ->
                tipo to when (tipo) { "recovery" -> body.getJSONArray("externalOrderIds").getString(0); "orders" -> body.getString("externalId"); else -> body.getString("idempotencyKey") }
            })
            assertEquals(listOf(a, b), falso.ordenes.keys.toList()); assertEquals(listOf(a, b), falso.pagos.keys.toList())
            for ((key, antes) in listOf(a to antesA, b to antesB)) {
                val fila = f.row(key)
                assertEquals(key, "SYNCED", fila["syncStatus"]); assertNull(key, fila["q15Reason"]); assertNull(key, fila["orderId"])
                assertEquals(key, antes["original"], fila["original"]); assertEquals(key, antes["q15CaptureJson"], fila["q15CaptureJson"])
                assertEquals(key, 10000, falso.pagos.getValue(key).getInt("amount")); assertEquals(key, 500, falso.pagos.getValue(key).getInt("tipAmount"))
            }
        }
    }

    @Test fun `C7 sin evidencia completa no se crea orden ni se cobra y la recuperacion vacia no la suelta`() = runTest {
        val otro = """{"externalId":"otra-llave","items":[{"productId":"original-product","quantity":1}]}"""
        val casos: List<Pair<String, (Q16PrecioCapturadoTest.Fixture) -> Unit>> = listOf(
            "captura sin pedido" to { f -> f.seed(captured = null) },
            "externalId discordante" to { f -> f.seed(captured = otro) },
            "orderId vacio" to { f -> f.seed(); f.sql("UPDATE pending_payments SET orderId='',capturedOrderRef=''") },
            "alias durable de Mesas" to { f -> coEvery { f.outbox.aliasDurableQ16(VENUE, "local-order") } returns "server-order"; f.seed(order = "local-order") },
            "FAST con articulos" to { f -> f.seed(kind = "FAST", items = """[{"productId":"original-product","quantity":1}]""") },
        )
        for ((caso, siembra) in casos) Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar(); siembra(f); val antes = f.row()
            f.service.primera(); f.service.vuelta(); f.service.vuelta()
            val fila = f.row()
            assertEquals(caso, ConciliacionDelCobro.PRICE_PROOF_PENDING, fila["q15Reason"]); assertEquals(caso, "PENDING", fila["syncStatus"])
            assertTrue(caso, falso.de("orders").isEmpty()); assertTrue(caso, falso.de("pay").isEmpty())
            assertTrue(caso, falso.ordenes.isEmpty() && falso.pagos.isEmpty())
            for (k in listOf("original", "q15CaptureJson", "orderId", "retryCount", "lastRetryAt")) assertEquals("$caso $k", antes[k], fila[k])
        }
    }

    @Test fun `precio que subio mientras no habia red registra lo cobrado una vez y deja el aviso al gerente`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { precio = 12000 }
            val key = f.venta("venta-A"); val antes = f.row(key)
            f.service.primera(); f.service.vuelta()
            val fila = f.row(key)
            assertEquals("SYNCED", fila["syncStatus"]); assertEquals(ConciliacionDelCobro.DIFERENCIA, fila["q15Reason"])
            assertEquals(listOf("orders", "pay"), falso.peticiones.map { it.first })
            assertEquals(1, falso.pagos.size); assertEquals(10000, falso.pagos.getValue(key).getInt("amount"))
            val resultado = JSONObject(fila["q15ResultJson"] as String)
            assertEquals(10000, resultado.getInt("totalAlCobrarCents")); assertEquals(12000, resultado.getInt("totalEnElServidorCents"))
            assertEquals("totalDeLaOrden", resultado.getJSONArray("camposDiferentes").getString(0))
            assertEquals(antes["original"], fila["original"]); assertEquals(antes["q15CaptureJson"], fila["q15CaptureJson"])
            assertEquals(1, f.sql(Q15_PAYMENT_REVIEW_SQL, mapOf("venueId" to VENUE, "id" to key, "actor" to "manager", "rol" to "MANAGER", "ahora" to 9)))
        }
    }

    // Ronda Codex código (P1-4): la 2.24.0 creó la orden a $120 y se perdió la respuesta; la recuperación la ADOPTA (la fila
    // ya trae `orderId`). La regla del total se decide con la CAPTURA (nació sin orden), no con la fila.
    private fun adoptadaConPrecio(precioEnElServidor: Int, revisa: (Map<String, Any?>) -> Unit) = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val key = f.venta("venta-A"); f.retenerComo2240(key); val antes = f.row(key)
            falso.ordenes[key] = "orden-1"; falso.mercancia["orden-1"] = precioEnElServidor
            f.service.primera(); f.service.vuelta(); f.service.vuelta()
            val fila = f.row(key)
            assertEquals(listOf("recovery", "pay"), falso.peticiones.map { it.first })
            assertEquals(listOf(key), falso.pagos.keys.toList()); assertEquals(10000, falso.pagos.getValue(key).getInt("amount"))
            assertEquals("SYNCED", fila["syncStatus"]); assertEquals("orden-1", fila["orderId"])
            assertEquals(antes["original"], fila["original"]); assertEquals(antes["q15CaptureJson"], fila["q15CaptureJson"])
            revisa(fila)
        }
    }
    @Test fun `adoptada por la recuperacion con precio que subio registra lo cobrado una vez y deja el aviso al gerente`() =
        adoptadaConPrecio(12000) { fila ->
            assertEquals(ConciliacionDelCobro.DIFERENCIA, fila["q15Reason"])
            val resultado = JSONObject(fila["q15ResultJson"] as String)
            assertEquals("totalDeLaOrden", resultado.getJSONArray("camposDiferentes").getString(0))
            assertEquals(10000, resultado.getInt("totalAlCobrarCents")); assertEquals(12000, resultado.getInt("totalEnElServidorCents"))
        }
    @Test fun `adoptada por la recuperacion con el mismo precio no deja aviso`() =
        adoptadaConPrecio(10000) { fila ->
            assertNull(fila["q15Reason"]); assertFalse((fila["q15ResultJson"] as String).contains("totalAlCobrarCents"))
        }

    // Ronda Codex código (P1-3): C7 con recuperación NO vacía. La captura dice la venta «otra-llave» y el pedido de la fila
    // «original-key»; aunque el servidor SÍ tenga la orden «original-key», no se adopta ni se cobra.
    @Test fun `C7 externalId discordante con la orden del pedido ya en el servidor no se adopta ni se cobra`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { ordenes["original-key"] = "orden-B"; mercancia["orden-B"] = 10005 }
            f.seed(captured = """{"externalId":"otra-llave","items":[{"productId":"original-product","quantity":1}]}""")
            val antes = f.row()
            f.service.primera(); f.service.vuelta(); f.service.vuelta()
            val fila = f.row()
            assertTrue(falso.de("recovery").isNotEmpty())
            assertTrue(falso.de("orders").isEmpty()); assertTrue(falso.de("pay").isEmpty()); assertTrue(falso.pagos.isEmpty())
            assertEquals(ConciliacionDelCobro.PRICE_PROOF_PENDING, fila["q15Reason"]); assertEquals("PENDING", fila["syncStatus"])
            for (k in listOf("original", "q15CaptureJson", "orderId", "retryCount", "lastRetryAt")) assertEquals(k, antes[k], fila[k])
        }
    }

    // Adenda (founder, 16-oct): una venta RETENIDA no tapa la cola; sólo esperan las de su misma orden.
    private fun Q16PrecioCapturadoTest.Fixture.sinEvidencia(id: String) = sql("UPDATE pending_payments SET q15CaptureJson=NULL WHERE id=:id", mapOf("id" to id))
    private fun ServidorFalso.cobrosDe(key: String) = (de("pay") + de("fast")).filter { it.getString("idempotencyKey") == key }

    @Test fun `la del founder venta con productos retenida no detiene la de importe libre de detras`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val a = f.venta("venta-A", subtotal = 16000, tip = 0); f.sinEvidencia(a)
            val b = f.importeLibre("venta-B", 4500)
            f.service.primera()
            assertEquals(ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA, f.row(a)["q15Reason"]); assertEquals("PENDING", f.row(a)["syncStatus"])
            assertTrue(falso.cobrosDe(a).isEmpty()); assertTrue(falso.de("orders").isEmpty())
            assertEquals(listOf("fast" to b), falso.peticiones.map { (tipo, body) -> tipo to body.getString("idempotencyKey") })
            assertEquals(4500, falso.pagos.getValue(b).getString("amount").let { java.math.BigDecimal(it).movePointRight(2).toInt() })
            assertEquals("SYNCED", f.row(b)["syncStatus"]); assertNull(f.row(b)["q15Reason"])
        }
    }

    @Test fun `la retenida detiene sola a las filas de su misma orden`() = runTest {
        val casos: List<Pair<String, suspend (Q16PrecioCapturadoTest.Fixture) -> Pair<String, String>>> = listOf(
            "mismo pedido (externalId)" to { f -> f.venta("abono-1", orden = "venta-A").also { f.sinEvidencia(it) } to f.venta("abono-2", orden = "venta-A") },
            "misma orden del servidor" to { f ->
                f.seed("p1", order = "server-order", request = """{"externalId":"pedido-1","items":[]}"""); f.sinEvidencia("p1")
                f.seed("p2", order = "server-order", request = """{"externalId":"pedido-2","items":[]}"""); "p1" to "p2"
            },
        )
        for ((caso, siembra) in casos) Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar(); val (a, b) = siembra(f); val antesB = f.row(b)
            f.service.primera(); f.service.vuelta()
            assertEquals(caso, ConciliacionDelCobro.CAPTURA_SIN_EVIDENCIA, f.row(a)["q15Reason"])
            assertTrue(caso, falso.peticiones.isEmpty())
            assertEquals(caso, antesB, f.row(b))
        }
    }

    @Test fun `sin hambre diez retenidas al frente no dejan fuera a la de detras y cada una pide una recuperacion`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val retenidas = (0 until 10).map { i -> "r$i".also { id ->
                f.seed(id, request = """{"externalId":"orden-$i","items":[{"productId":"p","quantity":1}]}""",
                    captured = """{"externalId":"otra-$i","items":[{"productId":"p","quantity":1}]}""")
                f.retenerComo2240(id)
            } }
            val z = f.venta("venta-Z")
            f.service.primera()
            assertEquals("SYNCED", f.row(z)["syncStatus"]); assertEquals(1, falso.cobrosDe(z).size)
            assertEquals(listOf("orders", "pay"), falso.peticiones.filter { it.first != "recovery" }.map { it.first })
            val consultas = falso.de("recovery").map { it.getJSONArray("externalOrderIds").getString(0) }
            // Como conjunto (ordenado): las 10 comparten `createdAt` y su desempate no es parte de la regla.
            assertEquals((0 until 10).map { "orden-$it" }, consultas.sorted())
            for (id in retenidas) { assertEquals(id, ConciliacionDelCobro.PRICE_PROOF_PENDING, f.row(id)["q15Reason"]); assertEquals(id, "PENDING", f.row(id)["syncStatus"]) }
        }
    }

    // Ronda de arreglos 1: la venta que el ENVÍO deja retenida (2xx sin identidad ⇒ `!aplicado`) tampoco detiene a la de detrás,
    // y no se vuelve a mandar en la vuelta siguiente.
    @Test fun `2xx sin identidad retiene la venta y la de importe libre de detras se manda`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val a = f.venta("venta-A"); falso.sinIdentidad += a
            val b = f.importeLibre("venta-B", 4500)
            f.service.primera()   // UNA vuelta: B sale en la misma en que A quedó retenida
            assertEquals(ConciliacionDelCobro.RESULTADO_NO_COMPROBADO, f.row(a)["q15Reason"]); assertEquals("PENDING", f.row(a)["syncStatus"])
            assertEquals(1, falso.cobrosDe(b).size); assertEquals("SYNCED", f.row(b)["syncStatus"]); assertNull(f.row(b)["q15Reason"])
            f.service.vuelta()
            assertEquals(1, falso.cobrosDe(a).size); assertEquals(ConciliacionDelCobro.RESULTADO_NO_COMPROBADO, f.row(a)["q15Reason"])
        }
    }

    // Ronda de arreglos 1 (MINOR 1): si no se puede leer el alias de una fila, la vuelta se CORTA (como antes de la adenda):
    // seguir con menos identidades dejaría cobrar antes una fila posterior de la misma cuenta de Mesas.
    @Test fun `si falla leer el alias de la retenida se corta la vuelta y no se cobra la de su misma cuenta`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { mercancia["server-order"] = 10005 }
            coEvery { f.outbox.aliasDurableQ16(VENUE, "local-order") } throws IllegalStateException("disco de prueba")
            f.seed("p1", order = "local-order", request = """{"externalId":"pedido-1","items":[]}""")
            f.seed("p2", order = "server-order", request = """{"externalId":"pedido-2","items":[]}"""); val antesB = f.row("p2")
            f.service.primera(); f.service.vuelta()
            assertTrue(falso.cobrosDe("p2").isEmpty()); assertTrue(falso.peticiones.isEmpty())
            assertEquals(antesB, f.row("p2"))
        }
    }

    // MARK: - Ronda de arreglos 2 (Codex 2.ª pasada, N1–N6)

    /** La fila de atrás, de la orden `orden`, con su propio pedido y creada DESPUÉS (sin depender de desempates). */
    private fun Q16PrecioCapturadoTest.Fixture.deLaOrden(id: String, orden: String): Map<String, Any?> {
        seed(id, order = orden, request = """{"externalId":"pedido-$id","items":[]}""")
        sql("UPDATE pending_payments SET createdAt=:t WHERE id=:id", mapOf("t" to System.currentTimeMillis() + 60_000, "id" to id))
        return row(id)
    }

    // N3: la retención DENTRO del envío (alias no comprobado) deja la fila PENDIENTE con su marca, en la misma escritura;
    // si quedara SYNCING, la vuelta siguiente no la vería y la de su misma orden se cobraría.
    @Test fun `retenida en el envio queda PENDIENTE con su marca y la de su misma orden sigue esperando en la segunda vuelta`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { mercancia["server-1"] = 10005 }
            f.seed("pA", order = "local-1"); f.sql("UPDATE pending_payments SET orderId='server-1' WHERE id='pA'")
            val antesB = f.deLaOrden("pB", "server-1")
            f.service.primera(); f.service.vuelta()
            assertEquals("PENDING", f.row("pA")["syncStatus"]); assertEquals(ConciliacionDelCobro.PRICE_PROOF_PENDING, f.row("pA")["q15Reason"])
            assertTrue(falso.peticiones.isEmpty()); assertEquals(antesB, f.row("pB"))
        }
    }

    // N4: dos `syncNow()` a la vez (reconexión + reintento manual) hacen UN solo drenado: un envío por fila.
    @Test fun `dos syncNow a la vez hacen un solo drenado y un solo envio por fila`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar(); f.service.primera()
            val key = f.venta("venta-A")
            // Si corren dos drenados, los dos leen la fila PENDIENTE antes de que alguno la marque SYNCING.
            val barrera = java.util.concurrent.CyclicBarrier(2)
            coEvery { f.dao.updateStatus(any(), "SYNCING") } answers {
                runCatching { barrera.await(1, java.util.concurrent.TimeUnit.SECONDS) }
                f.sql("UPDATE pending_payments SET syncStatus=:s WHERE id=:id", mapOf("id" to firstArg<String>(), "s" to secondArg<String>())); Unit
            }
            f.service.usarContextoDeSincronizacion(Portero())
            val salida = java.util.concurrent.CountDownLatch(1)
            val hilos = List(2) { kotlin.concurrent.thread { salida.await(); f.service.syncNow() } }
            salida.countDown(); hilos.forEach { it.join() }
            f.service.esperarSincronizacionActualQ16()
            withContext(Dispatchers.Default) { withTimeoutOrNull(1500) { while (falso.de("pay").size < 2) delay(20) } }
            assertEquals(1, falso.de("orders").size); assertEquals(1, falso.de("pay").size)
            assertEquals("SYNCED", f.row(key)["syncStatus"])
        }
    }

    // N5 (regla final del controlador): un 500 PERSISTENTE de la recuperación es una respuesta del servidor ⇒ A sigue
    // retenida y la independiente B sale; si no, un 500 ligado a un externalId detendría la cola para siempre (H2).
    @Test fun `recuperacion con 500 persistente deja retenida a la venta y la independiente de detras sale`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { recuperacionCaida = 500 }
            val a = f.venta("venta-A"); f.retenerComo2240(a); val antesA = f.row(a)
            val b = f.importeLibre("venta-B", 4500)
            f.service.primera()
            assertEquals(listOf("recovery", "fast"), falso.peticiones.map { it.first })
            assertEquals("SYNCED", f.row(b)["syncStatus"]); assertEquals(antesA, f.row(a))
        }
    }

    // N5: la recuperación SIN respuesta (conexión cortada ⇒ IOException) es pausa: corta la vuelta y nadie gasta reintento.
    @Test fun `recuperacion sin respuesta corta la vuelta sin gastar reintentos y la independiente no se adelanta`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { recuperacionSinRespuesta = true }
            val a = f.venta("venta-A"); f.retenerComo2240(a); val antesA = f.row(a)
            val b = f.importeLibre("venta-B", 4500); val antesB = f.row(b)
            f.service.primera()
            assertTrue(falso.peticiones.isNotEmpty()); assertTrue(falso.peticiones.all { it.first == "recovery" })
            assertEquals(antesA, f.row(a)); assertEquals(antesB, f.row(b))
        }
    }

    // N5, control C1: con la recuperación en 500 y el cobro de B en 503, B sale, falla por el servidor y queda PENDIENTE
    // con su reintento normal (el transitorio de B corta la vuelta, como siempre); A no gasta reintento.
    @Test fun `recuperacion con 500 y cobro de la independiente en 503 dejan a B pendiente con su reintento normal`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { recuperacionCaida = 500; cobrosCaidos = 503 }
            val a = f.venta("venta-A"); f.retenerComo2240(a); val antesA = f.row(a)
            val b = f.importeLibre("venta-B", 4500)
            f.service.primera()
            assertEquals(listOf("recovery", "fast"), falso.peticiones.map { it.first })
            assertEquals("PENDING", f.row(b)["syncStatus"]); assertEquals(1, (f.row(b)["retryCount"] as Number).toInt())
            assertNull(f.row(b)["q15Reason"]); assertEquals(antesA, f.row(a))
        }
    }

    // N1: la recuperación ADOPTA la orden del servidor (S) de A, que sólo se identificaba por su `externalId`; B, de esa
    // misma cuenta y sólo con S, espera en la MISMA vuelta.
    @Test fun `adoptada por la recuperacion bloquea a la fila de su orden del servidor en la misma vuelta`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { ordenes["venta-A"] = "orden-S"; mercancia["orden-S"] = 10000 }
            val a = f.venta("venta-A"); f.retenerComo2240(a)
            val antesB = f.deLaOrden("pB", "orden-S")
            f.service.primera()
            assertEquals("orden-S", f.row(a)["orderId"])
            assertEquals(listOf("recovery"), falso.peticiones.map { it.first })
            assertEquals(antesB, f.row("pB"))
        }
    }

    // N1: el ENVÍO crea la orden (S) y termina retenido (2xx sin identidad): S entra a lo bloqueado y B, de S, espera.
    @Test fun `retenida en el envio tras crear su orden bloquea a la fila de esa orden`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val a = f.venta("venta-A"); falso.sinIdentidad += a
            val antesB = f.deLaOrden("pB", "orden-1")
            f.service.primera()
            assertEquals(ConciliacionDelCobro.RESULTADO_NO_COMPROBADO, f.row(a)["q15Reason"]); assertEquals("PENDING", f.row(a)["syncStatus"])
            assertEquals(listOf("orders", "pay"), falso.peticiones.map { it.first }); assertEquals(mapOf("venta-A" to "orden-1"), falso.ordenes.toMap())
            assertEquals(antesB, f.row("pB"))
        }
    }

    // N2: C7 (la captura dice el pedido «otra-llave», la fila dice «original-key»): el pedido de la CAPTURA también es su
    // identidad, así que una fila posterior de «otra-llave» espera.
    @Test fun `C7 el pedido de la captura tambien bloquea a la fila posterior de ese pedido`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            f.seed("p1", captured = """{"externalId":"otra-llave","items":[{"productId":"original-product","quantity":1}]}""")
            val p2 = f.venta("venta-2", orden = "otra-llave"); val antes2 = f.row(p2)
            f.service.primera()
            assertEquals(ConciliacionDelCobro.PRICE_PROOF_PENDING, f.row("p1")["q15Reason"])
            assertTrue(falso.peticiones.isEmpty()); assertEquals(antes2, f.row(p2))
        }
    }

    // N6: el lote ya no se queda sin avanzar. 1,000 retenidas al frente + una independiente ⇒ sale en ESA vuelta; y en la
    // siguiente cada retenida pide `/sync/recovery` otra vez a lo más una vez. Sólo 10 consultan al servidor (las otras 990
    // están retenidas sin evidencia, que no consulta): 2,000 peticiones locales tardan más de un minuto en el Alienware.
    @Test fun `mil retenidas al frente no dejan fuera a la de detras y cada una pide una recuperacion por vuelta`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            f.db.autoCommit = false
            repeat(1000) { i ->
                f.seed("r$i", request = """{"externalId":"orden-$i","items":[{"productId":"p","quantity":1}]}""",
                    captured = """{"externalId":"otra-$i","items":[{"productId":"p","quantity":1}]}""")
                f.retenerComo2240("r$i")
            }
            f.sql("UPDATE pending_payments SET q15Reason='CAPTURA_SIN_EVIDENCIA' WHERE id LIKE 'r%' AND CAST(substr(id,2) AS INTEGER) >= 10")
            f.db.commit(); f.db.autoCommit = true
            val z = f.venta("venta-Z")
            f.service.primera()
            assertEquals("SYNCED", f.row(z)["syncStatus"]); assertEquals(1, falso.cobrosDe(z).size)
            fun consultas() = falso.de("recovery").groupingBy { it.getJSONArray("externalOrderIds").getString(0) }.eachCount()
            assertEquals((0 until 10).associate { "orden-$it" to 1 }, consultas())
            f.service.vuelta()
            assertEquals((0 until 10).associate { "orden-$it" to 2 }, consultas()); assertEquals(1, falso.cobrosDe(z).size)
            assertEquals(1000, f.query("SELECT id FROM pending_payments WHERE syncStatus='PENDING' AND q15Reason IS NOT NULL").size)
        }
    }

    @Test fun `C11 producto inexistente deja la venta FAILED visible sin pago ni FAST y con captura y llaves intactas`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { rechazoDeOrden = 400 }
            val key = f.venta("venta-A"); val antes = f.row(key)
            f.service.primera()
            val fila = f.row(key)
            assertEquals("FAILED", fila["syncStatus"]); assertTrue(fila["lastError"].toString().contains("400"))
            assertNull(fila["q15Reason"]); assertNull(fila["orderId"])
            assertEquals(listOf("orders"), falso.peticiones.map { it.first }); assertTrue(falso.pagos.isEmpty())
            assertEquals(antes["original"], fila["original"]); assertEquals(antes["q15CaptureJson"], fila["q15CaptureJson"])
            assertEquals("ORDER", JSONObject(fila["original"] as String).getString("kind"))
            assertEquals(listOf(key), f.query("SELECT id FROM pending_payments WHERE syncStatus='FAILED' AND q15Reason IS NULL").map { it["id"] })
        }
    }

    // hz:77672fb6:D2 (Codex D14 r1 #5): un 429 del camino al recrear la venta no la manda a revisión; se reintenta con el MISMO
    // pedido (su externalId) y al pasar sube UNA sola orden y UN solo pago.
    @Test fun `C12 un 429 del camino al recrear la venta la deja pendiente y el reintento sube una sola orden`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val key = f.venta("venta-A")
            falso.rechazosDelCamino["venta-A"] = 429
            f.service.primera()
            val fila = f.row(key)
            assertEquals("PENDING", fila["syncStatus"]); assertEquals(1, (fila["retryCount"] as Number).toInt())
            assertTrue(falso.ordenes.isEmpty()); assertTrue(falso.pagos.isEmpty())

            falso.rechazosDelCamino.clear(); f.sql("UPDATE pending_payments SET lastRetryAt=0")
            f.service.vuelta()
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            assertEquals(listOf("venta-A", "venta-A"), falso.de("orders").map { it.getString("externalId") })
        }
    }

    // Codex r1 #3: con el tope ya agotado, el 429 la manda a revisión como antes el rechazo, y la venta de atrás sube en la MISMA pasada.
    // hz:77672fb6:D6 (B): el tope del camino es el largo, 63 intentos (≈ 30 min).
    @Test fun `C13 con el tope agotado el 429 del camino la manda a revision y no frena la venta siguiente`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val a = f.venta("venta-A"); val b = f.venta("venta-B")
            f.sql("UPDATE pending_payments SET createdAt=1, retryCount=63, lastRetryAt=0 WHERE id=:id", mapOf("id" to a))
            f.sql("UPDATE pending_payments SET createdAt=2 WHERE id=:id", mapOf("id" to b))
            falso.rechazosDelCamino["venta-A"] = 429
            f.service.primera()
            assertEquals("FAILED", f.row(a)["syncStatus"])
            assertEquals(listOf("venta-A", "venta-B"), falso.de("orders").map { it.getString("externalId") })
            assertEquals(1, falso.pagos.size)
        }
    }

    // hz:77672fb6:D6 (B): el tope largo es SÓLO del camino. Con 10 intentos gastados, un 408 al crear o al cobrar sigue pendiente;
    // un 5xx del SERVIDOR sigue yendo a revisión con el tope de siempre.
    @Test fun `C23 con 10 intentos gastados un 408 del camino sigue pendiente y un 5xx va a revision, al crear y al cobrar`() = runTest {
        data class Caso(val nombre: String, val arma: (ServidorFalso) -> Unit, val estado: String)
        for (caso in listOf(
            Caso("408 al crear", { it.rechazosDelCamino["venta-A"] = 408 }, "PENDING"),
            Caso("503 al crear", { it.rechazoDeOrden = 503 }, "FAILED"),
            Caso("408 al cobrar", { it.cobrosCaidos = 408 }, "PENDING"),
            Caso("503 al cobrar", { it.cobrosCaidos = 503 }, "FAILED"),
        )) Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val key = f.venta("venta-A")
            f.sql("UPDATE pending_payments SET retryCount=10, fallosDelServidor=10, lastRetryAt=0 WHERE id=:id", mapOf("id" to key))
            caso.arma(falso)
            f.service.primera()
            assertEquals(caso.nombre, caso.estado, f.row(key)["syncStatus"])
            if (caso.estado == "PENDING") assertEquals(caso.nombre, 11, (f.row(key)["retryCount"] as Number).toInt())
            assertTrue(caso.nombre, falso.pagos.isEmpty())
        }
    }

    // hz:7790b122:D2: tras 10 respuestas 429 REALES del camino, un solo 503 (al crear o al cobrar) mandaba el efectivo a revisión
    // porque compartían el contador con el tope corto. La venta que ya vio el camino usa el tope largo para todo; sigue pendiente.
    @Test fun `C25 tras diez 429 del camino un 503 no manda la venta a revision, al crear y al cobrar`() = runTest {
        for ((nombre, arma) in listOf<Pair<String, (ServidorFalso) -> Unit>>(
            "503 al crear" to { it.rechazoDeOrden = 503 },
            "503 al cobrar" to { it.cobrosCaidos = 503 },
        )) Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val key = f.venta("venta-A")
            falso.rechazosDelCamino["venta-A"] = 429
            f.service.primera()
            repeat(9) { f.sql("UPDATE pending_payments SET lastRetryAt=0"); f.service.vuelta() }
            assertEquals("$nombre: diez 429", 10, (f.row(key)["retryCount"] as Number).toInt())
            assertEquals("$nombre: diez 429", "PENDING", f.row(key)["syncStatus"])
            falso.rechazosDelCamino.clear(); arma(falso)
            f.sql("UPDATE pending_payments SET lastRetryAt=0"); f.service.vuelta()
            assertEquals(nombre, "PENDING", f.row(key)["syncStatus"])
            assertEquals(nombre, 11, (f.row(key)["retryCount"] as Number).toInt())
            assertEquals(nombre, 1, (f.row(key)["fallosDelServidor"] as Number).toInt())
            assertTrue(nombre, falso.pagos.isEmpty())
        }
    }

    // hz:7790b122:D2 (Codex D2 r1 #1 y r2 #4): los fallos del servidor tienen su propio tope también después de los 429. Como
    // siempre, el chequeo va antes de sumar: aguanta [10] y el siguiente la manda a revisión (no 63 cortes de 3 min trabando la
    // cola). Con 9 sigue pendiente y sube a 10. Y el total sigue topado en el del camino.
    @Test fun `C26 tras los 429 con diez fallos del servidor el siguiente va a revision, con nueve no, y el total agotado tambien`() = runTest {
        for ((nombre, contadores, estado) in listOf(
            Triple("9 del servidor", 20 to 9, "PENDING"),
            Triple("10 del servidor", 20 to 10, "FAILED"),
            Triple("total agotado", 63 to 0, "FAILED"),
        )) Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val key = f.venta("venta-A")
            f.sql("UPDATE pending_payments SET retryCount=:t, fallosDelServidor=:s, lastRetryAt=0 WHERE id=:id",
                mapOf("id" to key, "t" to contadores.first, "s" to contadores.second))
            falso.rechazoDeOrden = 503
            f.service.primera()
            assertEquals(nombre, estado, f.row(key)["syncStatus"])
            if (estado == "PENDING") assertEquals(nombre, 10, (f.row(key)["fallosDelServidor"] as Number).toInt())
            assertTrue(nombre, falso.pagos.isEmpty())
        }
    }

    // hz:7790b122:D3 (Codex D2 r1 #3): al COBRAR, un 404 con JSON de un intermediario (sin `X-Correlation-ID`) es del camino, como al
    // crear (D14): la venta sigue pendiente. El mismo 404 con la marca del SERVIDOR sí es un «no» y va a revisión.
    @Test fun `C27 un 404 en JSON al cobrar es del camino sin la marca del servidor y un rechazo con ella`() = runTest {
        for ((deLaApi, estado) in listOf(false to "PENDING", true to "FAILED")) Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val key = f.venta("venta-A")
            falso.cobro404EnJsonDeLaApi = deLaApi
            f.service.primera()
            assertEquals("deLaApi=$deLaApi", estado, f.row(key)["syncStatus"])
            assertEquals("deLaApi=$deLaApi", if (deLaApi) 0 else 1, (f.row(key)["retryCount"] as Number).toInt())
            assertEquals("deLaApi=$deLaApi", 0, (f.row(key)["fallosDelServidor"] as Number).toInt())
            assertTrue(falso.pagos.isEmpty())
            if (!deLaApi) {
                falso.cobro404EnJsonDeLaApi = null
                f.sql("UPDATE pending_payments SET lastRetryAt=0"); f.service.vuelta()
                assertEquals("al quitarse el intermediario sube sola", "SYNCED", f.row(key)["syncStatus"])
                assertEquals(1, falso.pagos.size)
            }
        }
    }

    // hz:7790b122:D2 (Codex r2 #3): un 429 cuyo cuerpo se corta después de los encabezados sigue siendo del camino, al crear y al
    // cobrar: no gasta el contador del servidor (antes contaba como corte).
    @Test fun `C38 un 429 con el cuerpo cortado cuenta como del camino, al crear y al cobrar`() = runTest {
        for (alCobrar in listOf(false, true)) Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar().apply { caminoConCuerpoCortado = true }
            val key = f.venta("venta-A")
            if (alCobrar) falso.rechazosDelCaminoAlCobrar[key] = 429 else falso.rechazosDelCamino["venta-A"] = 429
            f.service.primera()
            assertEquals("alCobrar=$alCobrar", "PENDING", f.row(key)["syncStatus"])
            assertEquals("alCobrar=$alCobrar", 1, (f.row(key)["retryCount"] as Number).toInt())
            assertEquals("alCobrar=$alCobrar", 0, (f.row(key)["fallosDelServidor"] as Number).toInt())
            assertTrue(falso.pagos.isEmpty())
        }
    }

    @Test fun `C24 un 408 al cobrar con el tope del camino agotado va a revision y la venta siguiente sube en la misma pasada`() = runTest {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val falso = f.arrancar()
            val a = f.venta("venta-A"); val b = f.venta("venta-B")
            f.sql("UPDATE pending_payments SET createdAt=1, retryCount=63, lastRetryAt=0 WHERE id=:id", mapOf("id" to a))
            f.sql("UPDATE pending_payments SET createdAt=2 WHERE id=:id", mapOf("id" to b))
            falso.rechazosDelCaminoAlCobrar[a] = 408
            f.service.primera()
            assertEquals("FAILED", f.row(a)["syncStatus"])
            assertEquals("SYNCED", f.row(b)["syncStatus"])
            assertEquals(listOf(b), falso.pagos.keys.toList())
        }
    }

    // hz:77672fb6:D6: tras un 408/429 del camino con la red ARRIBA, nada despertaba la cola al vencer su pausa (2, 4, 8… 30 s): la
    // venta esperaba al reloj de 15 min, a otra venta o a que volviera la red (medido en la SAMSUNG: 11 min 25 s). Sin `runTest`
    // a propósito: su trabajador adelanta el reloj virtual (y el de 15 min) cada vez que la prueba espera, y aquí el reloj lo
    // mueve sólo la prueba. La pausa y la espera de la pasada leen el MISMO reloj virtual.
    private fun Q16PrecioCapturadoTest.Fixture.conReloj(reloj: TestCoroutineScheduler): ServidorFalso {
        val falso = ServidorFalso()
        server.dispatcher = falso
        // D2 (hz:34b8fc6d:D2): el HTTP también, en el mismo despachador: toda la pasada corre en el hilo de la prueba, que es la única
        // que mueve el reloj y la red (con el de OkHttp, C28 y C33 fallaban a veces con la máquina cargada).
        val despachador = UnconfinedTestDispatcher(reloj)
        service.usarContextoDeSincronizacion(despachador)
        service.despachadorDeRed = despachador
        service.ahora = { 1_800_000_000_000L + reloj.currentTime }
        return falso
    }
    private fun Q16PrecioCapturadoTest.Fixture.intentos(key: String) = (row(key)["retryCount"] as Number).toInt()
    /**
     * La lectura de la cola que el drenado necesita truena mientras [truena] diga que sí; si no, lee la base. Desde Codex r6 #4 la
     * limpieza de lo ya subido ya no tumba la pasada: para una pasada que truena antes de leer la cola, ésta es la que falla.
     */
    private fun Q16PrecioCapturadoTest.Fixture.lecturaDeLaColaQueTruena(truena: () -> Boolean) {
        coEvery { dao.getPendingPayments(any()) } answers {
            if (truena()) throw IllegalStateException("disco ocupado")
            query("SELECT * FROM pending_payments WHERE syncStatus='PENDING' ORDER BY createdAt,id LIMIT :n", mapOf("n" to firstArg<Int>())).map { decode(it) }
        }
    }
    /** Mueve el reloj [ms] y corre lo que vence justo ahí; espera a que termine la pasada que eso haya arrancado. */
    private fun Q16PrecioCapturadoTest.Fixture.avanzar(reloj: TestCoroutineScheduler, ms: Long) {
        reloj.advanceTimeBy(ms); reloj.runCurrent()
        runBlocking { service.esperarSincronizacionActualQ16() }
    }

    @Test fun `C14 tras un 408 del camino con la red arriba la venta sube sola al vencer la pausa, sin otro disparo`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            assertEquals(1, f.intentos(key)); assertTrue(falso.ordenes.isEmpty())

            falso.rechazosDelCamino.clear() // el intermediario ya contesta bien; nadie toca el aparato
            val envios = falso.de("orders").size
            f.avanzar(reloj, 1_999)
            assertEquals("antes de que venza la pausa de 2 s no sale nada", envios, falso.de("orders").size)
            f.avanzar(reloj, 1)
            assertEquals("SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            assertEquals(1, falso.de("pay").size)
            f.service.stop()
        }
    }

    // hz:77672fb6:D6 (B, founder): un 408/429 del camino sigue reintentando cada 30 s hasta ≈ 30 min (63 intentos) antes de ir a
    // revisión, como Square, que vence por tiempo y no por intentos. Con el tope de siempre (10) se iba a revisión a los 3.5 min.
    @Test fun `C15 con 408 sostenido cada reintento espera su pausa creciente y en el tope ya no se despierta`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            for (intento in 1..63) {
                assertEquals(intento, f.intentos(key)); assertEquals("PENDING", f.row(key)["syncStatus"])
                val pausa = minOf(1_000L shl minOf(intento, 5), 30_000L) // sin desbordar el Long en los intentos altos
                val envios = falso.de("orders").size
                f.avanzar(reloj, pausa - 1)
                assertEquals("intento $intento: nada antes de su pausa de $pausa ms", envios, falso.de("orders").size)
                f.avanzar(reloj, 1)
                assertTrue("intento $intento: sale al vencer su pausa", falso.de("orders").size > envios)
            }
            // 64.º intento (MAX_RETRIES_DEL_CAMINO = 63): a revisión; 2 + 4 + 8 + 16 s y 59 × 30 s = 30 min de 408 seguidos.
            assertEquals("FAILED", f.row(key)["syncStatus"])
            assertEquals(1_800_000L, reloj.currentTime)
            val envios = falso.de("orders").size
            f.avanzar(reloj, 10 * 60_000L) // menos que el reloj de 15 min desde el arranque
            assertEquals("en el tope ya no se programa nada", envios, falso.de("orders").size)
            assertTrue(falso.ordenes.isEmpty()); assertTrue(falso.pagos.isEmpty())
            f.service.stop()
        }
    }

    @Test fun `C16 la pasada que espera no intenta tras stop ni con el SERVIDOR dado por caido`() {
        for (caso in listOf("stop", "servidor caído")) Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            assertEquals(1, f.intentos(key))
            falso.rechazosDelCamino.clear()
            when (caso) {
                "stop" -> f.service.stop()
                // Un 5xx deja al SERVIDOR por caído: la sube la reconexión cuando la salud lo da por vivo, no la espera.
                else -> (f.network.isServerReachable as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value = false
            }
            val envios = falso.de("orders").size
            io.mockk.clearMocks(f.dao, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)
            f.avanzar(reloj, 60_000L)
            assertEquals("$caso: nada sale solo", envios, falso.de("orders").size)
            io.mockk.coVerify(exactly = 0) { f.dao.deleteSynced(any()) } // ni una vuelta (ni el cajón) por la espera
            assertEquals("$caso: la venta sigue guardada", "PENDING", f.row(key)["syncStatus"])
            assertEquals(1, f.intentos(key))
            f.service.stop()
        }
    }

    @Test fun `C17 si un disparo normal hace el ultimo intento la espera vieja ya no da otra vuelta`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            // Ya gastó los 63 intentos del camino (el último hace 0 s): su pausa es de 30 s. Sin recorrer 30 min, que cruzaría el reloj de 15.
            f.sql("UPDATE pending_payments SET retryCount=63 WHERE id=:id", mapOf("id" to key))
            f.avanzar(reloj, 2_000L) // la pasada da su vuelta, encuentra la pausa de 30 s y espera los 28 s que le faltan
            assertEquals(63, f.intentos(key)); assertEquals("PENDING", f.row(key)["syncStatus"])
            // Vence la pausa y, antes de que termine la espera, «Reintentar» (u otra venta) hace el 64.º intento.
            reloj.advanceTimeBy(28_000L)
            runBlocking { f.service.syncNow(); f.service.esperarSincronizacionActualQ16() }
            assertEquals("FAILED", f.row(key)["syncStatus"])
            io.mockk.clearMocks(f.dao, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)
            f.avanzar(reloj, 60_000L)
            io.mockk.coVerify(exactly = 0) { f.dao.deleteSynced(any()) } // cada pasada empieza por esta limpieza
            f.service.stop()
        }
    }

    @Test fun `C18 si al vencer la pausa ya corre una vuelta no se pide otra sin red`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            falso.rechazosDelCamino.clear()
            val puerta = CompletableDeferred<Unit>()
            coEvery { f.drawer.sincronizarCajonPrimero() } coAnswers { if (!puerta.isCompleted) puerta.await(); true }
            reloj.advanceTimeBy(1_000L)
            f.service.syncNow() // otra venta: la pasada da su vuelta ya y se queda en el cajón
            reloj.advanceTimeBy(1_000L); reloj.runCurrent() // vence la pausa con esa vuelta en curso
            (f.network.isConnected as kotlinx.coroutines.flow.MutableStateFlow<Boolean>).value = false // y se va el WiFi
            io.mockk.clearMocks(f.dao, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)
            puerta.complete(Unit)
            f.avanzar(reloj, 10L)
            f.avanzar(reloj, 10L)
            assertEquals("la pasada en curso la subió", "SYNCED", f.row(key)["syncStatus"])
            // Sólo la que estaba en curso (cada pasada empieza por esta limpieza); ninguna nueva, sin red, detrás de ella.
            io.mockk.coVerify(exactly = 1) { f.dao.deleteSynced(any()) }
            f.service.stop()
        }
    }

    @Test fun `C19 si la pausa vence mientras se guarda el intento la cola despierta enseguida`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            var demora = 0L // el aparato se trabó 3 s entre guardar el intento y releer la fila
            f.service.ahora = { 1_800_000_000_000L + reloj.currentTime + demora }
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            coEvery { f.dao.incrementRetryDelCamino(any(), any()) } answers {
                f.sql("UPDATE pending_payments SET syncStatus='PENDING',retryCount=retryCount+1,lastRetryAt=:t WHERE id=:id",
                    mapOf("id" to firstArg<String>(), "t" to secondArg<Long>()))
                demora += 3_000L; falso.rechazosDelCamino.clear(); Unit // el intermediario ya contesta bien
            }
            runBlocking { f.service.primera() }
            f.avanzar(reloj, 0L) // sin mover el reloj virtual: la misma pasada da la vuelta enseguida
            assertEquals(1, f.intentos(key))
            assertEquals("SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    // D6 «la pasada espera su pausa»: una vuelta que truena (aquí, leer la cola) termina la pasada como hoy en `develop` y no insiste; la
    // venta espera al siguiente disparo, que ya la sube. Límite declarado: sin la cola no hay venta que subir.
    @Test fun `C20 si la vuelta que da al vencer la pausa truena la pasada termina como hoy y no insiste`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            falso.rechazosDelCamino.clear()
            var limpiezas = 0
            coEvery { f.dao.deleteSynced(any()) } coAnswers { limpiezas++ } // cada vuelta limpia una vez
            var truena = true
            f.lecturaDeLaColaQueTruena { truena }
            f.avanzar(reloj, 2_000L) // vence la pausa: la vuelta truena al leer la cola
            assertEquals(1, limpiezas)
            f.avanzar(reloj, 60_000L)
            assertEquals("sin tormenta: la pasada terminó y nada vuelve a intentar solo", 1, limpiezas)
            assertEquals("PENDING", f.row(key)["syncStatus"]); assertEquals(1, f.intentos(key))
            truena = false
            runBlocking { f.service.syncNow(); f.service.esperarSincronizacionActualQ16() } // otra venta
            assertEquals("SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    // D6: la espera se mide con el reloj de la pasada, no con la hora del aparato: corregirla hacia atrás no la alarga (Codex r4 #3, r6 #1).
    @Test fun `C28 con la hora del aparato corregida hacia atras la venta se reintenta al vencer la espera y no 10 min despues`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            var desfase = 600_000L // la tablet trae la hora 10 min adelantada
            f.service.ahora = { 1_800_000_000_000L + reloj.currentTime + desfase }
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() } // 408: pausa de 2 s
            desfase = 0L // se corrige la hora: ese intento queda 10 min en el futuro
            falso.rechazosDelCamino.clear()
            val envios = falso.de("orders").size
            f.avanzar(reloj, 1_999L)
            assertEquals("nada antes de los 2 s", envios, falso.de("orders").size)
            f.avanzar(reloj, 1L)
            assertEquals("SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    // D6 (Codex r7 #1): sin red al vencer la pausa, la pasada termina sin intentar ni gastar intentos (no hay un sondeo que pida pasadas
    // sin red); al volver la red, la sube el aviso de reconexión, tras sus 2 s, como hoy.
    @Test fun `C29 sin red al vencer la pausa la pasada termina sin intentar y la reconexion la sube`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            falso.rechazosDelCamino.clear()
            val red = f.network.isConnected as kotlinx.coroutines.flow.MutableStateFlow<Boolean>
            red.value = false // se va el WiFi
            val envios = falso.de("orders").size
            f.avanzar(reloj, 2_000L)
            f.avanzar(reloj, 60_000L)
            assertEquals("sin red no sale nada", envios, falso.de("orders").size)
            assertEquals("ni gasta intentos", 1, f.intentos(key)); assertEquals("PENDING", f.row(key)["syncStatus"])
            red.value = true // vuelve el WiFi
            f.avanzar(reloj, PaymentSyncService.ESPERA_DE_ESTABILIZACION_MS - 1)
            assertEquals("PENDING", f.row(key)["syncStatus"])
            f.avanzar(reloj, 1L)
            assertEquals("SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    @Test fun `C30 si falla la limpieza de lo ya subido la pasada sigue y sube la venta`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            coEvery { f.dao.deleteSynced(any()) } throws IllegalStateException("disco ocupado")
            runBlocking { f.service.primera() }
            assertEquals("SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    // D6: otro disparo mientras la pasada espera la pausa (otra venta, «Reintentar», el reloj de 15 min) da la vuelta ya: la caja sale
    // como hoy, pero el reintento no se adelanta a su pausa, y sale al vencerla.
    @Test fun `C31 otro disparo durante la espera da la vuelta ya sin adelantar el reintento`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() } // 408: pausa de 2 s
            falso.rechazosDelCamino.clear()
            val envios = falso.de("orders").size
            io.mockk.clearMocks(f.drawer, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)
            f.avanzar(reloj, 500L)
            runBlocking { f.service.syncNow(); f.service.esperarSincronizacionActualQ16() } // otra venta a los 0.5 s
            io.mockk.coVerify(exactly = 1) { f.drawer.sincronizarCajonPrimero() } // la caja salió en ese momento
            assertEquals("el reintento no se adelanta a su pausa", envios, falso.de("orders").size)
            assertEquals("PENDING", f.row(key)["syncStatus"]); assertEquals(1, f.intentos(key))
            f.avanzar(reloj, 1_499L)
            assertEquals(envios, falso.de("orders").size)
            f.avanzar(reloj, 1L)
            assertEquals("sale al vencer su pausa", "SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    // D6 + D80: si entra otra persona mientras la pasada espera, la pasada termina sin mandar nada con la sesión anterior; la venta sube
    // con la pasada de quien entró (su `start()`), sellada con su sesión.
    @Test fun `C32 si entra otra persona durante la espera la pasada no manda con la sesion anterior y la sube la de quien entro`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            falso.rechazosDelCamino.clear()
            io.mockk.every { f.storage.generacion } returns 1L // cierre automático y otra persona entra (sin `stop()`)
            val envios = falso.de("orders").size
            f.avanzar(reloj, 2_000L)
            f.avanzar(reloj, 60_000L)
            assertEquals("con la sesión anterior no sale nada", envios, falso.de("orders").size)
            assertEquals(1, f.intentos(key))
            runBlocking { f.service.start(); f.service.esperarSincronizacionActualQ16() } // `AppState.onLoginSuccess` de quien entró
            assertEquals("SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    // D6 (Codex r8 #1): si la red cae y vuelve durante la pausa, la vuelta automática no se adelanta a los 2 s en que la reconexión
    // espera a que la ruta suba (podía contestar 503 y, con el tope del camino gastado, mandar la venta a revisión). La sube la reconexión.
    @Test fun `C33 si la red cae y vuelve durante la pausa la venta espera los 2 s de la reconexion`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() } // 408: pausa de 2 s
            falso.rechazosDelCamino.clear()
            val red = f.network.isConnected as kotlinx.coroutines.flow.MutableStateFlow<Boolean>
            val envios = falso.de("orders").size
            f.avanzar(reloj, 1_500L)
            red.value = false
            f.avanzar(reloj, 100L)
            red.value = true // vuelve a los 1.6 s: la reconexión espera hasta los 3.6 s
            f.avanzar(reloj, 400L) // vence la pausa dentro de esa espera
            assertEquals("no intenta mientras la ruta se estabiliza", envios, falso.de("orders").size)
            assertEquals(1, f.intentos(key))
            f.avanzar(reloj, 1_599L)
            assertEquals(envios, falso.de("orders").size)
            f.avanzar(reloj, 1L)
            assertEquals("la sube la reconexión", "SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    private fun cierreDe(caja: String) = com.avoqado.pos.cashdrawer.data.PendingDrawerOp("CLOSE", caja, 0, localId = "cierre-$caja", at = 1)

    // D6 (Codex r8 #2, r9 #3–#4): con un cierre esperando sus ventas, las vueltas que da la pasada al vencer una pausa (cada 2–30 s) no le
    // cuentan pases, sea de la caja que sea; los cuenta cada disparo, como en `develop`. Antes (v9) con una vuelta cada pocos segundos el
    // corte se firmaba sin haber intentado subir las ventas que esperaba.
    @Test fun `C34 las vueltas al vencer la pausa no le cuentan pases al cierre y un disparo si`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            io.mockk.every { f.drawer.cierreQueEspera() } returns cierreDe("caja-B")
            f.service.servidorContesta = { true }
            val a = runBlocking { f.venta("venta-A", caja = "caja-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() } // el disparo de arranque cuenta, como en `develop`
            io.mockk.verify(exactly = 1) { f.drawer.solicitarPaseConServidor(any()) }
            f.avanzar(reloj, 2_000L); f.avanzar(reloj, 4_000L); f.avanzar(reloj, 8_000L) // tres vueltas solas, cortadas en A
            assertEquals(4, f.intentos(a))
            io.mockk.verify(exactly = 1) { f.drawer.solicitarPaseConServidor(any()) }
            f.avanzar(reloj, 5_000L)
            runBlocking { f.service.vuelta() } // otra venta o el reloj de 15 min: despierta la pasada y cuenta
            io.mockk.verify(exactly = 2) { f.drawer.solicitarPaseConServidor(any()) }
            assertEquals("el disparo no adelantó la pausa de A", 4, f.intentos(a))
            f.service.stop()
        }
    }

    @Test fun `C35 la pausa de una venta de la caja que cierra tampoco suma pases en sus vueltas solas`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            io.mockk.every { f.drawer.cierreQueEspera() } returns cierreDe("caja-B")
            f.service.servidorContesta = { true }
            val b = runBlocking { f.venta("venta-B", caja = "caja-B") }
            falso.rechazosDelCamino["venta-B"] = 408
            runBlocking { f.service.primera() }
            f.avanzar(reloj, 2_000L); f.avanzar(reloj, 4_000L)
            assertEquals(3, f.intentos(b))
            io.mockk.verify(exactly = 1) { f.drawer.solicitarPaseConServidor(listOf(cierreDe("caja-B"))) }
            f.service.stop()
        }
    }

    // hz:fa9f0001:D4 (Codex r10): al vencer la apertura con una pasada dormida en la pausa de otra venta, el reloj la despierta (la apertura
    // no espera hasta 30 s), pero esa vuelta es un vencimiento, no un disparo: no le cuenta un pase al cierre que espera sus ventas.
    @Test fun `C39 el reloj de la apertura despierta la pausa sin contarle un pase al cierre`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            io.mockk.every { f.drawer.cierreQueEspera() } returns cierreDe("caja-B")
            f.service.servidorContesta = { true }
            val a = runBlocking { f.venta("venta-A", caja = "caja-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() }
            io.mockk.verify(exactly = 1) { f.drawer.solicitarPaseConServidor(any()) }
            io.mockk.coVerify(exactly = 1) { f.drawer.sincronizarCajonPrimero() }
            f.service.syncNow(porVencimiento = true) // el reloj de la apertura, con la pasada dormida en la pausa de 2 s de A
            f.avanzar(reloj, 0L)
            io.mockk.coVerify(exactly = 2) { f.drawer.sincronizarCajonPrimero() } // la apertura se intentó ya, sin esperar la pausa
            assertEquals("no adelantó el reintento de A", 1, f.intentos(a))
            io.mockk.verify(exactly = 1) { f.drawer.solicitarPaseConServidor(any()) }
            f.service.stop()
        }
    }

    // D6 (Codex r8 #3): el plazo de la pausa corre desde que el drenado se cortó. Si la consulta de salud del cierre tarda 3 s, al
    // terminarla la pausa de 2 s ya venció y el reintento sale ahí mismo, no 2 s después (a los 5 s).
    @Test fun `C36 si la consulta de salud del cierre tarda la pausa ya corria y el reintento sale al terminarla`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            io.mockk.every { f.drawer.cierreQueEspera() } returns cierreDe("caja-B")
            val enSalud = CompletableDeferred<Unit>()
            var consultas = 0
            f.service.servidorContesta = {
                if (consultas++ == 0) coroutineScope {
                    val tarda = launch(start = CoroutineStart.UNDISPATCHED) { delay(3_000L) }
                    enSalud.complete(Unit); tarda.join()
                }
                true
            }
            val key = runBlocking { f.venta("venta-B", caja = "caja-B") }
            falso.rechazosDelCamino["venta-B"] = 408
            f.service.start() // la pasada se queda en la consulta de salud: no hay a quién esperar con el ayudante
            runBlocking { enSalud.await() }
            falso.rechazosDelCamino.clear()
            val envios = falso.de("orders").size
            reloj.advanceTimeBy(2_999L); reloj.runCurrent()
            assertEquals("sigue la consulta de salud", envios, falso.de("orders").size)
            f.avanzar(reloj, 1L)
            assertEquals("sale al terminar la consulta (3 s), no a los 5 s", "SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }

    // D6 + D80 (Codex r8, sobre C32): quien entra mientras la pasada de la persona anterior duerme su pausa (`start()` sin `stop()`) la
    // despierta; esa pasada termina por el cambio de sesión y la de quien entró espera lo que falta de la pausa y la sube.
    @Test fun `C37 si quien entra pide su pasada mientras la anterior duerme la pausa la sube la nueva al vencerla`() {
        Q16PrecioCapturadoTest.Fixture().use { f ->
            val reloj = TestCoroutineScheduler()
            val falso = f.conReloj(reloj)
            val key = runBlocking { f.venta("venta-A") }
            falso.rechazosDelCamino["venta-A"] = 408
            runBlocking { f.service.primera() } // 408: pausa de 2 s
            falso.rechazosDelCamino.clear()
            f.avanzar(reloj, 500L)
            io.mockk.every { f.storage.generacion } returns 1L // cierre automático y otra persona entra
            val envios = falso.de("orders").size
            io.mockk.clearMocks(f.drawer, answers = false, recordedCalls = true, childMocks = false, verificationMarks = true, exclusionRules = false)
            runBlocking { f.service.start(); f.service.esperarSincronizacionActualQ16() } // `AppState.onLoginSuccess` de quien entró
            // La pasada de quien entró arrancó ya (empieza por el cajón), no al vencer la espera de la anterior.
            io.mockk.coVerify(exactly = 1) { f.drawer.sincronizarCajonPrimero() }
            assertEquals("la pausa se respeta también para quien entró", envios, falso.de("orders").size)
            f.avanzar(reloj, 1_499L)
            assertEquals(envios, falso.de("orders").size)
            f.avanzar(reloj, 1L)
            assertEquals("SYNCED", f.row(key)["syncStatus"])
            assertEquals(1, falso.ordenes.size); assertEquals(1, falso.pagos.size)
            f.service.stop()
        }
    }
}
