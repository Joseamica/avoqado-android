package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.LA_ORDEN_CAMBIO
import com.avoqado.pos.inventory.data.LA_ORDEN_CAMBIO_SIN_RECARGA
import com.avoqado.pos.inventory.data.NO_SE_GUARDO_LA_RECEPCION
import com.avoqado.pos.inventory.data.RECEPCION_DE_OTRA_SUCURSAL
import com.avoqado.pos.inventory.data.RECEPCION_YA_SE_ESTA_MANDANDO
import com.avoqado.pos.inventory.data.ReceiveItemRequest
import com.avoqado.pos.inventory.data.RecepcionEnDuda
import com.avoqado.pos.inventory.data.RecepcionYaResuelta
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import com.avoqado.pos.inventory.data.local.PurchaseOrderEntity
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:a66e7173:D1, familia 2a v11 — «Confirmar recepcion» lleva un número de envío.
 *
 * Si la respuesta se pierde, el reintento (o la corrección) va con el MISMO número y el SERVIDOR contesta «ya entró» en vez
 * de sumar otra vez. El envío pendiente vive en el repositorio (uno por app) y sólo se borra con una respuesta definitiva.
 */
class InventoryRepositoryRecepcionTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository
    private val purchaseOrderDao = mockk<PurchaseOrderDao>(relaxed = true)
    private val secure = mockk<SecureStorage>(relaxed = true)
    private lateinit var client: OkHttpClient

    // El disco del aparato (hz:b269897f:D1, Codex r4 #1): lo que se guardó de las recepciones pendientes.
    private var enDisco: String? = null

    // hz:b269897f:D1: cada renglón lleva los «Ya recibidos» que vio ALMACÉN al capturar.
    private val dos = listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 2, quantityReceivedBefore = 0))
    private val tres = listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 3, quantityReceivedBefore = 1))

    @Before
    fun setUp() {
        // 127.0.0.1 literal: en GitHub «localhost» tiene dos direcciones y, tras una respuesta cortada, OkHttp prueba la otra.
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        System.setProperty("avoqado.test.baseUrl", "http://127.0.0.1:${server.port}/api/v1")
        every { secure.venueId } returns "venue-1"
        every { secure.recepcionesPendientesJson() } answers { enDisco }
        every { secure.guardarRecepcionesPendientesJson(any()) } answers { enDisco = firstArg() }
        client = OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(1, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        repo = nuevoRepo()
    }

    /** Otro repositorio con el mismo disco: la app que se vuelve a abrir. */
    private fun nuevoRepo() = InventoryRepository(secure, client, purchaseOrderDao, mockk(relaxed = true))

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    private fun recepcion() = server.takeRequest(2, TimeUnit.SECONDS)!!.also {
        assertTrue(it.path!!.endsWith("/purchase-orders/po-1/receive"))
    }

    /** Tras un 200 el repositorio vuelve a pedir la lista de órdenes: se le contesta lo que sea. */
    private fun listaDeOrdenes() = server.enqueue(MockResponse().setResponseCode(500))

    private fun error(code: Int, cuerpo: String) = MockResponse().setResponseCode(code).setBody(cuerpo)

    @Test
    fun `P1 el reintento tras una respuesta perdida va con el mismo numero`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val primera = repo.receivePurchaseOrder("po-1", dos)

        assertTrue(primera.exceptionOrNull() is RecepcionEnDuda)
        assertEquals(
            "No se pudo confirmar. Vuelve a tocar «Confirmar recepcion»: si ya entró, no se suma dos veces.",
            primera.exceptionOrNull()!!.message,
        )
        val llave = recepcion().getHeader("Idempotency-Key")
        assertNotNull(llave)
        assertTrue(repo.recepcionPendiente("po-1")!!.enDuda)

        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"recepcionYaRegistrada":true}}"""))
        listaDeOrdenes()
        assertTrue(repo.receivePurchaseOrder("po-1", dos).isSuccess)

        assertEquals(llave, recepcion().getHeader("Idempotency-Key"))
        assertNull(repo.recepcionPendiente("po-1"))
    }

    @Test
    fun `sin duda un rechazo del servidor se porta como hoy y suelta el numero`() = runBlocking {
        server.enqueue(error(400, """{"message":"No se puede recibir 2 KILOGRAM de \"Harina\": excede la cantidad ordenada"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)

        assertTrue(r.exceptionOrNull()!!.message!!.startsWith("No se puede recibir 2"))
        val llave = recepcion().getHeader("Idempotency-Key")
        assertNull(repo.recepcionPendiente("po-1"))

        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        listaDeOrdenes()
        repo.receivePurchaseOrder("po-1", dos)
        assertNotEquals(llave, recepcion().getHeader("Idempotency-Key"))
    }

    @Test
    // Codex r9 #2: el permiso se revisa antes de la constancia, así que un 403 con la duda abierta no prueba que la copia anterior no
    // entró: el envío se queda con su «Confirmar» y el motivo. Sin duda previa, el 403 sí lo suelta (era la única copia).
    fun `D1 r9 2 con la duda abierta un 403 conserva el numero y sin duda lo suelta`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        val llave = recepcion().getHeader("Idempotency-Key")

        server.enqueue(error(403, """{"error":"Forbidden","message":"Permiso requerido"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)
        assertEquals(llave, recepcion().getHeader("Idempotency-Key"))
        assertEquals("Permiso requerido", r.exceptionOrNull()!!.message)
        assertEquals(llave, repo.recepcionPendiente("po-1")!!.llave)

        val otra = nuevoRepo()
        // Al abrir la app vuelve en duda; ahora con un envío nuevo de otra orden, sin duda, el 403 lo suelta.
        server.enqueue(error(403, """{"error":"Forbidden","message":"Permiso requerido"}"""))
        otra.receivePurchaseOrder("po-2", dos)
        assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.endsWith("/purchase-orders/po-2/receive"))
        assertNull(otra.recepcionPendiente("po-2"))
        assertEquals(llave, otra.recepcionPendiente("po-1")!!.llave)
    }

    @Test
    fun `una respuesta sin el cuerpo del servidor pone en duda`() = runBlocking {
        server.enqueue(error(403, "<html>Cloudflare</html>"))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionEnDuda)
        assertTrue(repo.recepcionPendiente("po-1")!!.enDuda)
    }

    @Test
    fun `P1 el 409 RECEIVE_KEY_REUSED suelta el numero aunque haya duda y ensena el texto del servidor`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        server.enqueue(
            error(409, """{"message":"Ese envío ya había entrado con otras cantidades. Revisa «Ya recibidos».","code":"RECEIVE_KEY_REUSED"}"""),
        )
        // La lista se recarga bien: el aviso es el del SERVIDOR tal cual (si fallara, agrega «No se pudo cargar cómo quedó…», r7 #5).
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(2)}]}"""))
        val r = repo.receivePurchaseOrder("po-1", tres)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionYaResuelta)
        assertEquals("Ese envío ya había entrado con otras cantidades. Revisa «Ya recibidos».", r.exceptionOrNull()!!.message)
        assertNull(repo.recepcionPendiente("po-1"))
    }

    @Test
    fun `D1 el cuerpo lleva lo que vio y sin el dato no lo manda`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        listaDeOrdenes()
        repo.receivePurchaseOrder("po-1", dos)
        assertEquals(
            """{"items":[{"purchaseOrderItemId":"item-1","receivedQuantity":2,"quantityReceivedBefore":0}]}""",
            recepcion().body.readUtf8(),
        )
        server.takeRequest(2, TimeUnit.SECONDS) // la recarga de la lista

        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        listaDeOrdenes()
        repo.receivePurchaseOrder("po-1", listOf(ReceiveItemRequest(purchaseOrderItemId = "item-1", receivedQuantity = 2)))
        assertEquals("""{"items":[{"purchaseOrderItemId":"item-1","receivedQuantity":2}]}""", recepcion().body.readUtf8())
    }

    @Test
    fun `D1 el 409 RECEIVE_ORDER_CHANGED suelta el numero, recarga la lista y dice que se borro la captura`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        server.enqueue(error(409, """{"message":"La orden cambió. Vuelve a abrirla.","code":"RECEIVE_ORDER_CHANGED"}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(4)}]}"""))
        val r = repo.receivePurchaseOrder("po-1", tres)
        // Lo que viajó es el envío en duda, con lo que vio.
        assertTrue(recepcion().body.readUtf8().contains(""""quantityReceivedBefore":0"""))

        assertTrue(r.exceptionOrNull() is RecepcionYaResuelta)
        assertEquals(LA_ORDEN_CAMBIO, r.exceptionOrNull()!!.message)
        assertNull(repo.recepcionPendiente("po-1"))
        assertNull(enDisco)
        // La lista quedó al día: al volver a abrir la orden la hoja propone lo que falta sobre los 4 ya recibidos.
        assertEquals(4, repo.purchaseOrders.value.single().items.single().receivedQuantity)
    }

    @Test
    fun `D1 r4 1 la recepcion se guarda en el aparato antes del POST y al abrir la app vuelve en duda con su numero`() = runBlocking {
        var enDiscoAlLlegar: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                enDiscoAlLlegar = enDisco
                return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }
        assertTrue(repo.receivePurchaseOrder("po-1", dos).exceptionOrNull() is RecepcionEnDuda)
        val llave = recepcion().getHeader("Idempotency-Key")!!
        assertTrue(enDiscoAlLlegar!!.contains(llave))

        // La app muere y se vuelve a abrir: la orden enseña «Confirmar» con lo mismo y el mismo número.
        val otra = nuevoRepo()
        val vuelta = otra.recepcionPendiente("po-1")!!
        assertEquals(llave, vuelta.llave)
        assertEquals(dos, vuelta.items)
        assertTrue(vuelta.enDuda)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path!!.endsWith("/receive")) {
                    MockResponse().setBody("""{"success":true,"data":{"recepcionYaRegistrada":true}}""")
                } else {
                    MockResponse().setResponseCode(503)
                }
        }
        assertTrue(otra.receivePurchaseOrder("po-1", tres).isSuccess)
        val repetida = recepcion()
        assertEquals(llave, repetida.getHeader("Idempotency-Key"))
        assertTrue(repetida.body.readUtf8().contains(""""receivedQuantity":2"""))
        assertNull(otra.recepcionPendiente("po-1"))
        assertNull(enDisco)
    }

    @Test
    fun `D1 r4 1 si el aparato no guarda la recepcion no se manda`() = runBlocking {
        every { secure.guardarRecepcionesPendientesJson(any()) } throws SecureStorage.NoSeGuardoEnDisco("recepcionesPendientes")

        val r = repo.receivePurchaseOrder("po-1", dos)

        assertEquals(NO_SE_GUARDO_LA_RECEPCION, r.exceptionOrNull()!!.message)
        assertEquals(0, server.requestCount)
        assertNull(repo.recepcionPendiente("po-1"))
    }

    // Codex r7 #3: con una vigencia de un día, al día siguiente volvía «Recibir mercancía» y recapturar lo mismo sumaba otra vez. Ya no
    // vence: también la que guardó la versión anterior (con su fecha, que ya no se lee) vuelve en duda.
    @Test
    fun `D1 r7 3 una recepcion guardada hace dias sigue en duda al abrir la app`() {
        val hace3Dias = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
        enDisco = """[{"poId":"po-1","llave":"k-1","items":[{"purchaseOrderItemId":"item-1","receivedQuantity":2,"quantityReceivedBefore":0}],"guardadaEnMillis":$hace3Dias}]"""

        val abierta = nuevoRepo().recepcionPendiente("po-1")!!

        assertEquals("k-1", abierta.llave)
        assertEquals(dos, abierta.items)
        assertTrue(abierta.enDuda)
    }

    // Codex r7 #4: si cancelan la pantalla mientras el aparato guarda el envío, ya no queda un pendiente sin «Confirmar» ni «Recibir».
    @Test
    fun `D1 r7 4 cancelar mientras se guarda deja el envio en duda sin mandarlo`() = runBlocking {
        every { secure.guardarRecepcionesPendientesJson(any()) } answers {
            Thread.sleep(400)
            enDisco = firstArg()
        }
        val envio = async { repo.receivePurchaseOrder("po-1", dos) }
        delay(100)
        envio.cancel()
        envio.join()

        assertEquals(0, server.requestCount)
        assertTrue(repo.recepcionPendiente("po-1")!!.enDuda)
        assertNotNull(enDisco)
    }

    @Test
    fun `D1 r4 1 un disco ilegible no tumba la app`() {
        enDisco = "{no es json"
        assertTrue(nuevoRepo().recepcionesPendientes.value.isEmpty())
    }

    @Test
    fun `P1 un 200 que no es del servidor no da por recibido y conserva el numero`() = runBlocking {
        server.enqueue(MockResponse().setBody("<html>Mantenimiento</html>"))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionEnDuda)
        assertTrue(repo.recepcionPendiente("po-1")!!.enDuda)
    }

    @Test
    fun `un 200 con success false no da por recibido`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":false,"message":"Mantenimiento"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionEnDuda)
    }

    @Test
    // Codex r8 #3: con la duda abierta, un rechazo que se repite siempre (0.0004 t que queda en cero) dejaba la orden sin «Recibir
    // mercancía» para siempre. Ahora todo rechazo del SERVIDOR suelta el número y recarga la lista; la captura nueva lleva lo que vio.
    fun `D1 r8 3 con la duda abierta un rechazo del servidor suelta el numero y recarga la lista`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        val llave = recepcion().getHeader("Idempotency-Key")

        server.enqueue(error(400, """{"message":"0.0004 TON de \"Harina\" es menos de lo que el inventario registra en KILOGRAM (3 decimales)."}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(0)}]}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)

        assertEquals(llave, recepcion().getHeader("Idempotency-Key"))
        assertTrue(r.exceptionOrNull()!!.message!!.startsWith("0.0004 TON"))
        assertNull(repo.recepcionPendiente("po-1"))
        assertNull(enDisco)
        assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.endsWith("/purchase-orders"))
    }

    // Codex r10 #1: con la recepción de ALMACÉN A en duda, ALMACÉN B entra en la misma tablet. Si B pudiera capturar lo suyo, las mismas
    // cajas que ya entraron sumaban otra vez. B ve el envío de A con su nombre y confirmarlo repite el mismo cuerpo con el mismo número.
    @Test
    fun `D1 r10 1 la recepcion en duda la ve quien entre en la tablet y confirmarla repite el envio`() = runBlocking {
        every { secure.userId } returns "almacen-a"
        every { secure.userFirstName } returns "Ana"
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        val deA = recepcion()

        every { secure.userId } returns "almacen-b"
        every { secure.userFirstName } returns "Beto"
        val otra = nuevoRepo()
        val pendiente = otra.recepcionPendiente("po-1")!!
        assertEquals(deA.getHeader("Idempotency-Key"), pendiente.llave)
        assertEquals("Ana", pendiente.quienNombre)
        assertTrue(pendiente.enDuda)

        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"recepcionYaRegistrada":true}}"""))
        listaDeOrdenes()
        assertTrue(otra.receivePurchaseOrder("po-1", tres).isSuccess)
        val deB = recepcion()
        assertEquals(deA.getHeader("Idempotency-Key"), deB.getHeader("Idempotency-Key"))
        assertEquals(deA.body.readUtf8(), deB.body.readUtf8())
        assertNull(otra.recepcionPendiente("po-1"))
    }

    @Test
    fun `P1 con un envio guardado se repite su cuerpo aunque llegue otro`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        val primera = recepcion()

        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"recepcionYaRegistrada":true}}"""))
        listaDeOrdenes()
        repo.receivePurchaseOrder("po-1", tres)
        val segunda = recepcion()

        assertEquals(primera.getHeader("Idempotency-Key"), segunda.getHeader("Idempotency-Key"))
        val cuerpo = primera.body.readUtf8()
        assertEquals(cuerpo, segunda.body.readUtf8())
        // El envío en duda repite también lo que vio (hz:b269897f:D1).
        assertTrue(cuerpo.contains(""""quantityReceivedBefore":0"""))
    }

    @Test
    fun `P1 un 200 sin success true queda en duda`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"message":"Mantenimiento"}"""))
        val r = repo.receivePurchaseOrder("po-1", dos)
        recepcion()

        assertTrue(r.exceptionOrNull() is RecepcionEnDuda)
        assertTrue(repo.recepcionPendiente("po-1")!!.enDuda)
    }

    private fun orden(recibido: Int) =
        """{"id":"po-1","venueId":"venue-1","supplierName":"Proveedor","status":"${if (recibido > 0) "PARTIAL" else "SENT"}",""" +
            """"createdAt":"2026-12-04","createdByName":"","items":[{"id":"item-1","quantityOrdered":10,"quantityReceived":$recibido}]}"""

    @Test
    fun `P1 la orden del acuse queda en la lista aunque la recarga falle`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(0)}]}"""))
        repo.fetchPurchaseOrders()
        server.takeRequest(2, TimeUnit.SECONDS)

        server.enqueue(MockResponse().setBody("""{"success":true,"data":${orden(2)}}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(repo.receivePurchaseOrder("po-1", dos).isSuccess)
        recepcion()

        assertEquals(2, repo.purchaseOrders.value.single().items.single().receivedQuantity)
    }

    private val ordenCambio = """{"message":"La orden cambió. Vuelve a abrirla.","code":"RECEIVE_ORDER_CHANGED"}"""

    // Codex r6 #5: con la lectura única de la copia del aparato, una orden recién creada (guardada en Room) no aparecía si la lista
    // del SERVIDOR contestaba un error HTTP: sólo la falla de red leía la copia. Ahora las dos la leen.
    @Test
    fun `D1 r6 5 si la lista contesta un error HTTP se ensena la copia del aparato`() = runBlocking {
        every { purchaseOrderDao.getByVenue(any()) } returns flowOf(
            listOf(PurchaseOrderEntity(id = "po-nueva", venueId = "venue-1", supplierName = "Proveedor", status = "DRAFT", createdAt = "2026-12-07", createdByName = "")),
        )
        server.enqueue(MockResponse().setResponseCode(503))

        assertTrue(repo.fetchPurchaseOrders().isFailure)

        assertEquals("po-nueva", repo.purchaseOrders.value.single().id)
    }

    @Test
    fun `D1 sin red la recarga tras el 409 no se queda colgada en la copia del aparato`() = runBlocking {
        // Room nunca termina su Flow: leerlo con collect dejaba «Enviando...» (y luego el botón) girando para siempre.
        every { purchaseOrderDao.getByVenue(any()) } returns flow<List<PurchaseOrderEntity>> {
            emit(emptyList())
            awaitCancellation()
        }
        server.enqueue(error(409, ordenCambio))
        // Corta la lectura de la lista ya enviada (en la conexión reusada, DISCONNECT_AT_START contestaría un 200 vacío).
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))

        val inicio = System.nanoTime()
        val r = withTimeoutOrNull(5_000) { repo.receivePurchaseOrder("po-1", dos) }
        assertTrue("tardó ${(System.nanoTime() - inicio) / 1_000_000} ms", System.nanoTime() - inicio < 2_000_000_000L)
        assertTrue(r!!.exceptionOrNull() is RecepcionYaResuelta)
        // Codex r7 #5: la lista no se recargó, así que el aviso no manda a abrir la orden vieja: dice que actualice la lista.
        assertEquals(LA_ORDEN_CAMBIO_SIN_RECARGA, r.exceptionOrNull()!!.message)
    }

    // Codex r8 #5: la copia que se cargó con un 503 no se queda en pantalla cuando el siguiente intento contesta 403.
    @Test
    fun `D1 r8 5 tras un 503 con la copia del aparato, un 403 vacia la lista`() = runBlocking {
        every { purchaseOrderDao.getByVenue(any()) } returns flowOf(
            listOf(PurchaseOrderEntity(id = "po-de-otro", venueId = "venue-1", supplierName = "Proveedor", status = "SENT", createdAt = "2026-12-07", createdByName = "")),
        )
        server.enqueue(MockResponse().setResponseCode(503))
        repo.fetchPurchaseOrders()
        assertEquals("po-de-otro", repo.purchaseOrders.value.single().id)

        server.enqueue(error(403, """{"message":"No tienes permiso"}"""))
        assertTrue(repo.fetchPurchaseOrders().isFailure)

        assertTrue(repo.purchaseOrders.value.isEmpty())
        // Codex r9 #4 y r10 #5: la ficha abierta se cierra por la lista negada, no porque la orden falte en la primera página.
        assertTrue(repo.comprasNegadas.value)
        server.enqueue(MockResponse().setBody("""{"success":true,"data":[]}"""))
        repo.fetchPurchaseOrders()
        assertTrue(!repo.comprasNegadas.value)
    }

    // Codex r7 #7: la copia del aparato es por sucursal; con un 403 enseñaba las órdenes que guardó otro usuario de la tablet.
    @Test
    fun `D1 r7 7 con un 403 de la lista no se ensena la copia del aparato`() = runBlocking {
        every { purchaseOrderDao.getByVenue(any()) } returns flowOf(
            listOf(PurchaseOrderEntity(id = "po-de-otro", venueId = "venue-1", supplierName = "Proveedor", status = "SENT", createdAt = "2026-12-07", createdByName = "")),
        )
        server.enqueue(error(403, """{"message":"No tienes permiso"}"""))

        assertTrue(repo.fetchPurchaseOrders().isFailure)

        assertTrue(repo.purchaseOrders.value.isEmpty())
    }

    // Codex r11 #1: la recepción de la sucursal A quedó en duda; con la tablet ya en la sucursal B, «Confirmar» iba a la URL de B, el
    // SERVIDOR contestaba «no encontrada» antes de mirar el número y la tablet la soltaba aunque hubiera entrado.
    @Test
    fun `D1 r11 1 la recepcion en duda de otra sucursal no se manda ni se suelta`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repo.receivePurchaseOrder("po-1", dos)
        val llave = recepcion().getHeader("Idempotency-Key")

        every { secure.venueId } returns "venue-2"
        val r = repo.receivePurchaseOrder("po-1", dos)
        assertEquals(RECEPCION_DE_OTRA_SUCURSAL, r.exceptionOrNull()!!.message)
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
        assertTrue(repo.recepcionPendiente("po-1")!!.enDuda)

        every { secure.venueId } returns "venue-1"
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{"recepcionYaRegistrada":true}}"""))
        listaDeOrdenes()
        assertTrue(repo.receivePurchaseOrder("po-1", dos).isSuccess)
        assertEquals(llave, recepcion().getHeader("Idempotency-Key"))
    }

    // Codex r11 #5: el candado de «mandando» vivía en el ViewModel de quien tocó «Confirmar». Quien entra a la tablet mientras esa
    // copia viaja tiene otro ViewModel y podía mandar otra copia. Ahora el candado es de la tablet (el repositorio es uno).
    @Test
    fun `D1 r11 5 mientras una recepcion viaja la tablet no manda otra copia`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"data":{}}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        listaDeOrdenes()
        val primera = async(Dispatchers.IO) { repo.receivePurchaseOrder("po-1", dos) }
        recepcion()
        assertTrue("po-1" in repo.recepcionesEnVuelo.value)

        val segunda = repo.receivePurchaseOrder("po-1", dos)
        assertEquals(RECEPCION_YA_SE_ESTA_MANDANDO, segunda.exceptionOrNull()!!.message)

        assertTrue(primera.await().isSuccess)
        assertTrue(repo.recepcionesEnVuelo.value.isEmpty())
        // Sólo salió la primera copia (lo que sigue es la recarga de la lista).
        assertTrue(server.takeRequest(2, TimeUnit.SECONDS)!!.path!!.endsWith("/purchase-orders"))
    }

    // Codex r11 #4: la negativa (403) de quien salió no le cierra la ficha a quien entra si su primera lectura falla, y un 200 viejo
    // que llega después de un 403 no repone la lista.
    @Test
    fun `D1 r11 4 y r12 4 la negativa sigue sin red, la de otra persona se olvida y un 200 viejo no repone la lista`() = runBlocking {
        every { purchaseOrderDao.getByVenue(any()) } returns flowOf(emptyList())
        every { secure.userId } returns "gerente-a"
        server.enqueue(error(403, """{"message":"No tienes permiso"}"""))
        repo.fetchPurchaseOrders()
        server.takeRequest(2, TimeUnit.SECONDS)
        assertTrue(repo.comprasNegadas.value)

        // Sin red, la negativa del SERVIDOR sigue en pie y no se enseña la copia del aparato (Codex r12 #4).
        clearMocks(purchaseOrderDao, answers = false)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(repo.fetchPurchaseOrders().isFailure)
        server.takeRequest(2, TimeUnit.SECONDS)
        assertTrue(repo.comprasNegadas.value)
        verify(exactly = 0) { purchaseOrderDao.getByVenue(any()) }

        // Entra otra persona: la negativa de la anterior no es suya (Codex r11 #4).
        every { secure.userId } returns "gerente-b"
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        repo.fetchPurchaseOrders()
        server.takeRequest(2, TimeUnit.SECONDS)
        assertTrue(!repo.comprasNegadas.value)

        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(0)}]}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(error(403, """{"message":"No tienes permiso"}"""))
        val vieja = async(Dispatchers.IO) { repo.fetchPurchaseOrders() }
        server.takeRequest(2, TimeUnit.SECONDS)
        repo.fetchPurchaseOrders()
        vieja.await()

        assertTrue(repo.purchaseOrders.value.isEmpty())
        assertTrue(repo.comprasNegadas.value)
    }

    @Test
    fun `D1 r12 4 un 403 que llega despues de una lectura nueva que fallo por red cierra la ficha`() = runBlocking {
        every { purchaseOrderDao.getByVenue(any()) } returns flowOf(emptyList())
        server.enqueue(error(403, """{"message":"No tienes permiso"}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val vieja = async(Dispatchers.IO) { repo.fetchPurchaseOrders() }
        server.takeRequest(2, TimeUnit.SECONDS)
        assertTrue(repo.fetchPurchaseOrders().isFailure) // la nueva falla por red primero
        vieja.await()

        assertTrue(repo.comprasNegadas.value)
        assertTrue(repo.purchaseOrders.value.isEmpty())
    }

    @Test
    fun `D1 r12 5 la orden que cambio sin poder releerse no deja recibir hasta una lectura buena`() = runBlocking {
        server.enqueue(error(409, ordenCambio))
        listaDeOrdenes() // la recarga falla
        val r = repo.receivePurchaseOrder("po-1", dos)
        assertEquals(LA_ORDEN_CAMBIO_SIN_RECARGA, r.exceptionOrNull()!!.message)
        assertTrue("po-1" in repo.ordenesPorReleer.value)

        server.enqueue(MockResponse().setBody("""{"success":true,"data":[${orden(4)}]}"""))
        repo.fetchPurchaseOrders()
        assertTrue(repo.ordenesPorReleer.value.isEmpty())
    }
}
