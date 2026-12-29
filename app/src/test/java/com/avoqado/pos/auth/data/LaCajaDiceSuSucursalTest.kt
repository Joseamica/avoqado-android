package com.avoqado.pos.auth.data

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.network.NO_SE_ABRIO_SU_SESION
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.model.CreateOrderRequest
import com.avoqado.pos.payment.data.model.OrderItemRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch

/**
 * hz:4c6cc82a:D19 · A Ana le quitan una de sus dos sucursales con la caja abierta. Sólo la caja sabe en cuál está (pudo cambiarse sin
 * internet): lo dice en cada renovación, y así el SERVIDOR cierra a quien se quedó en la que perdió y deja trabajar a quien ya se fue a la otra.
 */
class LaCajaDiceSuSucursalTest : CajaConVariasSesiones() {

    @get:Rule val main = MainDispatcherRule()

    private val norte = StoredVenue("v2", "Norte", role = "CASHIER")

    @Test fun `P1 se cambio sin internet y le quitan la anterior - renueva en la suya y sigue`() {
        assertTrue(almacen.switchVenue(norte))
        servidor.yaNoSonDeAna += "v1"
        servidor.vence("ana")
        assertEquals(200, pedir("/ana-1"))
        assertEquals(listOf<String?>("v2"), servidor.renovoEn.toList())
        assertEquals("staff-ana", almacen.userId)
    }

    @Test fun `P1 sigue en la que le quitaron - se cierra y le dice por que`() {
        servidor.yaNoSonDeAna += "v1"
        servidor.vence("ana")
        assertEquals(401, pedir("/ana-1"))
        assertNull(almacen.userId)
        assertEquals("Ya no tienes acceso a esta sucursal.", almacen.motivoDelCierre)
    }

    @Test fun `P1 el rechazo de la anterior llega cuando ya se cambio - no la saca y renueva en la nueva`() {
        servidor.yaNoSonDeAna += "v1"
        servidor.vence("ana")
        val llego = retener(renovar)
        val tardia = pedirAparte("/ana-1")
        esperar(llego)
        assertTrue(almacen.switchVenue(norte))
        soltar(renovar)
        assertEquals(401, tardia.codigo())
        assertEquals("staff-ana", almacen.userId)
        assertEquals(200, pedir("/ana-2"))
        assertEquals(listOf<String?>("v1", "v2"), servidor.renovoEn.toList())
    }

    @Test fun `una sesion guardada dice la de su llave y no la que pinta la caja`() {
        val deAna = almacen.generacion
        entraSinRed("beto")
        assertTrue(almacen.switchVenue(norte))
        servidor.vence("ana")
        assertEquals(200, pedir("/ana-1", deAna))
        assertEquals(listOf<String?>("v1"), servidor.renovoEn.toList())
    }

    @Test fun `P1 le quitan la sucursal antes de que se abra la de Carla - a Carla no se le dice que se la quitaron a ella`() {
        entraSinRed("carla")
        servidor.yaNoSonDeAna += "v1"
        assertEquals("No hay con qué abrirla", 401, pedir("/carla-1"))
        assertNull(almacen.userId)
        assertEquals("Lo que sí le pasó", NO_SE_ABRIO_SU_SESION, almacen.motivoDelCierre)
    }

    @Test fun `P1 la consulta ya renovada vuelve negada cuando ya se cambio - no la saca de la nueva`() {
        servidor.vence("ana")
        val decidio = CountDownLatch(1)
        servidor.respuesta = { ruta, _, _ ->
            retener(ruta)
            decidio.countDown()
            MockResponse().setResponseCode(401).setBody("""{"code":"SESSION_CLOSED","message":"Ya no tienes acceso a esta sucursal."}""")
        }
        val tardia = pedirAparte("/ana-1")
        esperar(decidio)
        assertTrue(almacen.switchVenue(norte))
        servidor.respuesta = { _, _, _ -> MockResponse().setBody("{}") }
        soltar("/ana-1")
        assertEquals(401, tardia.codigo())
        assertEquals("staff-ana", almacen.userId)
        assertEquals(200, pedir("/ana-2"))
    }

    @Test fun `P1 se cambia mientras se lee ese no - tampoco la saca`() {
        val (sello, access) = almacen.generacion to almacen.accessToken
        assertTrue(almacen.switchVenue(norte))
        assertFalse(almacen.clearSessionSiSigueElAccess(access, sello))
        assertEquals("staff-ana", almacen.userId)
        assertTrue("El de su sucursal de ahora sí la cierra", almacen.clearSessionSiSigueElAccess(access, almacen.generacion))
    }

    // MARK: - hz:a50287d5:D1 · El efectivo que Ana cobró sin internet en Centro, y le quitaron Centro

