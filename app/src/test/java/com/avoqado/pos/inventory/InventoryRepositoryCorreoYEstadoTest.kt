package com.avoqado.pos.inventory

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.local.PurchaseOrderDao
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * hz:99a60f18:D1, Codex r8: «Mandar» lleva el correo que vio quien confirma (#1); «Enviar orden» pinta con la orden que devuelve el
 * SERVIDOR sin esperar otra consulta de la lista (#7); y una lectura que vuelve cuando ya entró otra persona no escribe nada (#8).
 */
class InventoryRepositoryCorreoYEstadoTest {
    private val server = MockWebServer()
    private lateinit var repo: InventoryRepository
    private val purchaseOrderDao = mockk<PurchaseOrderDao>(relaxed = true)
    private val secure = mockk<SecureStorage>(relaxed = true)
    @Volatile private var generacion = 5L

    private val enviada =
        """{"success":true,"data":{"id":"po-1","venueId":"venue-1","orderNumber":"OC-007","supplierName":"Proveedor","status":"SENT",""" +
            """"createdAt":"2026-12-09T18:00:00.000Z","updatedAt":"2026-12-09T18:05:00.000Z","createdByName":"","subtotal":7500,""" +
            """"taxAmount":0,"total":7800,"commission":300,"items":[]}}"""

    @Before
    fun setUp() {
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        System.setProperty("avoqado.test.baseUrl", "http://127.0.0.1:${server.port}/api/v1")
        every { secure.venueId } returns "venue-1"
        every { secure.generacion } answers { generacion }
        every { secure.selloYAccess() } answers { generacion to "token" }
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(secure))
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(1, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        repo = InventoryRepository(secure, client, purchaseOrderDao, mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        System.clearProperty("avoqado.test.baseUrl")
        server.shutdown()
    }

    @Test
    fun `P1 mandar lleva la llave, la version y el correo, y ya no la marca (founder B)`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"success":true,"data":{"estado":"ENVIADO","correo":"a@b.mx"}}"""))

        repo.mandarCorreo("po-1", "llave-1", "2026-12-09T18:05:00.000Z", "compras@proveedor.mx", sello = 5L)

        val cuerpo = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("llave-1", cuerpo.getString("confirmationKey"))
        assertEquals("2026-12-09T18:05:00.000Z", cuerpo.getString("updatedAt"))
        assertEquals("compras@proveedor.mx", cuerpo.getString("correo"))
        assertTrue(!cuerpo.has("marcaVista"))
        assertTrue(!cuerpo.has("ultimoVisto"))
    }

    @Test
    fun `P1 Codex r11 6 - un reintento que ya no se puede repetir igual dice no se confirmo, sin reintentar`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"success":false,"code":"PURCHASE_ORDER_EMAIL_UNCONFIRMED","message":"No sabemos si el correo de tu primer intento salió."}""",
            ),
        )

        val r = repo.mandarCorreo("po-1", "llave-1", "2026-12-09T18:05:00.000Z", "compras@proveedor.mx", sello = 5L)

        assertEquals(
            com.avoqado.pos.inventory.data.DesenlaceDelCorreo.NoSalio(
                "No sabemos si el correo de tu primer intento salió.", reintentar = false, ordenCambio = true, enDuda = true,
            ),
            r,
        )
    }

    @Test
    fun `P1 Codex r14 4 - el desenlace de la llave es de todos sus intentos, un 403 sólo de este toque`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"success":true,"data":{"estado":"NO_SALIO","correo":"a@b.mx","mensaje":"El correo del proveedor no es válido."}}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"success":false,"message":"No tienes permiso para esta acción."}"""))

        val deLaLlave = repo.mandarCorreo("po-1", "llave-1", "2026-12-09T18:05:00.000Z", "compras@proveedor.mx", sello = 5L)
        val delToque = repo.mandarCorreo("po-1", "llave-1", "2026-12-09T18:05:00.000Z", "compras@proveedor.mx", sello = 5L)

        assertEquals(true, (deLaLlave as com.avoqado.pos.inventory.data.DesenlaceDelCorreo.NoSalio).deLaLlave)
        assertEquals(false, (delToque as com.avoqado.pos.inventory.data.DesenlaceDelCorreo.NoSalio).deLaLlave)
    }

    @Test
    fun `P2 Codex r11 7 - el servidor no contesto a tiempo no se dice sin conexion`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}").setHeadersDelay(3, TimeUnit.SECONDS))

        val r = repo.mandarCorreo("po-1", "llave-1", "2026-12-09T18:05:00.000Z", "compras@proveedor.mx", sello = 5L)

        assertEquals(
            com.avoqado.pos.inventory.data.DesenlaceDelCorreo.NoSalio(
                com.avoqado.pos.inventory.data.SIN_RESPUESTA_CORREO, reintentar = true,
            ),
            r,
        )
    }

    @Test
    fun `P1 enviar orden devuelve la orden y la pone en la lista sin otra consulta`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(enviada))

        val r = repo.updatePurchaseOrderStatus("po-1", "SENT", sello = 5L)

        assertEquals("SENT", r.getOrNull()?.status)
        assertEquals(300L, r.getOrNull()?.commission)
        assertEquals(1, server.requestCount)
        assertEquals("SENT", repo.purchaseOrders.value.single { it.id == "po-1" }.status)
    }

    @Test
    fun `P1 Codex r9 2 - enviar orden lleva la version que se vio y un 409 sale como OrdenCambiada`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("""{"success":false,"message":"La orden cambió desde que la abriste. Revísala y vuelve a tocar «Enviar orden»."}"""),
        )

        val r = repo.updatePurchaseOrderStatus("po-1", "SENT", sello = 5L, version = "2026-12-09T18:05:00.000Z")

        val cuerpo = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
        assertEquals("SENT", cuerpo.getString("status"))
        assertEquals("2026-12-09T18:05:00.000Z", cuerpo.getString("updatedAt"))
        assertTrue(r.exceptionOrNull() is com.avoqado.pos.inventory.data.OrdenCambiada)
        assertEquals("La orden cambió desde que la abriste. Revísala y vuelve a tocar «Enviar orden».", r.exceptionOrNull()?.message)
    }

    @Test
    fun `regresion Codex r9 2 - sin version el cuerpo no manda updatedAt (como las apps de antes)`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(enviada))

        repo.updatePurchaseOrderStatus("po-1", "CANCELLED", sello = 5L)

        val cuerpo = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
        assertTrue(!cuerpo.has("updatedAt"))
    }

    @Test
    fun `P1 Codex r9 7 - el acuse que vuelve cuando ya cambio la sucursal no se pinta en la lista`() = runBlocking {
        var sucursal = "venue-1"
        every { secure.venueId } answers { sucursal }
        server.enqueue(MockResponse().setResponseCode(200).setBody(enviada).setBodyDelay(300, TimeUnit.MILLISECONDS))
        val enCamino = async(Dispatchers.IO) { repo.updatePurchaseOrderStatus("po-1", "SENT", sello = 5L) }
        server.takeRequest(2, TimeUnit.SECONDS)
        sucursal = "venue-2"

        enCamino.await()
        assertTrue(repo.purchaseOrders.value.none { it.id == "po-1" })
        coVerify(exactly = 0) { purchaseOrderDao.insert(any()) }
    }

    @Test
    fun `P1 una lectura que vuelve cuando ya entro otra persona no escribe en la lista ni en la copia local`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(enviada).setBodyDelay(300, TimeUnit.MILLISECONDS))
        val enCamino = async(Dispatchers.IO) { repo.leerOrden("po-1", sello = 5L) }
        server.takeRequest(2, TimeUnit.SECONDS)
        generacion = 6L

        assertNull(enCamino.await())
        assertTrue(repo.purchaseOrders.value.none { it.id == "po-1" })
        coVerify(exactly = 0) { purchaseOrderDao.insert(any()) }
    }

    @Test
    fun `regresion una lectura con la misma sesion si pone la orden`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(enviada))

        assertNotNull(repo.leerOrden("po-1", sello = 5L))
        assertEquals("SENT", repo.purchaseOrders.value.single { it.id == "po-1" }.status)
    }
}
