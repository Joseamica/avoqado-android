package com.avoqado.pos.transactions

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.TerminalPaymentService
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.receiptlayout.LogicalLine
import com.avoqado.pos.printing.receiptlayout.ReceiptBlock
import com.avoqado.pos.printing.receiptlayout.ReceiptInputMapper
import com.avoqado.pos.printing.receiptlayout.ReceiptLayoutInterpreter
import com.avoqado.pos.transactions.data.LecturaDeDetalle
import com.avoqado.pos.transactions.data.*
import com.avoqado.pos.transactions.data.model.*
import com.avoqado.pos.transactions.presentation.EstadoDelReembolso
import com.avoqado.pos.transactions.presentation.BorradorDelReembolso
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import com.avoqado.pos.transactions.presentation.TransactionsViewModel
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import com.avoqado.pos.transactions.presentation.toReceiptData
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import androidx.lifecycle.viewModelScope
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/**
 * A3: el Reembolso a saldo a favor que no se pierde ni se duplica (spec 2026-10-30 §4, §5.5, §7). Reglas puras de la hoja,
 * el JSON que viaja (repositorio real con MockWebServer), lo pendiente en disco y su recuperación al abrir la venta.
 * Espejo exacto de ReembolsoASaldoTests.swift.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReembolsoASaldoTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var repo: RefundRepository
    private lateinit var transaccionesDePrueba: TransactionRepository
    private var detalleSinRespuesta = false
    private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var store: RefundPendingStore
    private val secure = mockk<SecureStorage>(relaxed = true).conUnaSolaSesion()
    private val archivo get() = temporary.root.resolve("refund_pending.preferences_pb")

    private val ok = """{"success":true,"data":{"refundId":"refund","amount":500.0,"remainingRefundable":0.0,"status":"COMPLETED",""" +
        """"storeCredit":{"customerId":"lucia","customerName":"Lucía","amountCents":50000,"newBalanceCents":50000}}}"""

    @Before fun setup() {
        every { secure.venueId } returns "venue"
        every { secure.userId } returns "actor"
        every { secure.userFirstName } returns "Lupita"
        every { secure.userLastName } returns null
        server = MockWebServer(); server.dispatcher = ComoElServidor(); server.start()
        repo = RefundRepository(secure, clienteDePrueba().build())
        repo.baseUrl = server.url("/api/v1").toString().trimEnd('/')
        store = nuevoStore()
    }
    /**
     * Los ViewModel de cada prueba se apagan al terminarla: si no, una lectura del disco que acaba tarde despierta un colector de
     * `viewModelScope` cuando `Dispatchers.Main` ya se restauró, y la excepción la cobra la siguiente clase con `runTest`.
     */
    private val modelos = mutableListOf<androidx.lifecycle.ViewModel>()
    private fun <T : androidx.lifecycle.ViewModel> apagarAlFinal(vm: T): T = vm.also { modelos += it }

    @After fun cleanup() {
        ReembolsoEnPantalla.estado.value = null
        modelos.forEach { it.viewModelScope.cancel() }
        scope.cancel(); server.shutdown()
        // Lo que seguía en otro hilo termina AQUÍ, con `Dispatchers.Main` todavía puesto. Cancelar no alcanza: una lectura de
        // disco que regresa después de restaurarlo tira una excepción que cobra la siguiente clase con `runTest`.
        runBlocking { withTimeoutOrNull(10_000) { modelos.forEach { it.viewModelScope.coroutineContext[Job]?.join() } } }
    }

    /**
     * Sin reintentos, para contar cada envío. Con una sola dirección: tras cortar una conexión, OkHttp prueba primero la OTRA dirección
     * de `localhost` (::1, donde en el CI existe y el servidor no escucha) y, sin reintentos, el siguiente envío no llegaba.
     */
    private fun clienteDePrueba() = OkHttpClient.Builder().retryOnConnectionFailure(false)
        .dns(object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("127.0.0.1")) })

    /** Con [discoLleno] nada nuevo entra al disco, como cuando el aparato se queda sin espacio: lo de antes se sigue leyendo. */
    private var discoLleno = false
    private fun nuevoStore(): RefundPendingStore {
        val disco = PreferenceDataStoreFactory.create(scope = scope, produceFile = { archivo })
        return RefundPendingStore(object : DataStore<Preferences> by disco {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                disco.updateData { antes -> transform(antes).also { if (discoLleno) throw java.io.IOException("disco lleno") } }
        })
    }

    /** «Se mata la app»: se cierra el DataStore y se abre uno nuevo sobre el MISMO archivo, como un proceso nuevo. */
    private fun reiniciarApp() = runBlocking {
        scope.coroutineContext[Job]!!.cancelAndJoin()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        store = nuevoStore()
    }

    private fun respuesta(status: Int, body: String) =
        MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)


    private fun cuerpo(llave: String = "llave-del-reembolso", customerId: String = "lucia", defective: Boolean? = null) =
        repo.cuerpoDeReembolso(reason = "RETURNED_GOODS", amountCents = 50000, refundMethod = DEVOLVER_CON_SALDO,
            customerId = customerId, idempotencyKey = llave, defective = defective)

    /** Lo pendiente que deja la cajera de esta sesión (Lupita): su nombre, para el aviso. */
    private fun pendiente(llave: String = "llave-del-reembolso", staffName: String? = "Lupita") =
        PendingRefund("venue", "payment", cuerpo(llave), llave, staffName)

    /** Como en la app: sale detrás de la pantalla y la persona lee cómo quedó y toca «Listo», que es cuando se olvida el que sí se hizo. */
    private suspend fun mandar(pedido: PendingRefund, reenvio: Boolean = false, con: RefundRepository = repo): DesenlaceDeReembolso {
        if (reenvio) store.guardar(pedido) // «Confirmar estado» sale de uno guardado
        return ReembolsoEnPantalla.reembolsar(con, store, pedido, 0, reenvio).also { tocarListo() }
    }

    private suspend fun tocarListo() = ReembolsoEnPantalla.leido(ReembolsoEnPantalla.estado.value as EstadoDelReembolso.Termino).join()

    /** Lo que dice la pantalla, sin lo que va a borrar «Listo». */
    private fun enPantalla() = (ReembolsoEnPantalla.estado.value as EstadoDelReembolso.Termino).copy(sobra = null)

    // MARK: - La pastilla y sus estados

    @Test fun `la pastilla Saldo a favor - sin dato no aparece, sin llaves en gris donde aplica, sin red en gris, con todo se ofrece`() {
        val ofrecido = StoreCreditOption(true)
        val sinLlaves = StoreCreditOption(false, "Pide a Avoqado que active el saldo a favor.")
        assertNull(pastillaDeSaldo(null, true, aplica = true, online = true))
        assertNull(pastillaDeSaldo(ofrecido, null, aplica = true, online = true))
        assertEquals(OpcionDeDevolucion(DEVOLVER_CON_SALDO, "Saldo a favor", "Pide a Avoqado que active el saldo a favor"),
            pastillaDeSaldo(sinLlaves, false, aplica = true, online = true))
        assertNull(pastillaDeSaldo(sinLlaves, false, aplica = false, online = true))
        assertEquals(OpcionDeDevolucion(DEVOLVER_CON_SALDO, "Saldo a favor", "El saldo a favor necesita conexión"),
            pastillaDeSaldo(ofrecido, true, aplica = true, online = false))
        assertEquals(OpcionDeDevolucion(DEVOLVER_CON_SALDO, "Saldo a favor"), pastillaDeSaldo(ofrecido, true, aplica = true, online = true))
        assertNull(pastillaDeSaldo(StoreCreditOption(false, "Lo pagado con tarjeta de regalo regresa a su misma tarjeta."), true,
            aplica = false, online = true))
    }

    @Test fun `una tarjeta de la terminal gana la pastilla del mismo medio y la del saldo a favor`() {
        val saldo = OpcionDeDevolucion(DEVOLVER_CON_SALDO, "Saldo a favor")
        val original = opcionesParaDevolver("CREDIT_CARD", null).first()
        assertEquals(listOf(OpcionDeDevolucion(null, "Tarjeta de crédito"), saldo), opcionesConSaldo(emptyList(), original, saldo, false))
        val efectivo = opcionesParaDevolver("CASH", null)
        assertEquals(efectivo + saldo, opcionesConSaldo(efectivo, efectivo.first(), saldo, false))
        assertEquals(efectivo, opcionesConSaldo(efectivo, efectivo.first(), null, false))
    }

    @Test fun `con sólo saldo y devolución de mercancía, Otro o sin motivo sólo queda el saldo a favor`() {
        val saldo = OpcionDeDevolucion(DEVOLVER_CON_SALDO, "Saldo a favor")
        val efectivo = opcionesParaDevolver("CASH", null)
        for (motivo in listOf("RETURNED_GOODS", "OTHER", null)) {
            assertTrue(ofrecerEsPorDefecto(true, motivo))
            assertTrue(restringe(true, motivo, esPorDefecto = false))
            assertEquals(listOf(saldo), opcionesConSaldo(efectivo, efectivo.first(), saldo, restringe(true, motivo, esPorDefecto = false)))
            // «Es por defecto» marcado: salen todas.
            assertFalse(restringe(true, motivo, esPorDefecto = true))
            assertEquals(efectivo + saldo, opcionesConSaldo(efectivo, efectivo.first(), saldo, restringe(true, motivo, esPorDefecto = true)))
        }
        // Un motivo libre: salen todas, con o sin «Es por defecto».
        for (libre in listOf("ACCIDENTAL_CHARGE", "FRAUDULENT_CHARGE", "CANCELLED_ORDER")) {
            assertFalse(ofrecerEsPorDefecto(true, libre))
            assertFalse(restringe(true, libre, esPorDefecto = false))
            assertEquals(efectivo + saldo, opcionesConSaldo(efectivo, efectivo.first(), saldo, restringe(true, libre, esPorDefecto = false)))
        }
        // Sin «sólo saldo» nunca restringe.
        assertFalse(restringe(false, "RETURNED_GOODS", esPorDefecto = false))
        // Sin «sólo saldo» no se restringe ni se ofrece «Es por defecto».
        assertFalse(ofrecerEsPorDefecto(false, "RETURNED_GOODS"))
        // «Sólo saldo» efectivo = el interruptor y las llaves (D-1 del SERVIDOR).
        assertTrue(soloSaldoEfectivo(true, true))
        assertFalse(soloSaldoEfectivo(true, false))
        assertFalse(soloSaldoEfectivo(true, null))
        assertFalse(soloSaldoEfectivo(false, true))
        // Lo escogido cae a la primera opción permitida si ya no se ofrece; sin opciones, se queda como está.
        assertEquals(DEVOLVER_CON_SALDO, devolucionEscogida(listOf(saldo), null))
        assertEquals(DEVOLVER_CON_SALDO, devolucionEscogida(listOf(saldo), "CASH"))
        assertEquals("BANK_TRANSFER", devolucionEscogida(efectivo + saldo, "BANK_TRANSFER"))
        assertNull(devolucionEscogida(emptyList(), null))
    }

    @Test fun `defective sólo viaja cuando cuenta y la terminal recibe la excepción de sólo saldo`() {
        assertEquals(true, defectoParaEnvio(true, "RETURNED_GOODS", true))
        assertNull(defectoParaEnvio(true, "RETURNED_GOODS", false))
        assertNull(defectoParaEnvio(false, "RETURNED_GOODS", true))
        assertNull(defectoParaEnvio(true, "ACCIDENTAL_CHARGE", true))
        assertEquals("DEFECTIVE", excepcionDeSoloSaldo(true, "RETURNED_GOODS", true))
        assertEquals("DEFECTIVE", excepcionDeSoloSaldo(true, "OTHER", true))
        assertEquals("ACCIDENTAL_CHARGE", excepcionDeSoloSaldo(true, "ACCIDENTAL_CHARGE", false))
        assertEquals("FRAUDULENT_CHARGE", excepcionDeSoloSaldo(true, "FRAUDULENT_CHARGE", true))
        assertEquals("CANCELLED_ORDER", excepcionDeSoloSaldo(true, "CANCELLED_ORDER", false))
        assertNull(excepcionDeSoloSaldo(true, "RETURNED_GOODS", false))
        assertNull(excepcionDeSoloSaldo(false, "ACCIDENTAL_CHARGE", true))
    }

    @Test fun `el crédito de cambio manda STORE_CREDIT tal cual y su bloqueo no aplica al saldo a favor`() {
        assertEquals(DEVOLVER_CON_SALDO, refundMethodForSubmit("EXCHANGE_CREDIT", DEVOLVER_CON_SALDO))
        assertNull(refundMethodForSubmit("EXCHANGE_CREDIT", "CASH"))
        assertNull(refundMethodForSubmit("EXCHANGE_CREDIT", null))
        val cadena = refundChainRules("EXCHANGE_CREDIT", "CREDIT_CARD", "Tarjeta", "EXCHANGE_CHAIN_NEEDS_TERMINAL")
        assertEquals(TextosCambio.EXCHANGE_CHAIN_NEEDS_TERMINAL, bloqueoDeLaCadena(cadena, null))
        assertNull(bloqueoDeLaCadena(cadena, DEVOLVER_CON_SALDO))
    }

    @Test fun `al saldo a favor le faltan red, a quién abonar y su teléfono`() {
        val lucia = com.avoqado.pos.transactions.presentation.exchange.ExchangeStoreCreditCustomer("lucia", "Lucía", "+525512345678", true)
        assertEquals("El saldo a favor necesita conexión", faltaParaSaldo(false, lucia))
        assertEquals("Elige a quién se le abona el saldo a favor", faltaParaSaldo(true, null))
        assertEquals("Para darle saldo a favor a Lucía hace falta su teléfono: con él lo usa. Agrégalo a su ficha.",
            faltaParaSaldo(true, lucia.copy(phone = null)))
        assertNull(faltaParaSaldo(true, lucia))
    }

    // MARK: - El JSON que viaja

    @Test fun `el cuerpo a saldo a favor lleva refundMethod, customerId, idempotencyKey y defective sólo cuando cuenta`() {
        val con = Json.parseToJsonElement(cuerpo(defective = true)).jsonObject
        assertEquals("STORE_CREDIT", con["refundMethod"]!!.jsonPrimitive.content)
        assertEquals("lucia", con["customerId"]!!.jsonPrimitive.content)
        assertEquals("llave-del-reembolso", con["idempotencyKey"]!!.jsonPrimitive.content)
        assertEquals(true, con["defective"]!!.jsonPrimitive.boolean)
        assertEquals(50000, con["amount"]!!.jsonPrimitive.int)
        val sin = Json.parseToJsonElement(cuerpo()).jsonObject
        assertFalse(sin.containsKey("defective"))
        // Un reembolso de siempre no cambia: sin las llaves nuevas.
        val deSiempre = Json.parseToJsonElement(repo.cuerpoDeReembolso(reason = "RETURNED_GOODS", amountCents = 100, refundMethod = "CASH")).jsonObject
        assertEquals(setOf("amount", "reason", "refundMethod"), deSiempre.keys)
    }

    @Test fun `compra con tarjeta, cambio parejo y reembolso a saldo - el JSON lleva STORE_CREDIT y customerId`() = runBlocking {
        server.enqueue(respuesta(201, ok))
        val credito = Transaction("payment", method = "OTHER", tenderSystemKind = "EXCHANGE_CREDIT", chainRefundMethod = "CREDIT_CARD",
            chainRefundLabel = "Tarjeta", chainRefundBlockedCode = "EXCHANGE_CHAIN_NEEDS_TERMINAL", customerId = "lucia")
        val metodo = refundMethodForSubmit(credito.tenderSystemKind, DEVOLVER_CON_SALDO)
        val llave = "llave-de-la-cadena"
        val body = repo.cuerpoDeReembolso(reason = "RETURNED_GOODS", amountCents = 50000, refundMethod = metodo,
            customerId = credito.customerId, idempotencyKey = llave)
        val desenlace = mandar(PendingRefund("venue", credito.id, body, llave).also { store.guardar(it) }, reenvio = true)
        assertTrue(desenlace is DesenlaceDeReembolso.Hecho)
        val enviado = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("STORE_CREDIT", enviado["refundMethod"]!!.jsonPrimitive.content)
        assertEquals("lucia", enviado["customerId"]!!.jsonPrimitive.content)
        assertEquals(llave, enviado["idempotencyKey"]!!.jsonPrimitive.content)
    }

    @Test fun `la terminal recibe storeCreditOnlyException con defecto y con cobro por error, y sin sólo saldo el cuerpo no cambia`() = runBlocking {
        val terminal = TerminalPaymentService(mockk(relaxed = true) {
            every { venueId } returns "venue"; every { accessToken } returns "token"
        }, OkHttpClient())
        terminal.baseUrl = server.url("/api/v1").toString().trimEnd('/')
        repeat(3) { server.enqueue(respuesta(200, """{"success":true,"status":"opened"}""")) }
        fun enviado() = Json.parseToJsonElement(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        terminal.requestRefundOnTerminal("t1", "payment", "Productos devueltos",
            storeCreditOnlyException = excepcionDeSoloSaldo(true, "RETURNED_GOODS", defective = true)).getOrThrow()
        assertEquals("DEFECTIVE", enviado()["storeCreditOnlyException"]!!.jsonPrimitive.content)
        terminal.requestRefundOnTerminal("t1", "payment", "Cargo accidental",
            storeCreditOnlyException = excepcionDeSoloSaldo(true, "ACCIDENTAL_CHARGE", defective = false)).getOrThrow()
        assertEquals("ACCIDENTAL_CHARGE", enviado()["storeCreditOnlyException"]!!.jsonPrimitive.content)
        terminal.requestRefundOnTerminal("t1", "payment", "Productos devueltos",
            storeCreditOnlyException = excepcionDeSoloSaldo(false, "RETURNED_GOODS", defective = true)).getOrThrow()
        assertEquals(setOf("requestId", "paymentId", "reason"), enviado().keys)
    }

    @Test fun `P1 D7 a la terminal viaja el importe elegido con su propina, y regresa con cuanto abrio`() = runBlocking {
        val terminal = TerminalPaymentService(mockk(relaxed = true) {
            every { venueId } returns "venue"; every { accessToken } returns "token"
        }, OkHttpClient())
        terminal.baseUrl = server.url("/api/v1").toString().trimEnd('/')
        fun enviado() = Json.parseToJsonElement(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        server.enqueue(respuesta(200, """{"success":true,"status":"opened","openedAmountCents":5000}"""))
        assertEquals(5000, terminal.requestRefundOnTerminal("t1", "payment", importe = ImporteParaLaTerminal(5000, 0)).getOrThrow())
        enviado().let { assertEquals(5000, it["amountCents"]!!.jsonPrimitive.int); assertEquals(0, it["tipRefundCents"]!!.jsonPrimitive.int) }
        // La propina la reparte el SERVIDOR: el campo no viaja. Y uno anterior no dice con cuánto abrió.
        server.enqueue(respuesta(200, """{"success":true,"status":"opened"}"""))
        assertNull(terminal.requestRefundOnTerminal("t1", "payment", importe = ImporteParaLaTerminal(5000, null)).getOrThrow())
        enviado().let { assertEquals(5000, it["amountCents"]!!.jsonPrimitive.int); assertFalse(it.containsKey("tipRefundCents")) }
    }

    // MARK: - Lo pendiente: se guarda antes, se borra sólo con éxito o con un rechazo definitivo

    @Test fun `se guarda en disco ANTES del POST y se borra con el éxito`() = runBlocking {
        var alLlegar: PendingRefund? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                alLlegar = runBlocking { store.pendiente("venue", "payment") }
                return respuesta(201, ok)
            }
        }
        val desenlace = mandar(pendiente())
        assertEquals(pendiente(), alLlegar)
        assertEquals("Lucía", (desenlace as DesenlaceDeReembolso.Hecho).data.storeCredit?.customerName)
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `un STORE_CREDIT_REJECTED libera lo pendiente y muestra el mensaje del servidor`() = runBlocking {
        store.guardar(pendiente())
        server.enqueue(respuesta(400, """{"success":false,"code":"STORE_CREDIT_REJECTED","message":"No se puede devolver ${'$'}600.00",""" +
            """"details":{"originalCode":null}}"""))
        val d = mandar(pendiente(), reenvio = true)
        assertEquals(DesenlaceDeReembolso.Rechazado("No se puede devolver \$600.00", "STORE_CREDIT_REJECTED"), d)
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `un 400 sin code también libera lo pendiente`() = runBlocking {
        store.guardar(pendiente())
        server.enqueue(respuesta(400, """{"success":false,"message":"customerId debe ser texto"}"""))
        assertTrue(mandar(pendiente(), reenvio = true) is DesenlaceDeReembolso.Rechazado)
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `IDEMPOTENCY_KEY_REUSED conserva lo pendiente`() = runBlocking {
        store.guardar(pendiente())
        server.enqueue(respuesta(409, """{"success":false,"code":"IDEMPOTENCY_KEY_REUSED","message":"Esta llave ya se usó."}"""))
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_LLAVE_REUSADA), mandar(pendiente(), reenvio = true))
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
    }

    @Test fun `los códigos sin prefijo que no son definitivos conservan lo pendiente`() = runBlocking {
        store.guardar(pendiente())
        for (code in listOf("REFUND_AUTHORITY_UNAVAILABLE", "REFUND_AUTHORITY_CHANGED", "ACTOR_MISMATCH", "ORDER_LOCK_SCOPE_TOO_LARGE")) {
            server.enqueue(respuesta(409, """{"success":false,"code":"$code","message":"Reintenta en un momento."}"""))
            assertEquals(DesenlaceDeReembolso.Pendiente("Reintenta en un momento."), mandar(pendiente(), reenvio = true))
            assertEquals(pendiente(), store.pendiente("venue", "payment"))
        }
        // Un 403 SIN el eco de su petición (un proxy, Cloudflare) no prueba nada: se conserva (con eco, también: Opción A).
        server.enqueue(sinEco(respuesta(403, """{"success":false,"message":"Permission 'payments:refund' required"}""")))
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_NO_CONFIRMADO), mandar(pendiente(), reenvio = true))
        for (status in listOf(401, 408, 429)) {
            server.enqueue(respuesta(status, """{"success":false,"message":"x"}"""))
            assertTrue(mandar(pendiente(), reenvio = true) is DesenlaceDeReembolso.Pendiente)
        }
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
    }

    @Test fun `un 503 y una respuesta perdida conservan lo pendiente`() = runBlocking {
        store.guardar(pendiente())
        server.enqueue(respuesta(503, """{"success":false,"message":"Servicio no disponible"}"""))
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_NO_CONFIRMADO), mandar(pendiente(), reenvio = true))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_NO_CONFIRMADO), mandar(pendiente(), reenvio = true))
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
    }

    // MARK: - Opción A (founder, 2-nov): nada se reenvía solo; sólo «Confirmar estado», un toque humano

    @Test fun `Opción A - al abrir la venta no sale ningún reenvío, ni con la sesión de quien lo pidió ni con la de otra persona`() = runBlocking {
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        for (pidio in listOf(pendiente(), pendiente(staffName = "Beatriz López"))) {
            store.guardar(pidio)
            val vm = vm(online, Transaction("payment", amount = 500.0, remainingRefundable = 0.0))
            vm.selectTransaction("payment")
            withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
            repeat(20) { yield(); kotlinx.coroutines.delay(10) }
            assertEquals("al abrir la venta no sale nada (${pidio.staffName})", 0, server.requestCount)
            assertNull(vm.avisoDeReembolso.value)
            withTimeout(5_000) { vm.reembolsoBloqueado.first { it } }
            assertNotNull(vm.motivoParaNoReembolsar("payment"))
            store.borrar(pidio)
        }
        assertEquals("Reembolso a saldo a favor sin confirmar (lo pidió Lupita)", avisoDelPendiente(pendiente()))
    }

    @Test fun `Confirmar estado - lo decide quien está, con SU sesión, la misma llave y en primer plano`() = runBlocking {
        val deBeatriz = pendiente(staffName = "Beatriz López")
        store.guardar(deBeatriz)
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val vm = vm(online, Transaction("payment", amount = 500.0, remainingRefundable = 0.0))
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        repeat(20) { yield(); kotlinx.coroutines.delay(10) }
        assertEquals(0, server.requestCount)
        assertEquals("Reembolso a saldo a favor sin confirmar (lo pidió Beatriz López)", avisoDelPendiente(vm.reembolsoPendiente.value!!))
        withTimeout(5_000) { vm.reembolsoBloqueado.first { it } }
        server.enqueue(respuesta(201, ok))
        vm.confirmarReembolsoPendiente()
        val confirmado = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(deBeatriz.body, confirmado.body.readUtf8())
        // Lo pide una persona: puede salir el PIN de gerente (su consentimiento); nunca va marcado de fondo.
        assertNull(confirmado.getHeader("X-Avoqado-Background"))
        assertEquals("Se confirmó el reembolso\nSaldo a favor para Lucía: \$500.00 · saldo nuevo \$500.00",
            withTimeout(10_000) { vm.avisoDeReembolso.first { it != null } })
        assertNull(vm.reembolsoPendiente.value)
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `un pendiente de una versión anterior - sin nombre, o con el staffId que ya no se usa - se lee y no sale nada solo`() = runBlocking {
        val base = """"venueId":"venue","paymentId":"payment","body":${kotlinx.serialization.json.JsonPrimitive(cuerpo())},"idempotencyKey":"llave-del-reembolso""""
        // Con `staffId` y `staffName` (la versión de «Quién lo pidió»): el `staffId` se ignora.
        assertEquals(pendiente(), jsonReembolsos.decodeFromString(PendingRefund.serializer(), """{$base,"staffId":"actor","staffName":"Lupita"}"""))
        // Sin ninguno de los dos: el aviso genérico.
        val viejo = jsonReembolsos.decodeFromString(PendingRefund.serializer(), """{$base}""")
        assertNull(viejo.staffName)
        store.guardar(viejo)
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val vm = vm(online, Transaction("payment", amount = 500.0, remainingRefundable = 0.0))
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        repeat(20) { yield(); kotlinx.coroutines.delay(10) }
        assertEquals(0, server.requestCount)
        assertEquals("Reembolso a saldo a favor sin confirmar", avisoDelPendiente(vm.reembolsoPendiente.value!!))
    }

    @Test fun `Opción A - al confirmar, un 403 NUNCA borra lo pendiente, ni con eco - se conserva y dice que lo confirme un gerente`() = runBlocking {
        // El SERVIDOR revisa el permiso ANTES de reconocer la llave: un 403 con eco no prueba que no se escribió (Codex apps r7 #2).
        server.enqueue(respuesta(403, """{"success":false,"message":"Permission 'payments:refund' required"}"""))
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_PIDE_GERENTE), mandar(pendiente(), reenvio = true))
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
        // Sin eco (un proxy) tampoco prueba nada: se conserva.
        server.enqueue(sinEco(respuesta(403, """{"success":false,"message":"Permission 'payments:refund' required"}""")))
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_NO_CONFIRMADO), mandar(pendiente(), reenvio = true))
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
        assertEquals(TextosCambio.REEMBOLSO_PIDE_GERENTE, mensajeDeReembolsoPendiente(403, null, "Permission 'payments:refund' required"))
        // Ningún envío va marcado de fondo.
        assertTrue(List(2) { server.takeRequest() }.all { it.getHeader("X-Avoqado-Background") == null })
    }

    // MARK: - La venta que no se pudo abrir dice por qué (hz:459741ee:D3)

    @Test fun `sin red, tocar una venta dice por qué y aun así muestra lo pendiente, y Confirmar estado no manda nada`() = runBlocking {
        store.guardar(pendiente())
        val sinRed = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns false }
        detalleSinRespuesta = true
        val vm = vm(sinRed, null)
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        assertEquals(TextosCambio.VENTA_SIN_RED, vm.detalleNoDisponible.value)
        assertNull(vm.selectedTransaction.value)
        assertTrue(withTimeout(5_000) { vm.reembolsoBloqueado.first { it } })
        vm.confirmarReembolsoPendiente()
        assertEquals(TextosCambio.SALDO_SIN_RED, withTimeout(10_000) { vm.avisoDeReembolso.first { it != null } })
        assertEquals(0, server.requestCount)
        assertNotNull(store.pendiente("venue", "payment"))
    }

    @Test fun `si el servidor contestó no dice sin conexión aunque la bandera del aparato siga vieja`() = runBlocking {
        val banderaVieja = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns false }
        val vm = vm(banderaVieja, null)
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.detalleNoDisponible.value == null) yield() }
        assertEquals(TextosCambio.VENTA_NO_ABRIO, vm.detalleNoDisponible.value)
        repeat(20) { yield(); kotlinx.coroutines.delay(10) } // Que termine la lectura de lo pendiente antes de restaurar el hilo.
    }

    @Test fun `con red, si el detalle falla dice que no se pudo abrir y se puede volver a tocar`() = runBlocking {
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val vm = vm(online, null)
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.detalleNoDisponible.value == null) yield() }
        assertEquals(TextosCambio.VENTA_NO_ABRIO, vm.detalleNoDisponible.value)
        assertFalse(vm.isLoadingDetail.value)
        vm.clearSelection()
        assertNull(vm.detalleNoDisponible.value)
        repeat(20) { yield(); kotlinx.coroutines.delay(10) } // Que termine la lectura de lo pendiente antes de restaurar Main.
    }

    @Test fun `una venta que sí abre no trae aviso, y tocar otra borra el de la anterior`() = runBlocking {
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val detalle = Transaction("payment", amount = 500.0, remainingRefundable = 500.0)
        val vm = vm(online, null)
        vm.selectTransaction("otra")
        withTimeout(5_000) { while (vm.detalleNoDisponible.value == null) yield() }
        coEvery { transaccionesDePrueba.fetchTransactionDetail("payment", "actor", "venue") } returns detalle
        vm.selectTransaction("payment")
        assertNull(vm.detalleNoDisponible.value)
        withTimeout(5_000) { while (vm.selectedTransaction.value == null) yield() }
        assertNull(vm.detalleNoDisponible.value)
        repeat(20) { yield(); kotlinx.coroutines.delay(10) } // Que termine la lectura de lo pendiente antes de restaurar Main.
    }

    // MARK: - Codex apps r8 #1: el envío sale con la sesión de quien tocó, o no sale

    /** El cliente con el [AuthInterceptor] de verdad: es ahí donde la petición toma su credencial. */
    private fun conLaCredencialDeVerdad() {
        repo = RefundRepository(secure, clienteDePrueba().addInterceptor(AuthInterceptor(secure)).build())
        repo.baseUrl = server.url("/api/v1").toString().trimEnd('/')
    }

    /** Lupita toca con la sesión 1; cuando la petición va a salir, un relevo por PIN ya instaló a Beatriz (sesión 2). */
    private fun entroOtraPersonaAlSalir() {
        every { secure.generacion } returns 1L
        every { secure.selloYAccess() } returns (2L to "token-de-beatriz")
    }

    private suspend fun ventaAbierta(): TransactionsViewModel {
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        return vm(online, Transaction("payment", amount = 500.0, remainingRefundable = 500.0)).also { it.selectTransaction("payment") }
    }

    @Test fun `Codex r8 1 - si entra otra persona entre Confirmar estado y el envío, no sale con su sesión y lo pendiente se conserva`() = runBlocking {
        conLaCredencialDeVerdad(); entroOtraPersonaAlSalir()
        store.guardar(pendiente())
        val vm = ventaAbierta()
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        vm.confirmarReembolsoPendiente()
        assertEquals(TextosCambio.REEMBOLSO_NO_CONFIRMADO, withTimeout(10_000) { vm.avisoDeReembolso.first { it != null } })
        assertEquals(0, server.requestCount)
        assertNotNull(store.pendiente("venue", "payment"))
    }

    /** Codex r11 #1: quedaba «sin confirmar», y quien entró lo hacía por primera vez creyendo que sólo preguntaba. */
    @Test fun `Codex r8 1 - el primer envío de la hoja tampoco sale con la sesión de otra persona, y como nunca salió no queda por confirmar`() = runBlocking {
        conLaCredencialDeVerdad(); entroOtraPersonaAlSalir()
        val vm = ventaAbierta()
        val noSalio = DesenlaceDeReembolso.Rechazado(TextosCambio.REEMBOLSO_NO_SALIO, null, definitivo = false)
        lateinit var envio: Deferred<DesenlaceDeReembolso>
        vm.tocarYEsperar { envio = enviarReembolso(pendiente()) } // al terminar relee los avisos: si `venueId` cambia a media lectura, truena
        assertEquals(noSalio, envio.await())
        assertNull(store.pendiente("venue", "payment"))
        every { secure.venueId } returns null // la sesión se cerró del todo
        assertEquals(noSalio, mandar(enEfectivo()))
        assertEquals(0, server.requestCount)
        assertEquals(emptyList<PendingRefund>(), store.deLaSucursal("venue"))
    }

    @Test fun `Codex r9 - frenado por el cambio de sesión, el siguiente toque ya sale con la sesión de quien está y la misma llave`() = runBlocking {
        conLaCredencialDeVerdad(); entroOtraPersonaAlSalir()
        val pidio = pendiente()
        store.guardar(pidio)
        val vm = ventaAbierta()
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        withTimeout(10_000) { vm.avisoDeReembolso.first { it != null } }
        assertEquals(0, server.requestCount)
        // Beatriz ya está en la pantalla y toca ella: su sesión es la de ahora.
        every { secure.generacion } returns 2L
        server.enqueue(respuesta(201, ok))
        vm.confirmarReembolsoPendiente()
        val confirmado = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("Bearer token-de-beatriz", confirmado.getHeader("Authorization"))
        assertEquals(pidio.body, confirmado.body.readUtf8())
        withTimeout(10_000) { ReembolsoEnPantalla.estado.first { (it as? EstadoDelReembolso.Termino)?.hecho == true } }
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `Codex r8 1 - con la misma sesión, Confirmar estado sale con la credencial de quien tocó`() = runBlocking {
        conLaCredencialDeVerdad()
        every { secure.generacion } returns 1L
        every { secure.selloYAccess() } returns (1L to "token-de-lupita")
        store.guardar(pendiente())
        val vm = ventaAbierta()
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        server.enqueue(respuesta(201, ok))
        vm.confirmarReembolsoPendiente()
        assertEquals("Bearer token-de-lupita", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        withTimeout(10_000) { vm.avisoDeReembolso.first { it != null } }
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `Codex r7 #2 - se escribió y se perdió la respuesta, un 403 al confirmar no lo borra y el gerente lo confirma con la misma llave`() = runBlocking {
        // 1) La cajera manda (el gerente autorizó con PIN): el servidor lo escribe y la respuesta se pierde.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertTrue(mandar(pendiente())
            is DesenlaceDeReembolso.Pendiente)
        val enviado = server.takeRequest().body.readUtf8()
        // 2) Se reabre la venta: no sale nada y «Emitir reembolso» queda apagado.
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val vm = vm(online, Transaction("payment", amount = 500.0, remainingRefundable = 400.0))
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        repeat(20) { yield(); kotlinx.coroutines.delay(10) }
        assertEquals(1, server.requestCount)
        withTimeout(5_000) { vm.reembolsoBloqueado.first { it } }
        // 3) «Confirmar estado» y un rechazo sin eco (un proxy): se conserva.
        server.enqueue(sinEco(respuesta(400, """{"success":false,"code":"STORE_CREDIT_REJECTED","message":"x"}""")))
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals(TextosCambio.REEMBOLSO_NO_CONFIRMADO,
            withTimeout(10_000) { vm.avisoDeReembolso.first { it == TextosCambio.REEMBOLSO_NO_CONFIRMADO } })
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
        withTimeout(5_000) { vm.reembolsoBloqueado.first { it } }
        // 4) Quien está no tiene permiso: 403 con eco. NO se borra (el permiso se revisa antes de reconocer la llave).
        server.enqueue(respuesta(403, """{"success":false,"message":"Permission 'payments:refund' required"}"""))
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals(TextosCambio.REEMBOLSO_PIDE_GERENTE,
            withTimeout(10_000) { vm.avisoDeReembolso.first { it == TextosCambio.REEMBOLSO_PIDE_GERENTE } })
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
        assertNotNull(vm.reembolsoPendiente.value)
        withTimeout(5_000) { vm.reembolsoBloqueado.first { it } }
        assertEquals(TextosCambio.REEMBOLSO_SIN_CONFIRMAR, vm.motivoParaNoReembolsar("payment"))
        // 5) El gerente toca «Confirmar estado»: misma llave; el servidor reconoce la repetición y contesta lo de la primera vez.
        server.enqueue(respuesta(201, ok))
        vm.confirmarReembolsoPendiente()
        assertEquals("Se confirmó el reembolso\nSaldo a favor para Lucía: \$500.00 · saldo nuevo \$500.00",
            withTimeout(10_000) { vm.avisoDeReembolso.first { it?.startsWith("Se confirmó") == true } })
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
        assertFalse(withTimeout(5_000) { vm.reembolsoBloqueado.first { !it } })
        // Los tres envíos llevan los MISMOS bytes (misma llave), ninguno de fondo, y no salió ninguno más.
        val confirmaciones = List(3) { server.takeRequest(5, TimeUnit.SECONDS)!! }
        assertTrue(confirmaciones.all { it.body.readUtf8() == enviado && it.getHeader("X-Avoqado-Background") == null })
        assertEquals(4, server.requestCount)
    }

    @Test fun `un pendiente de otra llave no se pisa, se dice que hay uno sin confirmar y no se borra con la llave equivocada`() = runBlocking {
        store.guardar(pendiente())
        assertEquals(DesenlaceDeReembolso.OtroPendiente,
            mandar(pendiente("otra-llave-123")))
        assertEquals(0, server.requestCount)
        store.borrar(pendiente("otra-llave-123"))
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
        assertNull(store.pendiente("otra-sucursal", "payment"))
    }

    // MARK: - La recuperación al abrir la venta (no la hoja), tras matar la app

    private fun vm(monitor: ConnectivityMonitor, detail: Transaction?, pendientes: RefundPendingStore = store,
                   roles: com.avoqado.pos.core.domain.RoleManager = mockk(relaxed = true)): TransactionsViewModel {
        val transactions = mockk<TransactionRepository>(relaxed = true)
        transaccionesDePrueba = transactions
        every { transactions.transactions } returns MutableStateFlow(emptyList())
        every { transactions.isLoading } returns MutableStateFlow(false)
        every { transactions.isLoadingMore } returns MutableStateFlow(false)
        coEvery { transactions.fetchTransactionDetail("payment", "actor", "venue") } returns detail
        coEvery { transactions.leerDetalle(any(), any(), any()) } coAnswers {
            LecturaDeDetalle(transactions.fetchTransactionDetail(arg(0), arg(1), arg(2)), detalleSinRespuesta)
        }
        coEvery { transactions.fetchTransactions(any(), any()) } returns Result.success(Unit)
        val factory = mockk<RefreshGateFactory> { every { create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }) }
        return apagarAlFinal(TransactionsViewModel(transactions, repo, mockk(relaxed = true), mockk(relaxed = true), roles,
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), secure, factory, monitor,
            mockk(relaxed = true), pendientes))
    }

    /**
     * Toca y espera a que TERMINE lo que lanzó el toque, no sólo a que salga su aviso (D36). Con `UnconfinedTestDispatcher` el modelo
     * sigue en un hilo de IO después de poner el aviso y suelta «en vuelo» justo después: un segundo toque que cae en ese hueco se
     * ignora a propósito (no se manda dos veces) y la prueba esperaba una petición que nunca salía. En el aparato no pasa: el aviso,
     * soltar «en vuelo» y el toque corren en el hilo principal. Úsalo antes de volver a tocar o de cambiar un mock que el toque lee.
     */
    private suspend fun TransactionsViewModel.tocarYEsperar(toque: TransactionsViewModel.() -> Unit) {
        val modelo = viewModelScope.coroutineContext.job
        val antes = modelo.children.toSet()
        toque()
        // También lo que lanzó eso (releer la venta): en la prueba corre en otro hilo y pisaba lo del siguiente toque.
        withTimeout(10_000) {
            var suyos = modelo.children.filter { it !in antes }.toList()
            while (suyos.isNotEmpty()) { suyos.joinAll(); suyos = modelo.children.filter { it !in antes }.toList() }
        }
    }

    @Test fun `Reembolso completo a saldo, se pierde la respuesta, se mata la app y al reabrir la venta Confirmar estado manda la misma llave`() = runBlocking {
        // 1) La cajera manda el reembolso completo a saldo: se guarda y el servidor SÍ lo escribe, pero la respuesta se pierde.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val primero = mandar(pendiente())
        assertTrue(primero is DesenlaceDeReembolso.Pendiente)
        val enviado = server.takeRequest().body.readUtf8()
        // 2) Se mata la app: el pendiente sobrevive en disco.
        reiniciarApp()
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
        // 3) Se reabre la venta por la navegación real (con todo devuelto el botón de Reembolso sale apagado): no sale nada solo.
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val venta = Transaction("payment", amount = 500.0, remainingRefundable = 0.0, customerName = "Mamá")
        val vm = vm(online, venta)
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        repeat(20) { yield(); kotlinx.coroutines.delay(10) }
        assertEquals(1, server.requestCount)
        // 4) La cajera toca «Confirmar estado»: se reenvía lo MISMO (misma llave), se muestra el resultado y lo pendiente se borra.
        server.enqueue(respuesta(201, ok))
        vm.confirmarReembolsoPendiente()
        val aviso = withTimeout(10_000) { vm.avisoDeReembolso.first { it != null } }
        assertEquals(enviado, server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("Se confirmó el reembolso\nSaldo a favor para Lucía: \$500.00 · saldo nuevo \$500.00", aviso)
        assertNull(vm.reembolsoPendiente.value)
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `sin red, al abrir la venta sólo se muestra lo pendiente y Confirmar estado avisa que necesita conexión`() = runBlocking {
        store.guardar(pendiente())
        val sinRed = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns false }
        val vm = vm(sinRed, Transaction("payment", amount = 500.0, remainingRefundable = 500.0))
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        repeat(20) { yield(); kotlinx.coroutines.delay(10) }
        assertNull(vm.avisoDeReembolso.value)
        assertEquals(pendiente(), vm.reembolsoPendiente.value)
        // «Confirmar estado» sin red: lo dice y no toca la red.
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals("El saldo a favor necesita conexión", withTimeout(5_000) { vm.avisoDeReembolso.first { it != null } })
        assertEquals(0, server.requestCount)
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
        // Vuelve la red y la cajera toca «Confirmar estado»: un rechazo definitivo (con eco) libera.
        every { sinRed.isOnline() } returns true
        server.enqueue(respuesta(422, """{"success":false,"code":"STORE_CREDIT_OVER_CAP","message":"El saldo a favor de Lucía pasaría de ${'$'}10,000."}"""))
        vm.confirmarReembolsoPendiente()
        assertEquals("El saldo a favor de Lucía pasaría de \$10,000.",
            withTimeout(10_000) { vm.avisoDeReembolso.first { it?.startsWith("El saldo a favor de") == true } })
        assertNull(vm.reembolsoPendiente.value)
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
    }

    /** Codex r10 #2: al confirmar no se escribe nada, así que el disco lleno ni lo frena ni cambia lo que se sabe. */
    @Test fun `con el disco lleno se puede confirmar y tocar Listo no se cae`() = runBlocking {
        store.guardar(pendiente())
        discoLleno = true
        server.enqueue(respuesta(201, ok))
        assertTrue(ReembolsoEnPantalla.reembolsar(repo, store, pendiente(), 0, reenvio = true) is DesenlaceDeReembolso.Hecho)
        tocarListo()
        assertNull(ReembolsoEnPantalla.estado.value)
        assertNull(store.pendiente("venue", "payment"))
        // Si además la app se cierra antes de poder escribir, vuelve a salir: confirmarlo otra vez no devuelve dos veces y ahora sí se quita.
        reiniciarApp()
        discoLleno = false
        assertNotNull(store.pendiente("venue", "payment"))
        server.enqueue(respuesta(201, ok))
        assertTrue(mandar(pendiente(), reenvio = true) is DesenlaceDeReembolso.Hecho)
        reiniciarApp()
        assertEquals(emptyList<PendingRefund>(), store.deLaSucursal("venue"))
        assertEquals("la misma llave las dos veces", server.takeRequest().body.readUtf8(), server.takeRequest().body.readUtf8())
    }

    private val conTelefonoDistinto = ok.replace(""""newBalanceCents":50000}""", """"newBalanceCents":50000,"phoneLast4":"5678","phoneMismatch":true}""")

    @Test fun `el envío directo que sale bien le dice a la cajera a quién, cuánto, el saldo nuevo y el teléfono que no coincide`() = runBlocking {
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val vm = vm(online, Transaction("payment", amount = 500.0, remainingRefundable = 500.0))
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        server.enqueue(respuesta(201, conTelefonoDistinto))
        val desenlace = vm.enviarReembolso(pendiente()).await()
        assertTrue(desenlace is DesenlaceDeReembolso.Hecho)
        // La hoja se cierra (su `onDismiss`): el aviso sigue en el detalle, no lo borra nada.
        vm.dismissIssueRefundSheet()
        assertEquals("Saldo a favor para Lucía: \$500.00 · saldo nuevo \$500.00\n" +
            "El saldo de Lucía se usa con el teléfono que termina en 5678, no con el de su ficha. Un gerente lo cambia en el DASHBOARD.",
            vm.avisoDeReembolso.value)
        assertNull(vm.reembolsoPendiente.value)
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `hz 801a9cf9 D2 - releer con la hoja abierta cambia los números y no cierra nada`() = runBlocking {
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val vm = vm(online, Transaction("payment", amount = 300.0, remainingRefundable = 300.0))
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        // Otra caja lo devolvió completo.
        coEvery { transaccionesDePrueba.fetchTransactionDetail("payment", "actor", "venue") } returns Transaction("payment", amount = 300.0, remainingRefundable = 0.0)
        vm.tocarYEsperar { releerVenta() }
        assertEquals(0.0, vm.selectedTransaction.value!!.remainingRefundable, 0.0)
        // Sin respuesta se queda como estaba.
        coEvery { transaccionesDePrueba.fetchTransactionDetail("payment", "actor", "venue") } returns null
        vm.tocarYEsperar { releerVenta() }
        assertEquals("payment", vm.selectedTransaction.value?.id)
    }

    @Test fun `cerrar la hoja con el envío en vuelo - el detalle muestra lo pendiente y el envío sigue hasta el final`() = runBlocking {
        val llego = java.util.concurrent.CountDownLatch(1)
        val liberar = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                llego.countDown()
                liberar.await(10, TimeUnit.SECONDS)
                return respuesta(201, ok)
            }
        }
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val vm = vm(online, Transaction("payment", amount = 500.0, remainingRefundable = 500.0))
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        val envio = vm.enviarReembolso(pendiente())
        // La hoja espera el desenlace en SU ámbito; la cajera la cierra con el POST en vuelo.
        val hoja = CoroutineScope(Dispatchers.Default).launch { envio.await() }
        assertTrue(llego.await(5, TimeUnit.SECONDS))
        hoja.cancel()
        vm.dismissIssueRefundSheet()
        // El detalle se entera: lo pendiente aparece y «Emitir reembolso» se apaga (sale con `reembolsoPendiente != null`).
        assertEquals(pendiente(), withTimeout(5_000) { vm.reembolsoPendiente.first { it != null } })
        assertTrue("el envío no se cancela con la hoja", envio.isActive)
        // El servidor contesta: el envío termina solo y el detalle queda con el abono.
        liberar.countDown()
        assertTrue(envio.await() is DesenlaceDeReembolso.Hecho)
        assertNull(vm.reembolsoPendiente.value)
        assertEquals("Saldo a favor para Lucía: \$500.00 · saldo nuevo \$500.00", vm.avisoDeReembolso.value)
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `al abrir la hoja otra vez vuelve la clienta de la venta`() {
        val saldo = apagarAlFinal(com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel(mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)))
        val venta = Transaction("payment", customerId = "mama", customerName = "Mamá")
        saldo.abrir(venta)
        saldo.escoger(com.avoqado.pos.customers.data.model.Customer("lucia", firstName = "Lucía", phone = "+525512345678"))
        assertEquals("lucia", saldo.cliente.value?.id)
        saldo.abrir(venta)
        assertEquals("mama", saldo.cliente.value?.id)
        assertNull(saldo.mensaje.value)
    }

    // MARK: - Ronda 2: la guarda de TODA devolución de la hoja

    private val okEfectivo = """{"success":true,"data":{"refundId":"refund-cash","amount":1.0,"remainingRefundable":0.0,"status":"COMPLETED"}}"""

    @Test fun `con un saldo a favor sin confirmar de A, un reembolso en efectivo de A se rechaza sin tocar la red, y el de B sí pasa`() = runBlocking {
        val sinRed = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns false }
        val vm = vm(sinRed, Transaction("payment", amount = 500.0, remainingRefundable = 500.0))
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        store.guardar(pendiente())
        // Lo que hace la hoja antes de CUALQUIER envío: la guarda; si da motivo, no se manda.
        suspend fun efectivo(pago: String): Result<AssociatedRefundData>? = if (vm.motivoParaNoReembolsar(pago) != null) null
            else repo.issueAssociatedRefund(pago, "RETURNED_GOODS", amountCents = 100, refundMethod = "CASH")
        assertEquals(TextosCambio.REEMBOLSO_SIN_CONFIRMAR, vm.motivoParaNoReembolsar("payment"))
        assertNull(efectivo("payment"))
        assertEquals(0, server.requestCount)
        // El detalle se entera: lo pendiente aparece y «Emitir reembolso» se apaga.
        assertEquals(pendiente(), vm.reembolsoPendiente.value)
        withTimeout(5_000) { vm.reembolsoBloqueado.first { it } }
        // Otra venta no se frena.
        server.enqueue(respuesta(201, okEfectivo))
        assertNull(vm.motivoParaNoReembolsar("otro"))
        assertTrue(efectivo("otro")!!.isSuccess)
        assertEquals("/api/v1/mobile/venues/venue/payments/otro/refund", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
    }

    @Test fun `con un envío a saldo en vuelo que aún no llega al disco, cerrar la hoja deja Emitir apagado y la guarda frena otro medio`() = runBlocking {
        val escribir = CompletableDeferred<Unit>()
        val lento = mockk<RefundPendingStore>()
        coEvery { lento.pendiente(any(), any(), any()) } returns null
        coEvery { lento.guardar(any()) } coAnswers { escribir.await(); true }
        coEvery { lento.borrar(any()) } returns Unit
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val vm = vm(online, Transaction("payment", amount = 500.0, remainingRefundable = 500.0), lento)
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        val envio = vm.enviarReembolso(pendiente())
        // La cajera cierra la hoja mientras el aparato todavía escribe: la relectura no ve nada en disco…
        vm.dismissIssueRefundSheet()
        assertNull(withTimeout(5_000) { vm.reembolsoPendiente.first { it == null } })
        // …pero el envío en vuelo cuenta: «Emitir reembolso» sigue apagado y la guarda frena el efectivo.
        assertTrue(withTimeout(5_000) { vm.reembolsoBloqueado.first { it } })
        assertEquals(TextosCambio.REEMBOLSO_SIN_CONFIRMAR, vm.motivoParaNoReembolsar("payment"))
        assertEquals(0, server.requestCount)
        // Termina de escribir y el servidor contesta: se libera.
        server.enqueue(respuesta(201, ok))
        escribir.complete(Unit)
        assertTrue(envio.await() is DesenlaceDeReembolso.Hecho)
        assertFalse(withTimeout(5_000) { vm.reembolsoBloqueado.first { !it } })
        assertNull(vm.motivoParaNoReembolsar("payment"))
    }

    private fun fuente(ruta: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir")!!).absoluteFile
        while (dir != null) { java.io.File(dir, ruta).takeIf { it.isFile }?.let { return it.readText() }; dir = dir.parentFile }
        error("No se encontró $ruta")
    }

    @Test fun `toda devolución de la hoja pasa primero por la guarda del saldo a favor`() {
        val hoja = fuente("app/src/main/java/com/avoqado/pos/transactions/presentation/IssueRefundSheet.kt")
        val terminal = hoja.substring(hoja.indexOf("fun mandarATerminal("), hoja.indexOf("fun abrirEnTerminal()"))
        val reembolsar = hoja.substring(hoja.indexOf("text = textoDelBotonDeReembolso("), hoja.indexOf("enabled = canSubmit", hoja.indexOf("text = textoDelBotonDeReembolso(")))
        for (trozo in listOf(terminal, reembolsar)) {
            val guarda = trozo.indexOf("antesDeReembolsar()")
            assertTrue("falta la guarda del saldo a favor", guarda > 0)
            assertTrue("la guarda va antes de tocar la red", guarda < trozo.indexOf("conexion.iniciar("))
        }
        val detalle = fuente("app/src/main/java/com/avoqado/pos/transactions/presentation/TransactionDetailSheet.kt")
        assertTrue(detalle.contains("antesDeReembolsar = { viewModel.motivoParaNoReembolsar(transaction.id) }"))
        assertTrue(detalle.contains("transaction.remainingRefundable > 0.001 && !reembolsoBloqueado"))
        // hz:801a9cf9:D2: tampoco un Cambio, que devuelve productos de la misma cuenta.
        assertTrue(detalle.contains("exchangeEntry.blockedReason ?: TextosCambio.REEMBOLSO_SIN_CONFIRMAR.takeIf { reembolsoBloqueado }"))
    }

    // MARK: - hz:801a9cf9:D2: TODO reembolso se guarda antes de salir, no sólo el saldo a favor

    /** $300 de $800 en efectivo: por importe, el SERVIDOR no lo puede distinguir de otro igual. Sólo la llave lo distingue. */
    private fun enEfectivo(llave: String = "llave-efectivo-1", pago: String = "payment", cuenta: String? = "cuenta", aviso: String? = null) =
        PendingRefund("venue", pago, repo.cuerpoDeReembolso(reason = "RETURNED_GOODS", amountCents = 30000, refundMethod = "CASH", idempotencyKey = llave),
            llave, "Lupita", orderId = cuenta, importeCents = 30000, aviso = aviso)
    private val sinPermiso = """{"success":false,"message":"Permission 'payments:refund' required"}"""
    private val conRed get() = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
    private fun ventaDe(cuenta: String? = "cuenta") = Transaction("payment", orderId = cuenta, amount = 800.0, remainingRefundable = 800.0)
    private fun perdida() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    @Test fun `D2 P1 - efectivo sin respuesta - se mata la app, la venta lo dice y Confirmar estado manda lo mismo, aunque sea otra persona`() = runBlocking {
        server.enqueue(perdida())
        val pedido = enEfectivo(aviso = "Reembolso emitido. Salió de otro cobro de esta cuenta: Efectivo.")
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_NO_CONFIRMADO), mandar(pedido))
        val enviado = server.takeRequest().body.readUtf8()
        reiniciarApp()
        every { secure.userId } returns "beatriz"
        val vm = vm(conRed, null)
        coEvery { transaccionesDePrueba.fetchTransactionDetail("payment", "beatriz", "venue") } returns ventaDe()
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        repeat(20) { yield(); kotlinx.coroutines.delay(10) }
        assertEquals("nada sale solo", 1, server.requestCount)
        assertEquals("Reembolso de $300.00 sin confirmar (lo pidió Lupita)", avisoDelPendiente(vm.reembolsoPendiente.value!!))
        withTimeout(5_000) { vm.reembolsoBloqueado.first { it } }
        assertEquals("Hay un reembolso sin confirmar", vm.motivoParaNoReembolsar("payment"))
        server.enqueue(respuesta(201, okEfectivo))
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals(enviado, server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("Se confirmó el reembolso\nReembolso emitido. Salió de otro cobro de esta cuenta: Efectivo.", vm.avisoDeReembolso.value)
        assertNull(vm.reembolsoPendiente.value)
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
        assertFalse(withTimeout(5_000) { vm.reembolsoBloqueado.first { !it } })
    }

    @Test fun `D2 P1 - si a la primera el servidor dijo que no, o nunca salió, no queda nada pendiente`() = runBlocking {
        val noes = listOf(
            respuesta(403, """{"success":false,"message":"Permission 'payments:refund' required"}""") to "No tienes permiso para reembolsar en efectivo. Reembólsalo por el mismo medio o pídele a un gerente que lo haga.",
            respuesta(409, """{"success":false,"code":"REFUND_SPLIT_CHANGED","message":"Lo que queda por devolver cambió."}""") to "Lo que queda por devolver cambió.",
            respuesta(400, """{"success":false,"message":"Ya no queda nada por devolver"}""") to "Ya no queda nada por devolver",
            respuesta(403, """{"success":false,"code":"REFUND_NEEDS_REFUND_TO_CASH","message":"x"}""") to "No tienes permiso para reembolsar en efectivo. Reembólsalo por el mismo medio o pídele a un gerente que lo haga.",
        )
        for ((n, caso) in noes.withIndex()) {
            server.enqueue(caso.first)
            val d = mandar(enEfectivo("llave-$n-abcdef")) as DesenlaceDeReembolso.Rechazado
            assertEquals(caso.second, d.mensaje)
            assertEquals("caso $n: sólo un «no» que vio la venta manda recalcular", n in 1..2, d.definitivo)
            assertNull("caso $n", store.pendiente("venue", "payment"))
        }
        // A saldo a favor igual: quedaba pendiente y el gerente que no lo autorizó lo hacía al confirmar (Codex r11 #2).
        server.enqueue(respuesta(403, """{"success":false,"message":"Permission 'payments:refund' required"}"""))
        assertEquals(DesenlaceDeReembolso.Rechazado("No tienes permiso para emitir reembolsos", null, definitivo = false), mandar(pendiente()))
        assertNull(store.pendiente("venue", "payment"))
        // Sin a quién conectarse nunca salió: se dice y tampoco queda.
        repo.baseUrl = "http://127.0.0.1:1/api/v1"
        assertEquals(DesenlaceDeReembolso.Rechazado(TextosCambio.REEMBOLSO_NO_SALIO_SIN_RED, null, definitivo = false), mandar(enEfectivo()))
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `D2 P1 - lo que no prueba que no entró se queda sin confirmar`() = runBlocking {
        val dudas = listOf(
            sinEco(respuesta(400, """{"success":false,"message":"x"}""")),
            respuesta(200, "<html>portal</html>"),
            respuesta(503, """{"success":false,"message":"x"}"""),
            respuesta(409, """{"success":false,"code":"REFUND_AUTHORITY_CHANGED","message":"Reintenta en un momento."}"""),
            perdida(),
            respuesta(201, okEfectivo).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY), // sí se hizo; el cuerpo llegó cortado
            // Un «no» cortado a la mitad: sin su `code` no se sabe cuál fue, y éste es de los que no prueban nada (Codex r7 #9).
            respuesta(409, """{"success":false,"code":"REFUND_AUTHORITY_CHANGED","message":"Reintenta en un momento."}""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        for ((n, duda) in dudas.withIndex()) for (pedido in listOf(enEfectivo("llave-$n-abcdef"), pendiente("llave-$n-saldo-1"))) {
            server.enqueue(duda.clone())
            assertTrue("caso $n", mandar(pedido) is DesenlaceDeReembolso.Pendiente)
            assertEquals("caso $n", pedido, store.pendiente("venue", "payment"))
            store.borrar(pedido)
        }
    }

    /**
     * OkHttp repite solo un envío si se corta una conexión que ya estaba abierta, y de ahí sólo se ve la última respuesta. El primero pudo
     * entrar: que la repetición diga «tu sesión venció», «no tienes permiso» (el PIN del gerente ya se gastó) o «no hay red» no lo desmiente.
     */
    @Test fun `D2 P1 - si OkHttp lo repitió solo, el no de la repetición no borra lo pendiente`() = runBlocking {
        val repeticiones = listOf(respuesta(401, "{}") to false, respuesta(403, sinPermiso) to false, respuesta(401, "{}") to true)
        for ((n, caso) in repeticiones.withIndex()) for (seCorta in listOf(true, false)) {
            val (repeticion, renovacionSinRed) = caso
            val conReintentos = clienteDePrueba().retryOnConnectionFailure(true)
                .apply { if (renovacionSinRed) authenticator { _, _ -> throw com.avoqado.pos.core.data.network.SesionSinRenovar("sin red") } }.build()
            val mio = RefundRepository(secure, conReintentos).also { it.baseUrl = repo.baseUrl }
            val antes = server.requestCount
            server.enqueue(respuesta(400, "{}")) // deja abierta la conexión que luego se corta
            mio.previewRefund("payment", PedidoDeReparto(emptyList(), aSaldo = false))
            if (seCorta) server.enqueue(perdida())
            server.enqueue(repeticion.clone())
            val pedido = enEfectivo("llave-$n-$seCorta-abc")
            val desenlace = mandar(pedido, con = mio)
            assertEquals("caso $n", if (seCorta) 3 else 2, server.requestCount - antes)
            if (seCorta) {
                assertTrue("caso $n: $desenlace", desenlace is DesenlaceDeReembolso.Pendiente)
                assertEquals("caso $n", pedido, store.pendiente("venue", "payment"))
                store.borrar(pedido)
            } else {
                assertTrue("caso $n: $desenlace", desenlace is DesenlaceDeReembolso.Rechazado)
                assertNull("caso $n", store.pendiente("venue", "payment"))
            }
        }
    }

    /** Codex r9 #4: tras leer «Reembolso completado», el disco no lo soltaba y la cuenta volvía a decir «sin confirmar»: no dejaba seguir con el otro cobro. */
    @Test fun `D2 P1 - lo que ya se supo no vuelve a salir aunque el disco no lo suelte, ni frena otro reembolso`() = runBlocking {
        for (contesta in listOf(respuesta(201, okEfectivo), respuesta(400, """{"success":false,"message":"Ya no queda nada por devolver"}"""))) {
            val deOtroCobro = enEfectivo("llave-del-otro-cobro", pago = "otro-cobro")
            val pedido = enEfectivo()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = contesta.clone().setHeader(ECO, request.getHeader(ECO)!!).also { discoLleno = true }
            }
            mandar(pedido)
            assertNull(ReembolsoEnPantalla.estado.value)
            assertNull(store.pendiente("venue", "payment", "cuenta"))
            assertEquals(emptyList<PendingRefund>(), store.deLaSucursal("venue"))
            // Con espacio otra vez, el siguiente entra y se lleva lo que el disco no había soltado: tampoco revive al reabrir la app.
            discoLleno = false
            store.guardar(deOtroCobro)
            reiniciarApp()
            assertEquals(listOf(deOtroCobro), store.deLaSucursal("venue"))
            store.borrar(deOtroCobro)
        }
    }

    /**
     * Codex r8 #4: lo guardado se borraba al contestar el SERVIDOR. Si la app moría o cambiaba la persona antes de tocar «Listo», nadie supo
     * que el dinero ya había salido y la venta ya no decía que faltaba confirmar.
     */
    @Test fun `D2 P1 - el que se hizo se queda guardado hasta que alguien lo lee`() = runBlocking {
        val vm = vm(conRed, ventaDe())
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        server.enqueue(respuesta(201, okEfectivo))
        vm.tocarYEsperar { enviarReembolso(enEfectivo()) }
        vm.tocarYEsperar { refreshPendingExchanges() }
        assertNull("quien lo está leyendo ya sabe cómo quedó", vm.reembolsoPendiente.value)
        assertEquals(emptyList<Any>(), vm.pendingExchangeNotices.value)
        assertNotNull(store.pendiente("venue", "payment"))
        // Se fue sin leerlo: entra otra persona, y la venta y la lista le dicen que falta confirmar.
        every { secure.generacion } returns 2L
        vm.tocarYEsperar { selectTransaction("payment") }
        assertEquals("Reembolso de $300.00 sin confirmar (lo pidió Lupita)", avisoDelPendiente(withTimeout(5_000) { vm.reembolsoPendiente.first { it != null } }!!))
        vm.tocarYEsperar { refreshPendingExchanges() }
        assertEquals(1, vm.pendingExchangeNotices.value.size)
        // «Confirmar estado» repite la misma llave y ella sí lo lee.
        server.takeRequest()
        server.enqueue(respuesta(201, okEfectivo))
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8().contains("llave-efectivo-1"))
        assertEquals(2L to "Se confirmó el reembolso", enPantalla().let { it.sesion to it.titulo })
        assertNotNull(store.pendiente("venue", "payment"))
        tocarListo()
        assertNull(store.pendiente("venue", "payment"))
    }

    /**
     * Codex r9 #1 y #2: guardar también el que NO se hizo hacía que «Confirmar estado» lo hiciera por primera vez: el gerente sólo quería saber
     * cómo quedó, el cliente ya se había arrepentido o en otra caja ya se lo habían devuelto. Nadie toca «Entendido»: la app se cierra antes.
     */
    @Test fun `D2 P1 - el que no se hizo no deja nada que confirmar, aunque nadie lo lea`() = runBlocking {
        val sinTelefono = respuesta(400, """{"success":false,"code":"STORE_CREDIT_REJECTED","message":"Falta su teléfono"}""")
        val noes = listOf(
            pendiente() to sinTelefono, // el que ya guardaban las versiones de hoy: a saldo a favor y sin lo que se veía en la venta
            enEfectivo() to respuesta(400, """{"success":false,"message":"Ya no queda nada por devolver"}"""),
            enEfectivo() to null, // sin red: nunca salió
        )
        val buena = repo.baseUrl
        for ((n, caso) in noes.withIndex()) for (reenvio in listOf(false, true)) {
            val (pedido, contesta) = caso
            if (contesta == null && reenvio) continue // al confirmar, que éste no salga no dice nada del de antes
            if (reenvio) store.guardar(pedido)
            if (contesta != null) server.enqueue(contesta.clone()) else repo.baseUrl = "http://127.0.0.1:1/api/v1"
            assertTrue("caso $n", ReembolsoEnPantalla.reembolsar(repo, store, pedido, 0, reenvio) is DesenlaceDeReembolso.Rechazado)
            repo.baseUrl = buena
            assertEquals("El reembolso no se hizo", enPantalla().titulo)
            reiniciarApp()
            assertEquals("caso $n", emptyList<PendingRefund>(), store.deLaSucursal("venue"))
        }
    }

    /**
     * Codex r8 #5 y r10 #1 a #3: entraba Beatriz con el envío de Ana en camino, «Confirmar estado» mandaba OTRO con la misma llave y el «no» de
     * uno borraba lo que el otro acababa de lograr, o dejaba por confirmar uno que ya se sabía que no se hizo.
     */
    @Test fun `D2 P1 - quien confirma el que otra persona dejó en camino espera ese mismo envío y lee cómo quedó`() = runBlocking {
        val casos = listOf(
            respuesta(201, okEfectivo) to "Se confirmó el reembolso",
            respuesta(400, """{"success":false,"message":"No hay suficiente efectivo en la caja"}""") to "El reembolso no se hizo",
            respuesta(503, "{}") to "Reembolso sin confirmar",
            respuesta(403, sinPermiso) to "El reembolso no se hizo",
        )
        for ((n, caso) in casos.withIndex()) {
            val contesta = java.util.concurrent.CountDownLatch(1)
            val llegaron = java.util.concurrent.atomic.AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    llegaron.incrementAndGet()
                    contesta.await(10, TimeUnit.SECONDS)
                    return caso.first.clone().setHeader(ECO, request.getHeader(ECO)!!)
                }
            }
            val pedido = enEfectivo("llave-del-caso-$n")
            val ana = async(Dispatchers.IO) { ReembolsoEnPantalla.reembolsar(repo, store, pedido, 1, reenvio = false) }
            withTimeout(5_000) { while (llegaron.get() == 0) yield() }
            val beatriz = async(Dispatchers.IO) { ReembolsoEnPantalla.reembolsar(repo, store, pedido, 2, reenvio = true) }
            withTimeout(5_000) { ReembolsoEnPantalla.estado.first { it?.sesion == 2L } }
            kotlinx.coroutines.delay(200)
            contesta.countDown()
            val deAna = ana.await()
            // «No tienes permiso» le tocaba a Ana, que fue quien lo mandó: a Beatriz se le dice que ése no se hizo (Codex r11 #3).
            assertEquals("caso $n", if (n == 3) (deAna as DesenlaceDeReembolso.Rechazado).copy(mensaje = TextosCambio.REEMBOLSO_DE_OTRA_PERSONA_NO_SE_HIZO) else deAna,
                beatriz.await())
            assertEquals("caso $n: salió una sola vez", 1, llegaron.get())
            assertEquals("caso $n", 2L to caso.second, enPantalla().let { it.sesion to it.titulo })
            tocarListo()
            // Sólo el que nadie sabe cómo quedó se sigue pudiendo confirmar.
            assertEquals("caso $n", pedido.takeIf { n == 2 }, store.pendiente("venue", "payment"))
            store.borrar(pedido)
        }
    }

    @Test fun `D2 P1 - quien espera la confirmación de otra persona no lee que a ella le falta permiso`() = runBlocking {
        val contesta = java.util.concurrent.CountDownLatch(1)
        val llegaron = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                llegaron.incrementAndGet()
                contesta.await(10, TimeUnit.SECONDS)
                return respuesta(403, sinPermiso).setHeader(ECO, request.getHeader(ECO)!!)
            }
        }
        store.guardar(enEfectivo())
        val ana = async(Dispatchers.IO) { ReembolsoEnPantalla.reembolsar(repo, store, enEfectivo(), 1, reenvio = true) }
        withTimeout(5_000) { while (llegaron.get() == 0) yield() }
        val gerente = async(Dispatchers.IO) { ReembolsoEnPantalla.reembolsar(repo, store, enEfectivo(), 2, reenvio = true) }
        withTimeout(5_000) { ReembolsoEnPantalla.estado.first { it?.sesion == 2L } }
        kotlinx.coroutines.delay(200)
        contesta.countDown()
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_PIDE_GERENTE), ana.await())
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_NO_CONFIRMADO), gerente.await())
        assertEquals("salió una sola vez", 1, llegaron.get())
        assertEquals("sigue por confirmar", enEfectivo(), store.pendiente("venue", "payment"))
    }

    /** Codex r10 #3: la pantalla seguía enseñando uno que ya se supo que no se hizo; confirmarlo lo guardaba otra vez y lo hacía por primera vez. */
    @Test fun `D2 P1 - confirmar uno que ya no está guardado no manda nada`() = runBlocking {
        val vm = vm(conRed, ventaDe())
        store.guardar(enEfectivo())
        vm.tocarYEsperar { selectTransaction("payment") }
        withTimeout(5_000) { vm.reembolsoPendiente.first { it != null } }
        store.borrar(enEfectivo())
        assertEquals(DesenlaceDeReembolso.YaSeSupo, ReembolsoEnPantalla.reembolsar(repo, store, enEfectivo(), 0, reenvio = true))
        tocarListo()
        // Y desde el botón de Ventas se dice: antes se quitaba en silencio (Codex r11 #4).
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals("Ya no hay nada por confirmar", enPantalla().titulo)
        assertNull(vm.reembolsoPendiente.value)
        assertEquals(0, server.requestCount)
        assertEquals(emptyList<PendingRefund>(), store.deLaSucursal("venue"))
    }

    /** El mismo caso con Beatriz en OTRA venta: lo de Ana ya no tiene qué confirmar, esté lo que esté en la pantalla. */
    @Test fun `D2 P1 - el no que llega tarde sí quita lo suyo si nadie más lo mandó`() = runBlocking {
        val contestaAAna = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val deAna = request.path!!.contains("/payment/")
                if (deAna) contestaAAna.await(10, TimeUnit.SECONDS)
                return (if (deAna) respuesta(400, """{"success":false,"message":"No hay suficiente efectivo en la caja"}""") else respuesta(503, "{}"))
                    .setHeader(ECO, request.getHeader(ECO)!!)
            }
        }
        val deBeatriz = enEfectivo("llave-de-beatriz", pago = "otro", cuenta = "otra-cuenta")
        val ana = async(Dispatchers.IO) { ReembolsoEnPantalla.reembolsar(repo, store, enEfectivo(), 1, reenvio = false) }
        withTimeout(5_000) { while (store.pendiente("venue", "payment") == null) yield() }
        assertTrue(ReembolsoEnPantalla.reembolsar(repo, store, deBeatriz, 2, reenvio = false) is DesenlaceDeReembolso.Pendiente)
        contestaAAna.countDown()
        assertTrue(ana.await() is DesenlaceDeReembolso.Rechazado)
        assertEquals(listOf(deBeatriz), store.deLaSucursal("venue"))
        assertEquals("y la pantalla sigue diciendo lo de Beatriz", 2L, enPantalla().sesion)
    }

    /** Codex r8 #2: repetido con la misma llave, un «no salió» es de este intento; el de antes pudo entrar. */
    @Test fun `D2 P1 - si el mismo ya había salido, que éste no salga no prueba que no se hizo`() = runBlocking {
        server.enqueue(perdida())
        assertTrue(mandar(enEfectivo()) is DesenlaceDeReembolso.Pendiente)
        repo.baseUrl = "http://127.0.0.1:1/api/v1"
        assertTrue(mandar(enEfectivo()) is DesenlaceDeReembolso.Pendiente)
        assertNotNull(store.pendiente("venue", "payment"))
    }

    @Test fun `D2 P1 - con una tarjeta de la venta abierta en la terminal, el efectivo no se hizo y dice cuándo`() = runBlocking {
        server.enqueue(respuesta(409, """{"success":false,"code":"STORE_CREDIT_TERMINAL_REFUND_IN_PROGRESS","message":"x"}"""))
        assertEquals(DesenlaceDeReembolso.Rechazado(TextosCambio.REEMBOLSO_ESPERA_A_LA_TERMINAL, "STORE_CREDIT_TERMINAL_REFUND_IN_PROGRESS"),
            mandar(enEfectivo()))
        assertNull(store.pendiente("venue", "payment"))
    }

    /** Como Square: nadie se va a otra venta a medio reembolso, así que quien lo mandó siempre ve ahí mismo cómo quedó. */
    @Test fun `D2 P1 - con el reembolso en camino no se cambia de venta, y cómo quedó se dice en la suya`() = runBlocking {
        val vm = vm(conRed, ventaDe())
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        suspend fun sinPoderSalir(contesta: MockResponse, toque: TransactionsViewModel.() -> Unit) {
            val antes = server.requestCount
            server.enqueue(contesta.setHeadersDelay(500, TimeUnit.MILLISECONDS))
            vm.tocarYEsperar {
                toque()
                runBlocking { withTimeout(5_000) { while (server.requestCount == antes) kotlinx.coroutines.delay(5) } }
                selectTransaction("ajeno")
                clearSelection()
                assertEquals("payment", selectedTransactionId.value)
                assertEquals("payment", selectedTransaction.value?.id)
            }
        }
        sinPoderSalir(respuesta(503, "{}")) { enviarReembolso(enEfectivo()) }
        assertEquals(TextosCambio.REEMBOLSO_NO_CONFIRMADO, vm.avisoDeReembolso.value)
        assertNotNull(vm.reembolsoPendiente.value)
        val sinEfectivo = """{"success":false,"message":"No hay suficiente efectivo en la caja"}"""
        sinPoderSalir(respuesta(400, sinEfectivo)) { confirmarReembolsoPendiente() }
        assertEquals("No hay suficiente efectivo en la caja", vm.avisoDeReembolso.value)
        assertNull(vm.reembolsoPendiente.value)
        tocarListo()
        sinPoderSalir(respuesta(400, sinEfectivo)) { enviarReembolso(enEfectivo("llave-de-otro-intento")) }
        assertEquals("No hay suficiente efectivo en la caja", vm.avisoDeReembolso.value)
        vm.selectTransaction("ajeno")
        assertEquals("con todo contestado sí se cambia", "ajeno", vm.selectedTransactionId.value)
        assertNull("no se escribe en la venta de otro cliente", vm.avisoDeReembolso.value)
    }

    /** Con dos direcciones (IPv4 e IPv6) la primera falla viaja escondida en la segunda; con la red lenta, ni siquiera dice «no conectó». */
    @Test fun `D2 P1 - sin conectar con ninguna dirección, o sin conectar a tiempo, tampoco salió`() = runBlocking {
        val dosDirecciones = object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf("::1", "127.0.0.1").map(java.net.InetAddress::getByName)
        }
        val clientes = listOf(
            clienteDePrueba().retryOnConnectionFailure(true).dns(dosDirecciones).build(),
            clienteDePrueba().addInterceptor { throw java.net.SocketTimeoutException("failed to connect after 10000ms") }.build(),
        )
        for ((n, cliente) in clientes.withIndex()) {
            val mio = RefundRepository(secure, cliente).also { it.baseUrl = "http://muerto.local:1/api/v1" }
            assertEquals("caso $n", DesenlaceDeReembolso.Rechazado(TextosCambio.REEMBOLSO_NO_SALIO_SIN_RED, null, definitivo = false),
                mandar(enEfectivo("llave-$n-abcdef"), con = mio))
            assertNull("caso $n", store.pendiente("venue", "payment"))
        }
    }

    /** Igual que en efectivo. Al confirmar no: la duda es del envío anterior. */
    @Test fun `D2 P1 - a saldo a favor, el primero que nunca salió no queda sin confirmar`() = runBlocking {
        repo.baseUrl = "http://127.0.0.1:1/api/v1"
        assertEquals(DesenlaceDeReembolso.Rechazado(TextosCambio.REEMBOLSO_NO_SALIO_SIN_RED, null, definitivo = false), mandar(pendiente()))
        assertNull(store.pendiente("venue", "payment"))
        store.guardar(pendiente())
        assertTrue(mandar(pendiente(), reenvio = true) is DesenlaceDeReembolso.Pendiente)
        assertEquals(pendiente(), store.pendiente("venue", "payment"))
    }

    /** Como Square: la pantalla que decía «Reembolsando…» dice cómo quedó ANTES de releer la venta, que con la red lenta tarda. */
    @Test fun `D2 P1 - cómo quedó se dice en cuanto contesta, sin esperar a que la venta se relea`() = runBlocking {
        val vm = vm(conRed, ventaDe())
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        val relectura = CompletableDeferred<Unit>()
        coEvery { transaccionesDePrueba.fetchTransactionDetail("payment", "actor", "venue") } coAnswers { relectura.await(); ventaDe() }
        server.enqueue(respuesta(201, okEfectivo))
        vm.enviarReembolso(enEfectivo().copy(conQue = "Efectivo"))
        val termino = withTimeout(5_000) { ReembolsoEnPantalla.estado.first { it is EstadoDelReembolso.Termino } }
        assertEquals(EstadoDelReembolso.Termino(0, "Reembolso completado", "$300.00\nEfectivo", hecho = true), enPantalla())
        withTimeout(5_000) { vm.selectedTransaction.first { it == null } } // la venta todavía se está leyendo
        vm.selectTransaction("ajeno")
        assertEquals("irse a otra venta no borra lo que ya se dijo", termino, ReembolsoEnPantalla.estado.value)
        relectura.complete(Unit)
        tocarListo()

        server.enqueue(respuesta(503, "{}"))
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        vm.tocarYEsperar { enviarReembolso(enEfectivo("llave-de-otro-intento")) }
        assertEquals(EstadoDelReembolso.Termino(0, "Reembolso sin confirmar", TextosCambio.REEMBOLSO_NO_CONFIRMADO, hecho = false), enPantalla())
        server.enqueue(respuesta(201, okEfectivo))
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals(EstadoDelReembolso.Termino(0, "Se confirmó el reembolso", "$300.00", hecho = true), enPantalla())
    }

    /** Codex r7 #6: con la hoja abierta el «no» sólo lo decía ella; si la tableta giraba a media espera, nadie lo decía. */
    @Test fun `D2 P1 - un no con la hoja abierta también lo dice la pantalla, y es de quien lo tocó`() = runBlocking {
        every { secure.generacion } returns 7L
        val roles = mockk<com.avoqado.pos.core.domain.RoleManager>(relaxed = true) { every { canIssueRefund } returns true }
        val vm = vm(conRed, ventaDe(), roles = roles)
        vm.selectTransaction("payment")
        withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
        vm.onIssueRefundTapped()
        assertTrue(vm.issueRefundSheetVisible.value)
        server.enqueue(respuesta(400, """{"success":false,"message":"No hay suficiente efectivo en la caja"}"""))
        vm.tocarYEsperar { enviarReembolso(enEfectivo()) }
        assertEquals(EstadoDelReembolso.Termino(7, "El reembolso no se hizo", "No hay suficiente efectivo en la caja", hecho = false), enPantalla())
        assertTrue("la hoja se queda con lo capturado", vm.issueRefundSheetVisible.value)
        Unit
    }

    /** Quien lo pidió ya no está cuando contesta: ni el dinero, ni lo guardado, ni lo escrito en la hoja dependen de él. */
    @Test fun `D2 P1 - si a media espera se va quien lo pidió, el reembolso termina completo`() = runBlocking {
        val hoja = "payment|actor"
        val escrito = BorradorDelReembolso.estado(hoja, "motivo") { "" }.also { it.value = "Cambió de opinión" }
        val vm = vm(conRed, ventaDe())
        server.enqueue(respuesta(201, okEfectivo).setHeadersDelay(800, TimeUnit.MILLISECONDS))
        val espera = vm.enviarReembolso(enEfectivo())
        withTimeout(5_000) { ReembolsoEnPantalla.estado.first { it is EstadoDelReembolso.EnCamino } }
        vm.viewModelScope.cancel()
        assertEquals("Reembolso completado", (withTimeout(5_000) { ReembolsoEnPantalla.estado.first { it is EstadoDelReembolso.Termino } } as EstadoDelReembolso.Termino).titulo)
        assertTrue(espera.isCancelled)
        tocarListo()
        assertNull("ya no queda nada por confirmar", store.pendiente("venue", "payment"))
        assertNotSame("la hoja empieza de cero", escrito, BorradorDelReembolso.estado(hoja, "motivo") { "" })
        BorradorDelReembolso.olvidar(hoja)
    }

    /** Los plazos de OkHttp son por tramo: sumados pasaban de lo que promete la pantalla. El gerente que busca su PIN no cuenta. */
    @Test fun `D2 P1 - la espera completa tiene tope, y el PIN del gerente no la gasta`() = runBlocking {
        fun con(cliente: OkHttpClient) = RefundRepository(secure, cliente).also { it.baseUrl = repo.baseUrl; it.topeDelEnvioMs = 1_000 }
        val aGotas = respuesta(201, okEfectivo).throttleBody(1, 300, TimeUnit.MILLISECONDS) // nunca vence un tramo
        // Encolada, el servidor de mentira también LEE el pedido a gotas y nunca la contesta: le tocaba al siguiente envío.
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = aGotas }
        val inicio = System.nanoTime()
        assertTrue(mandar(enEfectivo(), con = con(clienteDePrueba().build())) is DesenlaceDeReembolso.Pendiente)
        assertTrue("tardó ${(System.nanoTime() - inicio) / 1_000_000} ms", System.nanoTime() - inicio < 6_000_000_000)
        store.borrar(enEfectivo())
        server.dispatcher = ComoElServidor()

        // Quien no obedece a `cancel()`: la sesión que tarda en renovarse (el único envío trae su «no») y la dirección que no se encuentra
        // (nada salió). La caja deja de esperar a su hora, consta que no se hizo, y lo que se destraba después ya no sale (Codex r7 #8).
        val destrabar = java.util.concurrent.CountDownLatch(1)
        fun trabado() { destrabar.await(20, TimeUnit.SECONDS) }
        server.enqueue(respuesta(401, "{}"))
        val renovando = clienteDePrueba().authenticator { _, r -> trabado(); r.request.newBuilder().header("Authorization", "otra").build() }.build()
        val buscando = clienteDePrueba().dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = trabado().let { listOf(java.net.InetAddress.getByName("127.0.0.1")) }
        }).build()
        for ((n, cliente) in listOf(renovando, buscando).withIndex()) {
            val toque = System.nanoTime()
            assertEquals("caso $n", DesenlaceDeReembolso.Rechazado(TextosCambio.REEMBOLSO_NO_SALIO_SIN_RED, null, definitivo = false),
                mandar(enEfectivo(), con = con(cliente).also { if (n == 1) it.baseUrl = repo.baseUrl.replace("127.0.0.1", "caja.local").replace("localhost", "caja.local") }))
            assertTrue("caso $n: tardó ${(System.nanoTime() - toque) / 1_000_000} ms", System.nanoTime() - toque < 6_000_000_000)
            assertNull("caso $n", store.pendiente("venue", "payment"))
        }
        val salieron = server.requestCount
        destrabar.countDown()
        kotlinx.coroutines.delay(500)
        assertEquals("lo cancelado no sale", salieron, server.requestCount)

        server.enqueue(respuesta(403, "{}"))
        server.enqueue(respuesta(201, okEfectivo))
        val conPin = clienteDePrueba().addInterceptor { chain ->
            chain.proceed(chain.request()).close()
            Thread.sleep(1_500) // el gerente teclea
            chain.proceed(chain.request())
        }.build()
        assertTrue(mandar(enEfectivo(), con = con(conPin)) is DesenlaceDeReembolso.Hecho)
    }

    @Test fun `D2 P1 - al confirmar, un 403 y una red caída no lo borran, y un no definitivo sí`() = runBlocking {
        val pedido = enEfectivo()
        store.guardar(pedido)
        server.enqueue(respuesta(403, """{"success":false,"message":"Permission 'payments:refund' required"}"""))
        assertEquals(DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_PIDE_GERENTE), mandar(pedido, reenvio = true))
        val buena = repo.baseUrl
        repo.baseUrl = "http://127.0.0.1:1/api/v1"
        assertTrue(mandar(pedido, reenvio = true) is DesenlaceDeReembolso.Pendiente)
        assertEquals(pedido, store.pendiente("venue", "payment"))
        repo.baseUrl = buena
        server.enqueue(respuesta(409, """{"success":false,"code":"REFUND_SPLIT_CHANGED","message":"Lo que queda por devolver cambió."}"""))
        assertEquals("Lo que queda por devolver cambió.", (mandar(pedido, reenvio = true) as DesenlaceDeReembolso.Rechazado).mensaje)
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `D2 P1 - si nunca llegó y lo rehicieron por otro lado, al confirmar no se hace otro y la caja lo dice`() = runBlocking {
        fun vistas(ids: List<String>?) = Json.parseToJsonElement(repo.cuerpoDeReembolso(reason = "RETURNED_GOODS", amountCents = 100, devolucionesDelFolioVistas = ids)).jsonObject["devolucionesDelFolioVistas"]?.toString()
        assertEquals("«no había ninguno» también viaja", listOf("[]", """["r1"]""", null), listOf(vistas(emptyList()), vistas(listOf("r1")), vistas(null)))
        val pedido = enEfectivo()
        store.guardar(pedido)
        server.enqueue(respuesta(409, """{"success":false,"code":"PACK_NEW_REFUND","message":"Mientras capturabas se registró otra devolución: revísala."}"""))
        assertEquals(DesenlaceDeReembolso.Rechazado(TextosCambio.REEMBOLSO_YA_HAY_OTRO, "PACK_NEW_REFUND"), mandar(pedido, reenvio = true))
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `D2 P1 - lo que pidió desde otro cobro de la cuenta también frena éste, y se confirma en el suyo`() = runBlocking {
        store.guardar(enEfectivo("llave-del-otro", pago = "otro"))
        store.guardar(enEfectivo("llave-de-otra-venta", pago = "ajeno", cuenta = "otra-cuenta"))
        val vm = vm(conRed, ventaDe())
        vm.selectTransaction("payment")
        assertEquals("otro", withTimeout(5_000) { vm.reembolsoPendiente.first { it != null } }!!.paymentId)
        withTimeout(5_000) { vm.reembolsoBloqueado.first { it } }
        assertNotNull(vm.motivoParaNoReembolsar("payment"))
        assertEquals(DesenlaceDeReembolso.OtroPendiente, vm.enviarReembolso(enEfectivo("llave-nueva-1")).await())
        assertEquals(0, server.requestCount)
        server.enqueue(respuesta(201, okEfectivo))
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals("/api/v1/mobile/venues/venue/payments/otro/refund", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        tocarListo()
        assertNull(store.pendiente("venue", "payment", "cuenta"))
        assertNotNull(store.pendiente("venue", "ajeno"))
        assertEquals("payment", vm.selectedTransaction.value?.id)
    }

    @Test fun `D2 P1 - si la tableta giró a media espera, quien cierra la hoja y olvida lo escrito es el detalle`() = runBlocking {
        val roles = mockk<com.avoqado.pos.core.domain.RoleManager>(relaxed = true) { every { canIssueRefund } returns true }
        for (caso in listOf(perdida(), respuesta(201, okEfectivo))) {
            val vm = vm(conRed, ventaDe(), roles = roles)
            vm.selectTransaction("payment")
            withTimeout(5_000) { vm.selectedTransaction.first { it != null } }
            vm.onIssueRefundTapped()
            assertTrue(vm.issueRefundSheetVisible.value)
            BorradorDelReembolso.reanudar("payment|actor")
            server.enqueue(caso)
            // Nadie espera el resultado: la hoja que lo pidió ya no existe.
            vm.tocarYEsperar { enviarReembolso(enEfectivo()) }
            assertFalse("una hoja viva aquí mandaría otra llave", vm.issueRefundSheetVisible.value)
            assertFalse("empieza de cero", BorradorDelReembolso.reanudar("payment|actor"))
            BorradorDelReembolso.olvidar("payment|actor")
            store.pendiente("venue", "payment")?.let { store.borrar(it) }
        }
    }

    @Test fun `D2 - un no definitivo al confirmar relee la venta y lo dice`() = runBlocking {
        store.guardar(enEfectivo())
        val vm = vm(conRed, ventaDe())
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        coEvery { transaccionesDePrueba.fetchTransactionDetail("payment", "actor", "venue") } returns ventaDe().copy(remainingRefundable = 0.0)
        server.enqueue(respuesta(400, """{"success":false,"message":"Ya no queda nada por devolver"}"""))
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals("Ya no queda nada por devolver", vm.avisoDeReembolso.value)
        assertEquals(EstadoDelReembolso.Termino(0, "El reembolso no se hizo", "Ya no queda nada por devolver", hecho = false), enPantalla())
        withTimeout(5_000) { vm.selectedTransaction.first { it?.remainingRefundable == 0.0 } }
        assertNull(vm.reembolsoPendiente.value)
    }

    @Test fun `D2 - sin red, Confirmar estado de un efectivo no habla del saldo a favor`() = runBlocking {
        store.guardar(enEfectivo())
        val vm = vm(mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns false }, ventaDe())
        vm.selectTransaction("payment")
        withTimeout(5_000) { while (vm.reembolsoPendiente.value == null) yield() }
        vm.tocarYEsperar { confirmarReembolsoPendiente() }
        assertEquals("Sin conexión: toca «Confirmar estado» cuando vuelva internet.", vm.avisoDeReembolso.value)
        assertEquals(0, server.requestCount)
    }

    // MARK: - Codex apps r1

    // MARK: - Codex apps r2: la prueba de origen es el X-Correlation-ID devuelto

    @Test fun `sólo un rechazo con el eco de su X-Correlation-ID libera lo pendiente - sin eco, con otro eco, HTML o JSON de un proxy se conserva`() = runBlocking {
        store.guardar(pendiente())
        val nuestro400 = """{"success":false,"message":"customerId debe ser texto"}"""
        val rechazado = """{"success":false,"code":"STORE_CREDIT_REJECTED","message":"No se puede devolver ${'$'}600.00"}"""
        val seConservan = listOf(
            sinEco(MockResponse().setResponseCode(400).setHeader("Content-Type", "text/html").setBody("<html><body>Bad Request</body></html>")),
            sinEco(MockResponse().setResponseCode(400)),
            sinEco(respuesta(400, """{"message":"Bad Request"}""")),
            sinEco(respuesta(400, """{"error":"bad request"}""")),
            sinEco(respuesta(400, nuestro400)),
            sinEco(respuesta(400, rechazado)),
            conEcoAjeno(respuesta(400, nuestro400)),
            conEcoAjeno(respuesta(400, rechazado)),
        )
        for ((n, r) in seConservan.withIndex()) {
            server.enqueue(r)
            assertEquals("respuesta $n", DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_NO_CONFIRMADO), mandar(pendiente(), reenvio = true))
            assertEquals(pendiente(), store.pendiente("venue", "payment"))
        }
        // Cada intento (el primero y cada reenvío con la MISMA llave) lleva su propio X-Correlation-ID.
        val ids = List(seConservan.size) { server.takeRequest().getHeader(ECO) }
        assertTrue(ids.toString(), ids.all { !it.isNullOrBlank() })
        assertEquals(ids.size, ids.toSet().size)
        // Con el eco de su petición, el 400 sin código y el STORE_CREDIT_ sí son definitivos.
        server.enqueue(respuesta(400, nuestro400))
        assertEquals(DesenlaceDeReembolso.Rechazado("customerId debe ser texto", null), mandar(pendiente(), reenvio = true))
        assertNull(store.pendiente("venue", "payment"))
        store.guardar(pendiente())
        server.enqueue(respuesta(400, rechazado))
        assertEquals(DesenlaceDeReembolso.Rechazado("No se puede devolver \$600.00", "STORE_CREDIT_REJECTED"), mandar(pendiente(), reenvio = true))
        assertNull(store.pendiente("venue", "payment"))
        // El eco sólo decide si un RECHAZO es definitivo: un 2xx sin eco sigue siendo el éxito.
        store.guardar(pendiente())
        server.enqueue(sinEco(respuesta(201, ok)))
        assertTrue(mandar(pendiente(), reenvio = true) is DesenlaceDeReembolso.Hecho)
        assertNull(store.pendiente("venue", "payment"))
    }

    @Test fun `Reembolso - girar o cerrar con el alta en vuelo, escoger a Beatriz y que llegue Ana - sigue Beatriz`() = runBlocking {
        for (girando in listOf(true, false)) {
            val llegaAna = CompletableDeferred<Unit>()
            val clientes = apagarAlFinal(clientesConAltaEnVuelo(llegaAna, "ana", "Ana"))
            val saldo = apagarAlFinal(com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel(mockk(relaxed = true),
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)))
            saldo.abrir(Transaction("payment", customerId = "mama", customerName = "Mamá"))
            // La hoja guarda su bandera y el número del alta con `remember(transaction.id)`: al girar no vuelven.
            val hoja = PantallaConAlta(clientes, sobreviveAlGiro = false) { saldo.escoger(it); cerrarFormulario() }
            hoja.abrirFormulario(); hoja.guardar("Ana")
            if (girando) hoja.girar() else hoja.cerrarFormulario()
            saldo.escoger(com.avoqado.pos.customers.data.model.Customer("beatriz", firstName = "Beatriz", phone = "+525533334444"))
            llegaAna.complete(Unit)
            withTimeout(5_000) { while (clientes.isSaving.value) yield() }
            hoja.componer(); hoja.abrirFormulario(); hoja.componer()
            assertEquals("girando=$girando", "beatriz", saldo.cliente.value?.id)
            // La clienta sí quedó creada (arriba de la lista); sólo no se liga.
            assertEquals("ana", clientes.customers.value.first().id)
        }
    }

    @Test fun `O-3 en el Reembolso la clienta de la venta muestra el teléfono que manda el servidor, salvo que ya se escogió a otra`() = runBlocking {
        fun ana() = com.avoqado.pos.customers.data.model.Customer("ana", firstName = "Ana", lastName = "López", phone = "+525511112222")
        var llega = CompletableDeferred<Unit>()
        val customers = mockk<com.avoqado.pos.customers.data.CustomersRepository>(relaxed = true)
        coEvery { customers.buscarClientes("Ana López") } coAnswers {
            llega.await(); Result.success(com.avoqado.pos.customers.data.model.PaginaDeClientes(listOf(ana()), 1))
        }
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val saldo = apagarAlFinal(com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel(customers,
            mockk(relaxed = true), mockk(relaxed = true), online))
        val venta = Transaction("payment", customerId = "ana", customerName = "Ana López")
        saldo.abrir(venta)
        llega.complete(Unit)
        withTimeout(5_000) { while (saldo.cliente.value?.phone == null) yield() }
        assertEquals("Saldo a favor para: Ana López · +525511112222",
            com.avoqado.pos.transactions.presentation.exchange.ExchangeSettlement.storeCreditCustomerLabel(saldo.cliente.value))
        // La cajera escoge a Beatriz antes de que conteste: se queda Beatriz.
        llega = CompletableDeferred()
        saldo.abrir(venta)
        saldo.escoger(com.avoqado.pos.customers.data.model.Customer("beatriz", firstName = "Beatriz", phone = "+525533334444"))
        llega.complete(Unit)
        repeat(20) { yield() }
        assertEquals("beatriz", saldo.cliente.value?.id)
    }

    // hz:e255fb63:D1
    @Test fun `P1 en el Reembolso el teléfono recién guardado que vuelve oculto no se vuelve a pedir, salvo que el servidor lo pida`() = runBlocking {
        val lucia = com.avoqado.pos.customers.data.model.Customer("lucia", firstName = "Lucía")
        val customers = mockk<com.avoqado.pos.customers.data.CustomersRepository>()
        coEvery { customers.updateCustomer(lucia, any()) } returns Result.success(
            lucia.copy(contactoOculto = com.avoqado.pos.customers.data.model.ContactoOculto(telefono = true)))
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val saldo = apagarAlFinal(com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel(customers,
            mockk(relaxed = true), mockk(relaxed = true), online))
        saldo.abrir(Transaction("payment"))
        saldo.escoger(lucia)
        assertTrue(saldo.cliente.value!!.leFaltaTelefono)
        saldo.guardarTelefono("5511112222")
        withTimeout(5_000) { while (saldo.guardando.value) yield() }
        assertFalse(saldo.cliente.value!!.leFaltaTelefono)
        saldo.pedirTelefono()
        assertTrue(saldo.cliente.value!!.leFaltaTelefono)
    }

    @Test fun `una respuesta tardía de guardar el teléfono no cambia a la destinataria de la hoja reabierta`() = runBlocking {
        val respuesta = CompletableDeferred<Unit>()
        val customers = mockk<com.avoqado.pos.customers.data.CustomersRepository>()
        coEvery { customers.updateCustomer(any(), any()) } coAnswers {
            respuesta.await()
            Result.success(com.avoqado.pos.customers.data.model.Customer("ana", firstName = "Ana", phone = "+525511112222"))
        }
        val online = mockk<ConnectivityMonitor>(relaxed = true) { every { isOnline() } returns true }
        val saldo = apagarAlFinal(com.avoqado.pos.transactions.presentation.SaldoAFavorDelReembolsoViewModel(customers,
            mockk(relaxed = true), mockk(relaxed = true), online))
        saldo.abrir(Transaction("venta-ana", customerId = "ana", customerName = "Ana"))
        saldo.pedirTelefono()
        saldo.guardarTelefono("5511112222")
        assertTrue(saldo.guardando.value)
        // Se cierra la hoja con el guardado en vuelo y se abre el reembolso de Beatriz.
        saldo.abrir(Transaction("venta-beatriz", customerId = "beatriz", customerName = "Beatriz"))
        respuesta.complete(Unit)
        withTimeout(5_000) { while (saldo.cliente.value?.id != "beatriz" || saldo.guardando.value) yield() }
        assertEquals("beatriz", saldo.cliente.value?.id)
        assertNull(saldo.mensaje.value)
        assertFalse(saldo.guardando.value)
    }

    // MARK: - La reimpresión

    @Test fun `la reimpresión dice Devuelto con - Saldo a favor de la destinataria, con los datos recién bajados`() {
        val json = Json { ignoreUnknownKeys = true }
        val tx = json.decodeFromString(TransactionDetailResponse.serializer(),
            """{"success":true,"transaction":{"id":"refund","method":"OTHER","amount":-500.0,"tipAmount":0,"customerName":"Mamá",""" +
                """"ticketTotals":{"kind":"DEVOLUCION","desglosado":true,"subtotal":500,"serviceCharge":0,"addedTax":0,"tip":0,"total":500},""" +
                """"storeCredit":{"customerName":"Lucía","amountCents":50000}}}""").transaction!!
        val r = tx.toReceiptData(venueName = "IQ", reprintedAt = Date(0))
        val lineas = ReceiptLayoutInterpreter.interpret(listOf(ReceiptBlock.Payment()),
            ReceiptInputMapper.map(r, info = null, hasLogo = false, timezone = "America/Mexico_City", appVersion = null),
            PaperWidth.MM80.charsPerLine).filterIsInstance<LogicalLine.Text>().map { it.text }
        val renglon = lineas.single { it.startsWith("Devuelto con:") }
        assertTrue(renglon, renglon.endsWith("Saldo a favor (Lucía)"))
        assertFalse(lineas.any { it.contains("Mamá") || it.startsWith("Pago:") })
        // Una devolución de siempre sigue diciendo «Pago:».
        val deSiempre = Transaction("r2", method = "CASH", amount = -10.0).toReceiptData(venueName = "IQ", reprintedAt = Date(0))
        assertNull(deSiempre.paymentRowLabel)
    }
}

internal const val ECO = "X-Correlation-ID"
internal const val SIN_ECO = "X-Prueba-Sin-Eco"

/**
 * Como NUESTRO SERVIDOR (`requestLogger`): cada respuesta devuelve el `X-Correlation-ID` de su petición. [sinEco] es un proxy, un
 * portal o un servidor anterior al 9-ago-2026; [conEcoAjeno], el eco de otra petición (Codex apps r2). Lo usan el Reembolso y el Cambio.
 */
internal class ComoElServidor : QueueDispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse {
        val r = super.dispatch(request)
        if (r.headers[SIN_ECO] != null) return r.removeHeader(SIN_ECO)
        if (r.headers[ECO] == null) request.getHeader(ECO)?.let { r.setHeader(ECO, it) }
        return r
    }
}
internal fun sinEco(r: MockResponse) = r.setHeader(SIN_ECO, "1")
internal fun conEcoAjeno(r: MockResponse) = r.setHeader(ECO, "id-de-otra-peticion")

/** Un CustomersViewModel real con el alta de [id] detenida hasta [llega] (o rechazada con [falla]): la tienda con la red lenta. */
internal fun clientesConAltaEnVuelo(llega: CompletableDeferred<Unit>, id: String, nombre: String, falla: String? = null):
    com.avoqado.pos.customers.presentation.CustomersViewModel {
    val repo = mockk<com.avoqado.pos.customers.data.CustomersRepository>(relaxed = true)
    every { repo.clientesGuardados() } returns emptyList()
    coEvery { repo.createCustomer(any()) } coAnswers {
        llega.await()
        if (falla != null) Result.failure(Exception(falla))
        else Result.success(com.avoqado.pos.customers.data.model.Customer(id, firstName = nombre, phone = "+525511112222"))
    }
    return com.avoqado.pos.customers.presentation.CustomersViewModel(repo, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
}