    private val centro = StoredVenue("v1", "Centro", role = "CASHIER")
    private val guardados: MutableList<PendingPaymentEntity> = Collections.synchronizedList(mutableListOf())
    /** «cobro persona», en el orden en que los recibió el SERVIDOR. */
    private val subieron: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val dao = mockk<PendingPaymentDao>(relaxed = true).also { dao ->
        coEvery { dao.getPendingCount() } returns flowOf(0)
        coEvery { dao.getFailedCount() } returns flowOf(0)
        coEvery { dao.findForVenue(any(), any()) } returns null
        coEvery { dao.insert(any(), any()) } answers { guardados += firstArg<PendingPaymentEntity>() }
        coEvery { dao.getPendingPayments(any()) } answers { guardados.toList() }
        coEvery { dao.getUnsyncedPayments() } answers { guardados.toList() }
        coEvery { dao.enVueloDelVenue(any()) } returns emptyList()
        coEvery { dao.registrarResultadoQ15(any(), any(), any(), any(), any(), any()) } returns 1
    }

    private suspend fun cobra(llave: String, productos: List<OrderItemRequest> = emptyList()) {
        val venta = CreateOrderRequest(items = productos, subtotal = 10_000, total = 10_000, paymentMethod = "CASH")
        CashPaymentRepository(almacen, dao).queueCashPayment(venta, "staff-ana", 10_000, 0, null, idempotencyKey = llave)
    }

    private fun entra(quien: String, en: StoredVenue) {
        almacen.clearSession()
        val (access, refresh) = servidor.abrir(quien)
        assertTrue(almacen.saveLogin("staff-$quien", "$quien@x.com", quien, null, en.id, en.name, null, "CASHIER", access, refresh))
        almacen.venuesList = listOf(en)
    }

    private fun cola(): PaymentSyncService {
        val conRed = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
        }
        val cajon = mockk<CashDrawerRepository>(relaxed = true)
        coEvery { cajon.sincronizarCajonPrimero() } returns true
        val mesas = mockk<SyncOutbox>(relaxed = true)
        coEvery { mesas.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        return PaymentSyncService(dao, almacen, cliente, conRed, cajon, mesas, CashPaymentRepository(almacen, dao))
    }

    private fun subir(cuantos: Int, niegan: String? = null): PaymentSyncService {
        servidor.respuesta = { ruta, quien, cuerpo ->
            val sucursal = Regex("/venues/([^/]+)/").find(ruta)!!.groupValues[1]
            if (sucursal == niegan) negado() else {
                val fila = guardados.first { it.id in cuerpo }.also { guardados.remove(it) }
                subieron += "${fila.id} $quien"
                MockResponse().setBody("""{"success":true,"data":{"id":"pago-1","orderId":"orden-1","venueId":"$sucursal","status":"COMPLETED","amount":"100.00","tipAmount":"0.00","method":"CASH"}}""")
            }
        }
        val cola = cola()
        try {
            cola.start()
            val hasta = System.nanoTime() + 10_000_000_000L
            while (subieron.size < cuantos && System.nanoTime() < hasta) Thread.sleep(10)
            Thread.sleep(300) // por si algo de más venía detrás
        } finally { cola.stop() }
        return cola
    }

    @Test fun `P1 el efectivo de la que le quitaron espera a alguien de ahi - ni sale con ella ni detiene lo demas`() = runTest {
        cobra("en-centro")
        entra("ana", norte)
        cobra("en-norte")
        subir(1)
        assertEquals(listOf("en-norte ana"), subieron.toList())
        assertEquals("Sigue guardado, sin quedar por revisar", listOf("en-centro"), guardados.map { it.id })

        entra("carla", centro)
        subir(2)
        assertEquals(listOf("en-norte ana", "en-centro carla"), subieron.toList())
    }

    @Test fun `P1 se cambio sin internet a la que le quitan y el SERVIDOR niega el cobro - espera a alguien de ahi`() = niega("/fast") { cobra("en-norte") }

    @Test fun `P1 igual si primero hay que crear su orden`() =
        niega("/orders") { cobra("con-orden", listOf(OrderItemRequest(productId = "p-1", name = "Café", quantity = 1, unitPrice = 10_000))) }

    @Test fun `P1 igual si la sesion se cierra mientras ese no viene en camino`() =
        niega("/fast", alNegar = { almacen.clearSession() }) { cobra("en-norte") }

