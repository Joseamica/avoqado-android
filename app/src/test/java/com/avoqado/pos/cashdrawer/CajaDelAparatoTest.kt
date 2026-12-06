package com.avoqado.pos.cashdrawer

import androidx.lifecycle.LifecycleOwner
import com.avoqado.pos.cashdrawer.data.CAJA_NINGUNA
import com.avoqado.pos.cashdrawer.data.CAJA_PRINCIPAL
import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.cashdrawer.data.CajaDelAparatoStore
import com.avoqado.pos.cashdrawer.data.SesionAbierta
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.customerdisplay.CoordinatorClock
import com.avoqado.pos.customerdisplay.DesignReport
import com.avoqado.pos.customerdisplay.DeviceCapabilityRemote
import com.avoqado.pos.customerdisplay.DeviceCapabilitySyncCoordinator
import com.avoqado.pos.customerdisplay.DeviceSession
import com.avoqado.pos.customerdisplay.DeviceSessionProvider
import com.avoqado.pos.customerdisplay.DisplayCapabilitySnapshot
import com.avoqado.pos.customerdisplay.DisplayModeRemoteOutcome
import com.avoqado.pos.customerdisplay.DisplayModeRemoteRepository
import com.avoqado.pos.customerdisplay.DisplayModeRequestBinding
import com.avoqado.pos.customerdisplay.DisplayModeRequestProcessor
import com.avoqado.pos.customerdisplay.PollFingerprints
import com.avoqado.pos.customerdisplay.PollJitter
import com.avoqado.pos.customerdisplay.PollSignals
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Task 15 · varias cajas (hz:de3ca3e4:D1): el aparato conoce su caja (ajustes + sondeo), la guarda en el aparato y la manda en cada
 * cobro como `cajaDelCobro`. La principal viaja EXPLÍCITA (`PRINCIPAL`), nunca `""`; sin caja conocida (SERVIDOR viejo) el campo no va.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CajaDelAparatoTest {

    private val barra = CajaDelAparato(id = "caja-barra", nombre = "Barra", abierta = SesionAbierta("ses-B", "Cajera", "2026-12-05T10:00:00Z"))

    /** Un disco en memoria que sobrevive al «reinicio» (otra instancia del almacén). */
    private class Disco { val datos = mutableMapOf<String, String>() }
    private fun almacen(disco: Disco) = CajaDelAparatoStore(leer = { disco.datos[it] }, escribir = { k, v -> disco.datos[k] = v })

    // MARK: - El almacén

    @Test
    fun `la caja sobrevive a reiniciar la app sin red`() = runBlocking {
        val disco = Disco()
        almacen(disco).delSondeo("v1", barra)

        val trasReiniciar = almacen(disco)
        assertEquals(barra, trasReiniciar.de("v1"))
        assertEquals(barra, trasReiniciar.cajaDelAparato.value)
        assertNull("otra sucursal no hereda la caja", trasReiniciar.de("v2"))
    }

    @Test
    fun `los ajustes conservan la gaveta si es la misma caja y la sueltan si cambia`() = runBlocking {
        val store = almacen(Disco())
        store.delSondeo("v1", barra)
        store.deAjustes("v1", "caja-barra", "Barra", ninguna = false)
        assertEquals(barra.abierta, store.de("v1")?.abierta)
        store.deAjustes("v1", null, "Caja principal", ninguna = false)
        assertEquals(CajaDelAparato(id = null, nombre = "Caja principal"), store.de("v1"))
    }

    // MARK: - Ronda 0 de la Task 16 (arreglos de la revisión de la Task 15)

    /** I1: el sondeo repite la caja en cada vuelta (~15–20 s); el disco sólo se escribe cuando cambia. */
    @Test
    fun `I1 dos sondeos iguales escriben el disco una sola vez`() = runBlocking {
        val escrituras = mutableListOf<String>()
        // vc-r3-final #3: la marca «confirmada» va en su propia llave; aquí se cuentan las escrituras de la caja.
        val store = CajaDelAparatoStore(leer = { null }, escribir = { k, _ -> if (k == "caja_del_aparato_v1") escrituras += k })
        store.delSondeo("v1", barra)
        store.delSondeo("v1", barra)
        assertEquals(1, escrituras.size)
        store.delSondeo("v1", barra.copy(abierta = null))
        assertEquals("la gaveta cerrada sí es un cambio", 2, escrituras.size)
        assertEquals("cada vuelta cuenta como respuesta aunque no cambie", 3L, store.generacion("v1"))
    }

    /** I2: sale /settings, llega el sondeo «Barra», llega la respuesta vieja de /settings «principal» → queda Barra. */
    @Test
    fun `I2 una respuesta vieja de los ajustes no pisa la caja que dijo el sondeo mientras viajaba`() = runBlocking {
        val store = almacen(Disco())
        val alPedir = store.generacion("v1")
        store.delSondeo("v1", barra)
        store.deAjustes("v1", null, "Caja principal", ninguna = false, generacionAlPedir = alPedir)
        assertEquals(barra, store.de("v1"))
        // Una petición que salió DESPUÉS de esa respuesta sí se aplica.
        store.deAjustes("v1", null, "Caja principal", ninguna = false, generacionAlPedir = store.generacion("v1"))
        assertEquals(CajaDelAparato(id = null, nombre = "Caja principal"), store.de("v1"))
    }

    /** M6: la caja de OTRA sucursal se guarda, pero no se publica como «la caja del aparato». */
    @Test
    fun `M6 el StateFlow sólo publica la caja de la sucursal de la sesion`() = runBlocking {
        val disco = Disco()
        val store = CajaDelAparatoStore(leer = { disco.datos[it] }, escribir = { k, v -> disco.datos[k] = v }, sucursalActual = { "v1" })
        store.delSondeo("v1", barra)
        store.delSondeo("v2", CajaDelAparato(id = null, nombre = "Caja principal"))
        assertEquals(barra, store.cajaDelAparato.value)
        assertEquals("la de la otra sucursal sí queda guardada", "Caja principal", store.de("v2")?.nombre)
        assertEquals(barra, store.cajaDelAparato.value)
    }

    @Test
    fun `lo guardado con campos de una version futura se sigue leyendo`() {
        val disco = Disco().apply { datos["caja_del_aparato_v1"] = """{"id":"caja-barra","nombre":"Barra","ninguna":false,"nuevo":1}""" }
        assertEquals("caja-barra", almacen(disco).de("v1")?.id)
    }

    @Test
    fun `como viaja en el cobro - la principal explicita, nunca vacia`() {
        assertEquals(CAJA_PRINCIPAL, CajaDelAparato(id = null, nombre = "Caja principal").paraElCobro)
        assertEquals(CAJA_PRINCIPAL, CajaDelAparato(id = "", nombre = "Caja principal").paraElCobro)
        assertEquals(CAJA_NINGUNA, CajaDelAparato(id = "caja-barra", nombre = "x", ninguna = true).paraElCobro)
        assertEquals("caja-barra", barra.paraElCobro)
    }

    // MARK: - El sondeo: sólo la huella nueva cambia la caja, y no llama a nada más

    /**
     * Un MESERO sin `payments:read`: el SERVIDOR le contesta 403 a todo lo que no es el sondeo. Diez cambios de huella actualizan la
     * caja y no provocan NINGUNA llamada a `/current`, `/history` ni a ningún otro lado (0 respuestas 403).
     */
    @Test
    fun `diez huellas nuevas leen la caja del sondeo con cero llamadas fuera del sondeo`() = runBlocking {
        val otras = CopyOnWriteArrayList<String>()
        var vuelta = 0
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (!path.contains("/display-mode-request")) { otras += path; return MockResponse().setResponseCode(403) }
                val n = vuelta++
                val huella = "%032x".format(n + 1)
                return MockResponse().setBody(
                    """{"data":{"terminalId":"t1","request":null,"fingerprints":{"cajaDelAparato":"$huella"},""" +
                        """"cajaDelAparato":{"id":"caja-$n","nombre":"Caja $n","ninguna":false,"abierta":null}}}""",
                )
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val base = server.url("/api/v1").newBuilder().host("127.0.0.1").build().toString().removeSuffix("/")
            val repo = DisplayModeRemoteRepository(OkHttpClient()) { base }
            val leidas = (0 until 10).map { (repo.fetchDisplayModeRequest("v1") as DisplayModeRemoteOutcome.NoRequest).signals.cajaDelAparato?.id }
            assertEquals((0 until 10).map { "caja-$it" }, leidas)
            assertEquals("ninguna llamada fuera del sondeo (ni /current ni /history): $otras", emptyList<String>(), otras)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `sin huella valida la caja del sondeo no se toca`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"data":{"terminalId":"t1","request":null,"fingerprints":{},"cajaDelAparato":{"id":"x","nombre":"X"}}}"""))
        server.enqueue(MockResponse().setBody("""{"data":{"terminalId":"t1","request":null,"fingerprints":{"cajaDelAparato":"abc"},"cajaDelAparato":{"id":"x","nombre":"X"}}}"""))
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val base = server.url("/api/v1").newBuilder().host("127.0.0.1").build().toString().removeSuffix("/")
            val repo = DisplayModeRemoteRepository(OkHttpClient()) { base }
            repeat(2) {
                val senales = (repo.fetchDisplayModeRequest("v1") as DisplayModeRemoteOutcome.NoRequest).signals
                assertNull(senales.cajaDelAparato)
            }
        } finally {
            server.shutdown()
        }
    }

    /** El coordinador del sondeo guarda la caja nueva en el almacén; no tiene otra puerta al SERVIDOR que el sondeo y el reporte. */
    @Test
    fun `el coordinador del sondeo guarda cada caja nueva`() = runTest {
        val store = almacen(Disco())
        val cajas = (0 until 10).map { CajaDelAparato(id = "caja-$it", nombre = "Caja $it") }
        val remoto = object : DeviceCapabilityRemote {
            var sondeos = 0
            var reportes = 0
            override suspend fun reportCapabilities(venueId: String, snapshot: DisplayCapabilitySnapshot, design: DesignReport?) =
                DisplayModeRemoteOutcome.Success(Unit).also { reportes++ }
            override suspend fun fetchDisplayModeRequest(venueId: String): DisplayModeRemoteOutcome<DisplayModeRequestBinding> {
                val caja = cajas[minOf(sondeos++, cajas.lastIndex)]
                return DisplayModeRemoteOutcome.NoRequest("t1", PollSignals(PollFingerprints(cajaDelAparato = "%032x".format(sondeos)), cajaDelAparato = caja))
            }
        }
        val coordinador = DeviceCapabilitySyncCoordinator(
            remote = remoto,
            processor = object : DisplayModeRequestProcessor() {
                override suspend fun process(venueId: String, outcome: DisplayModeRemoteOutcome<DisplayModeRequestBinding>) = Unit
            },
            snapshots = MutableStateFlow(DisplayCapabilitySnapshot(false, false)),
            sessionProvider = DeviceSessionProvider { DeviceSession("v1") },
            connected = MutableStateFlow(true),
            serverReachable = MutableStateFlow(true),
            scope = backgroundScope,
            clock = CoordinatorClock { testScheduler.currentTime },
            jitter = PollJitter { base, _ -> base },
            cajaDelAparatoStore = store,
        )
        coordinador.onStart(mockk<LifecycleOwner>(relaxed = true))
        runCurrent()
        repeat(9) { advanceTimeBy(15_000L); runCurrent() }

        assertTrue("sondeó al menos diez veces: ${remoto.sondeos}", remoto.sondeos >= 10)
        assertEquals("caja-9", store.de("v1")?.id)
        assertEquals("caja-9", store.cajaDelAparato.value?.id)
    }

    // MARK: - El cuerpo del cobro

    @Test
    fun `la cola manda la caja guardada en la fila y una fila vieja sale sin el campo`() {
        val fila = PendingPaymentEntity(
            id = "k1", venueId = "v1", staffId = "s1", amountCents = 3992, tipCents = 0, method = "CASH", paymentType = "FAST",
            cajaDelCobro = "caja-barra",
        )
        val con = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(fila, "v1", esCobroDeOrden = false)).jsonObject
        assertEquals("caja-barra", con["cajaDelCobro"]!!.jsonPrimitive.content)
        val vieja = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(fila.copy(cajaDelCobro = null), "v1", false)).jsonObject
        assertFalse(vieja.containsKey("cajaDelCobro"))
        val vacia = Json.parseToJsonElement(PaymentSyncService.buildReplayBody(fila.copy(cajaDelCobro = ""), "v1", false)).jsonObject
        assertFalse("nunca \"\"", vacia.containsKey("cajaDelCobro"))
    }

    @Test
    fun `fast lleva la caja y sin ella el cuerpo queda como hoy`() {
        val hoy = OrderRepository.buildFastPaymentPayload("v1", 3992, 0, "FULLPAYMENT", "s1", "k1")
        assertEquals(hoy, OrderRepository.buildFastPaymentPayload("v1", 3992, 0, "FULLPAYMENT", "s1", "k1", cajaDelCobro = null))
        val con = Json.parseToJsonElement(OrderRepository.buildFastPaymentPayload("v1", 3992, 0, "FULLPAYMENT", "s1", "k1", cajaDelCobro = "PRINCIPAL")).jsonObject
        assertEquals("PRINCIPAL", con["cajaDelCobro"]!!.jsonPrimitive.content)
        assertEquals("", OrderRepository.campoDeLaCaja(""))
    }

    @Test
    fun `el pago de una cuenta en linea lleva la caja`() = runBlocking {
        val cuerpos = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            cuerpos += chain.request().body?.let { b -> okio.Buffer().also { b.writeTo(it) }.readUtf8() }.orEmpty()
            throw IOException("sin red")
        }.build()
        val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } returns "v1" }
        OrderRepository(storage, client).recordCashPayment("order-A", 4000, "s1", capturedVenueId = "v1", cajaDelCobro = "caja-barra")
        assertTrue(cuerpos.isNotEmpty())
        assertEquals("caja-barra", Json.parseToJsonElement(cuerpos.first()).jsonObject["cajaDelCobro"]!!.jsonPrimitive.content)
    }
}