    @Test fun `P1 le quitaron una que su lista todavia trae - ese espera sin detener lo de su sucursal ni el cambio de persona`() = runTest {
        cobra("en-centro")
        entra("ana", norte)
        almacen.venuesList = listOf(norte, centro)
        cobra("en-norte")
        val cola = subir(1, niegan = "v1")
        assertEquals(listOf("en-norte ana"), subieron.toList())
        coVerify(exactly = 0) { dao.updateStatusWithError(any(), any(), any()) }
        assertEquals(0, cola.sinEnviarParaElRelevo())
        assertEquals("El no de la otra no abre su ventana encima de lo que hace en ésta", listOf("/mobile/venues/v1/fast"), servidor.deFondo.toList())
    }

    @Test fun `P1 al volver a preguntar por ese tampoco frena el cambio de persona, hasta que el SERVIDOR lo acepta`() = runTest {
        cobra("en-centro")
        cobra("otro-en-centro")
        entra("ana", norte)
        almacen.venuesList = listOf(norte, centro)
        cobra("en-norte")
        val cola = subir(1, niegan = "v1")
        val fast = "/mobile/venues/v1/fast"
        val preguntando = retener(fast)
        try {
            cola.start()
            esperar(preguntando)
            assertEquals("Todavía no le contestan", 0, cola.sinEnviarParaElRelevo())
            cola.stop()
            soltar(fast)

            // Se la regresaron: el primero entra; el segundo tropieza y ahora sí va a salir solo.
            servidor.respuesta = { _, _, cuerpo ->
                if ("otro-en-centro" in cuerpo) MockResponse().setResponseCode(503).setBody("{}") else {
                    guardados.removeAll { it.id == "en-centro" }
                    MockResponse().setBody("""{"success":true,"data":{"id":"pago-1","orderId":"orden-1","venueId":"v1","status":"COMPLETED","amount":"100.00","tipAmount":"0.00","method":"CASH"}}""")
                }
            }
            cola.start()
            val hasta = System.nanoTime() + 10_000_000_000L
            while (cola.sinEnviarParaElRelevo() != 1 && System.nanoTime() < hasta) Thread.sleep(10)
            assertEquals(1, cola.sinEnviarParaElRelevo())
        } finally { cola.stop() }
    }

    @Test fun `P1 un no de la venta se ve aunque el cambio siga sin confirmar - no se queda esperando`() = runTest {
        assertTrue(almacen.switchVenue(norte))
        cobra("en-norte")
        servidor.respuesta = { _, _, _ ->
            guardados.clear()
            negado("""{"success":false,"code":"VENUE_SALES_DISABLED","message":"Las ventas están apagadas"}""")
        }
        val cola = cola()
        try {
            cola.start()
            coVerify(timeout = 10_000) { dao.updateStatusWithError("en-norte", "FAILED", any()) }
        } finally { cola.stop() }
    }

    private fun niega(en: String, alNegar: () -> Unit = {}, cobrar: suspend () -> Unit) = runTest {
        assertTrue(almacen.switchVenue(norte))
        cobrar()
        servidor.respuesta = { _, _, _ -> alNegar(); negado() }
        val cola = cola()
        try {
            cola.start()
            val hasta = System.nanoTime() + 10_000_000_000L
            while (servidor.atendidas.isEmpty() && System.nanoTime() < hasta) Thread.sleep(10)
            Thread.sleep(300)
        } finally { cola.stop() }
        assertEquals("Sí lo intentó", "/mobile/venues/v2$en ana", servidor.atendidas.firstOrNull())
        coVerify(exactly = 0) { dao.updateStatusWithError(any(), any(), any()) }
        coVerify { dao.updateStatus(any(), "PENDING") }
    }

    private fun negado(cuerpo: String = """{"error":"Forbidden","message":"No access to this venue"}""") = MockResponse().setResponseCode(403).setHeader("X-Correlation-ID", "c-1").setHeader("Content-Type", "application/json")
        .setBody(cuerpo)

    @Test fun `quien trabaja en las dos lo sube desde cualquiera, como siempre`() = runTest {
        cobra("en-centro")
        entra("ana", norte)
        almacen.venuesList = listOf(norte, centro)
        subir(1)
        assertEquals(listOf("en-centro ana"), subieron.toList())
    }

    @Test fun `P1 Ana sale con su sesion de Norte guardada - lo de Centro lo sube Carla y no esa sesion`() = runTest {
        cobra("en-centro")
        servidor.esDeOtraSucursal += "ana"
        entra("ana", norte)
        assertEquals("Lo que espera a otra persona no le guarda la sesión", false, cola().faltaSubirDe("staff-ana"))
        assertEquals("ni frena «Cambiar usuario»", 0, cola().sinEnviarParaElRelevo())

        entraSinRed("carla")
        almacen.venuesList = listOf(centro)
        assertTrue(almacen.tieneSesion("staff-ana"))
        subir(1)
        assertEquals(listOf("en-centro carla"), subieron.toList())
    }
}
