package com.avoqado.pos.payment

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.SolicitudesDeTarjetaStore
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel
import com.avoqado.pos.tables.data.CancelOrderRequest
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.coloresDeMesaEnMemoria
import com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Headers.Companion.headersOf
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Permisos 4e-2 (hz:1c2e2347:D7): «Cancelar cuenta» de la hoja de cobro de una cuenta de tarjetas de regalo. Con el PIN del gerente
 * prendido, quien no tiene `orders:cancel-unpaid` la puede cancelar con el PIN atado a ESA cuenta; la respuesta perdida no dice «no se
 * canceló» (no se sabe) y el reintento manda el mismo PIN.
 */
class CobroDeCuentaCancelarConPinTest {
    private val conectado = MutableStateFlow(true)
    private val servidor = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conectado
        every { isServerReachable } returns servidor
    }
    private var generacion = 7L
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "v"
        every { giftCardRequestsJson } returns "[]"
        every { userId } returns "cajera"
        every { generacion } answers { this@CobroDeCuentaCancelarConPinTest.generacion }
    }
    private var tienePermiso = false
    private val roles = mockk<RoleManager>(relaxed = true) {
        every { hasVenuePermission("orders:cancel-unpaid") } answers { tienePermiso }
    }
    private val pinPrendido = MutableStateFlow(true)
    private val ajustes = mockk<TpvSettingsRepository> { every { managerPinOverrideEnabled } returns pinPrendido }
    private var tokens = mutableListOf("tok-1", "tok-2")
    private val teclados = mutableListOf<Triple<String, String?, String?>>()
    private var alTeclear: () -> Unit = {}
    private val gerente = mockk<ManagerOverrideCoordinator> {
        coEvery { preauthorize(any(), any(), any()) } answers {
            teclados += Triple(firstArg(), secondArg(), thirdArg())
            alTeclear()
            true
        }
        every { tomarPreautorizado(any(), any()) } answers { tokens.removeAt(0) }
    }
    private val repo = mockk<TableServiceRepository>()
    private val cuenta = OrderDetail(id = "o", esCuentaDeTarjetas = true, total = 830.0)

    private suspend fun vm(coordinador: ManagerOverrideCoordinator? = gerente): CobroDeCuentaViewModel {
        // Cada ViewModel cuenta sus propias llamadas (los recorridos de abajo crean varios).
        clearMocks(repo, answers = false)
        coEvery { repo.getOrderDetail("v", "o") } returns Result.success(cuenta)
        return CobroDeCuentaViewModel(repo, storage, red, roles, SolicitudesDeTarjetaStore(storage),
            coordinador = coordinador, tpvSettings = ajustes).also { it.cargar("o") }
    }

    private fun httpError(code: Int, cuerpo: String, tipo: String = "application/json", ngrok: String? = null): HttpException {
        val crudo = okhttp3.Response.Builder()
            .request(Request.Builder().url("http://localhost/").build())
            .protocol(Protocol.HTTP_1_1).code(code).message("x")
            .headers(if (ngrok != null) headersOf("Content-Type", tipo, "ngrok-error-code", ngrok) else headersOf("Content-Type", tipo))
            .build()
        return HttpException(retrofit2.Response.error<Unit>(cuerpo.toResponseBody(tipo.toMediaType()), crudo))
    }

    // `Result` es una clase en línea: no puede ser vararg.
    private fun cancelaCon(respuestas: List<Result<Unit>>) {
        coEvery { repo.cancelarEnLinea("v", "o", "x", any(), any()) } returnsMany respuestas
    }

    @Test fun `PIN apagado y sin permiso no muestra Cancelar y no manda nada`() = runTest {
        pinPrendido.value = false
        val m = vm()
        assertFalse(m.muestraCancelar)
        assertFalse(m.cancelar("x"))
        assertTrue(teclados.isEmpty())
        coVerify(exactly = 0) { repo.cancelarEnLinea(any(), any(), any(), any(), any()) }
        // Sin el coordinador tampoco se ofrece aunque el interruptor esté prendido.
        pinPrendido.value = true
        assertFalse(vm(coordinador = null).muestraCancelar)
    }

    @Test fun `PIN prendido y sin permiso pide el PIN atado a la cuenta y manda la autorizacion con su sello`() = runTest {
        val m = vm()
        assertTrue(m.muestraCancelar)
        cancelaCon(listOf(Result.success(Unit)))
        assertTrue(m.cancelar("x"))
        assertEquals(listOf(Triple("orders:cancel-unpaid", "cuenta:cancelar:o", TextosDeTarjetas.CONTEXTO_CANCELAR_CUENTA)), teclados)
        assertEquals("Cancelar la cuenta de tarjetas de regalo", TextosDeTarjetas.CONTEXTO_CANCELAR_CUENTA)
        coVerify(exactly = 1) { repo.cancelarEnLinea("v", "o", "x", "tok-1", 7L) }
        assertNull(m.detalle.value)
    }

    @Test fun `sin respuesta no dice que no se cancelo y el reintento manda el mismo PIN`() = runTest {
        val perdidas = listOf(
            "sin respuesta" to IOException("sin respuesta"),
            "500" to httpError(500, """{"message":"Internal"}"""),
            "503" to httpError(503, """{"message":"Service Unavailable"}"""),
            "ngrok" to httpError(404, "<html>tunnel not found</html>", "text/html", ngrok = "ERR_NGROK_3200"),
            "html de un intermediario" to httpError(403, "<html>Forbidden</html>", "text/html"),
            // Codex código 4e-2 r1 #1: un 2xx que no se puede leer (p. ej. HTML) no es «no se canceló».
            "2xx ilegible" to kotlinx.serialization.SerializationException("<html>"),
            // Codex código 4e-2 r2 #1: un 2xx que no confirma la cancelación tampoco.
            "2xx sin confirmar" to IllegalStateException("El SERVIDOR no confirmó la cancelación"),
        )
        for ((nombre, error) in perdidas) {
            teclados.clear()
            tokens = mutableListOf("tok-1", "tok-2")
            val m = vm()
            cancelaCon(listOf(Result.failure(error), Result.failure(IOException("otra vez"))))
            assertFalse(nombre, m.cancelar("x"))
            assertEquals(nombre, TextosDeTarjetas.CUENTA_SIN_CONFIRMAR, m.mensaje.value)
            assertEquals(nombre, cuenta, m.detalle.value)
            assertFalse(nombre, m.cancelar("x"))
            assertEquals("$nombre: un solo teclado", 1, teclados.size)
            coVerify(exactly = 2) { repo.cancelarEnLinea("v", "o", "x", "tok-1", 7L) }
        }
        assertEquals("No pudimos confirmar si la cuenta se canceló. Vuelve a intentarlo.", TextosDeTarjetas.CUENTA_SIN_CONFIRMAR)
    }

    @Test fun `sin red antes de mandar no pide PIN y dice que no se cancelo`() = runTest {
        val m = vm()
        for (bandera in listOf(conectado, servidor)) {
            bandera.value = false
            assertFalse(m.cancelar("x"))
            assertEquals(TextosDeTarjetas.CUENTA_NO_SE_CANCELO_SIN_RED, m.mensaje.value)
            bandera.value = true
        }
        assertTrue(teclados.isEmpty())
        coVerify(exactly = 0) { repo.cancelarEnLinea(any(), any(), any(), any(), any()) }
    }

    @Test fun `con permiso no pide PIN y va sin autorizacion ni sello`() = runTest {
        tienePermiso = true
        val m = vm()
        assertTrue(m.muestraCancelar)
        cancelaCon(listOf(Result.success(Unit)))
        assertTrue(m.cancelar("x"))
        assertTrue(teclados.isEmpty())
        coVerify(exactly = 1) { repo.cancelarEnLinea("v", "o", "x", null, null) }
        // Sin el PIN prendido, igual que hoy.
        pinPrendido.value = false
        val sinPin = vm()
        cancelaCon(listOf(Result.failure(IOException("sin respuesta"))))
        assertFalse(sinPin.cancelar("x"))
        assertEquals("También sin PIN la respuesta perdida no se sabe", TextosDeTarjetas.CUENTA_SIN_CONFIRMAR, sinPin.mensaje.value)
    }

    @Test fun `los rechazos conservan su texto y el PIN que ya no sirve se pide otra vez`() = runTest {
        val noSirve = "La autorización ya no sirve para esta cuenta. Pide el PIN otra vez."
        val casos = listOf(
            httpError(409, """{"code":"ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE","message":"x","details":{"requestId":"r"}}""") to
                CancelacionDeCobro.COBRO_EN_CURSO_BLOQUEA_CUENTA,
            httpError(409, """{"code":"ORDER_MOVED","message":"x"}""") to CUENTA_CAMBIO_DE_LUGAR,
            httpError(403, """{"code":"AUTORIZACION_NO_SIRVE","message":"$noSirve"}""") to noSirve,
            httpError(403, """{"error":"Forbidden","message":"Permission 'orders:cancel-unpaid' required","overridable":true}""") to
                "No tienes permiso para hacer esto. Pídele a un administrador que te active «cancelar una cuenta sin cobrar».",
        )
        for ((error, texto) in casos) {
            teclados.clear()
            tokens = mutableListOf("tok-1", "tok-2")
            val m = vm()
            cancelaCon(listOf(Result.failure(error), Result.success(Unit)))
            assertFalse(m.cancelar("x"))
            assertEquals(texto, m.mensaje.value)
            assertNotNull(m.detalle.value)
            // El rechazo es definitivo: el siguiente toque pide otro PIN y manda el nuevo.
            assertTrue(m.cancelar("x"))
            assertEquals(2, teclados.size)
            coVerify(exactly = 1) { repo.cancelarEnLinea("v", "o", "x", "tok-2", 7L) }
        }
    }

    @Test fun `cambio la sesion con la peticion en camino - sin aviso, olvida el PIN y relee la cuenta`() = runTest {
        for (respuesta in listOf<Result<Unit>>(Result.failure(SesionCambiada()), Result.success(Unit), Result.failure(IOException("x")))) {
            teclados.clear()
            tokens = mutableListOf("tok-1", "tok-2")
            generacion = 7L
            val m = vm()
            coEvery { repo.cancelarEnLinea("v", "o", "x", any(), any()) } answers { generacion = 8L; respuesta }
            assertFalse(m.cancelar("x"))
            assertNull("$respuesta: sin aviso del resultado", m.mensaje.value)
            assertEquals("$respuesta: la cuenta se vuelve a leer", cuenta, m.detalle.value)
            coVerify(exactly = 2) { repo.getOrderDetail("v", "o") }
            coEvery { repo.getOrderDetail("v", "o") } returns Result.success(cuenta)
            // El PIN de antes se tiró: el siguiente toque pide otro.
            coEvery { repo.cancelarEnLinea("v", "o", "x", any(), any()) } returns Result.success(Unit)
            assertTrue(m.cancelar("x"))
            assertEquals(2, teclados.size)
            coVerify(exactly = 1) { repo.cancelarEnLinea("v", "o", "x", "tok-2", 8L) }
        }
    }

    /** Permisos 4e-2 (revisión de la tarea 5): la cuenta SÍ se canceló aunque cambió la sesión: su venta del aparato se quita igual. */
    @Test fun `cambio la sesion y la cancelacion si entro - se quita su venta de tarjetas del aparato`() = runTest {
        val venta = com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta(
            tipo = "GIFT_CARD_SALE", llave = "venta", venueId = "v", creadaEn = 1, orderId = "o", cuerpo = "{}")
        var raw = com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.agregar(null, venta)
        raw = com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.agregar(raw, venta.copy(llave = "otra", orderId = "otra"))
        val conDiario = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "v"
            every { userId } returns "cajera"
            every { generacion } answers { this@CobroDeCuentaCancelarConPinTest.generacion }
            every { giftCardRequestsJson } answers { raw }
            every { escribirSolicitudesDeTarjeta(any()) } answers { raw = firstArg<(String?) -> String?>().invoke(raw); true }
        }
        val store = SolicitudesDeTarjetaStore(conDiario)
        coEvery { repo.getOrderDetail("v", "o") } returns Result.success(cuenta)
        val m = CobroDeCuentaViewModel(repo, conDiario, red, roles, store, coordinador = gerente, tpvSettings = ajustes)
        m.cargar("o")
        coEvery { repo.cancelarEnLinea("v", "o", "x", any(), any()) } answers { generacion = 8L; Result.success(Unit) }
        assertFalse(m.cancelar("x"))
        assertNull(m.mensaje.value)
        assertEquals(listOf("otra"), store.delNegocio("v").map { it.llave })
    }

    @Test fun `cambio la sesion con el teclado abierto - no sale ninguna peticion`() = runTest {
        val m = vm()
        alTeclear = { generacion = 8L }
        assertFalse(m.cancelar("x"))
        coVerify(exactly = 0) { repo.cancelarEnLinea(any(), any(), any(), any(), any()) }
    }

    @Test fun `CancelOrderRequest sin autorizacion conserva la forma de hoy`() {
        val json = Json { encodeDefaults = true }
        assertEquals("""{"reason":"x"}""", json.encodeToString(CancelOrderRequest.serializer(), CancelOrderRequest("x")))
        assertEquals("""{"reason":"x","autorizacion":"tok"}""",
            json.encodeToString(CancelOrderRequest.serializer(), CancelOrderRequest("x", autorizacion = "tok")))
    }

    // MARK: - La petición de verdad: Retrofit + AuthInterceptor + ForbiddenInterceptor contra un servidor local

    private class Gerente : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        var teclados = 0
        override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? { teclados++; return "tok-viejo" }
    }

    private val prohibido =
        """{"error":"Forbidden","message":"Permission 'orders:cancel-unpaid' required","required":"orders:cancel-unpaid","userRole":"CASHIER","overridable":true}"""

    private fun <T> conServidor(block: (MockWebServer, TableServiceRepository, Gerente) -> T): T {
        val server = MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        try {
            val sesion = mockk<SecureStorage>(relaxed = true).conUnaSolaSesion()
            every { sesion.selloYAccess() } returns (7L to "access")
            val gerenteViejo = Gerente()
            val cliente = OkHttpClient.Builder()
                .addInterceptor(AuthInterceptor(sesion))
                .addInterceptor(ForbiddenInterceptor(ErrorNotifier(), gerenteViejo))
                .build()
            val api = Retrofit.Builder()
                .baseUrl(server.url("/api/v1/").newBuilder().host("127.0.0.1").build())
                .client(cliente)
                .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
                .build()
                .create(ApiService::class.java)
            val tabla = TableServiceRepository(api, mockk(relaxed = true), mockk(relaxed = true), TableSession(),
                mockk(relaxed = true), mockk(relaxed = true), coloresDeMesaEnMemoria())
            return block(server, tabla, gerenteViejo)
        } finally {
            server.shutdown()
        }
    }

    private fun MockWebServer.recibida() = takeRequest(1, TimeUnit.SECONDS)!!

    @Test fun `con PIN el 403 overridable vuelve como respuesta y no abre el teclado viejo`() = runBlocking {
        conServidor { server, tabla, gerenteViejo ->
            server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody(prohibido))
            val r = runBlocking { tabla.cancelarEnLinea("v", "o", "x", autorizacion = "tok", sello = 7L) }
            assertEquals(403, (r.exceptionOrNull() as? HttpException)?.code())
            assertEquals("El teclado viejo no se abre", 0, gerenteViejo.teclados)
            val enviada = server.recibida()
            assertEquals("1", enviada.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
            assertEquals("tok", JSONObject(enviada.body.readUtf8()).getString("autorizacion"))
            assertEquals(1, server.requestCount)
        }
    }

    // Codex código 4e-2 r2 #1: sólo `success: true` confirma; un 2xx que no lo dice no es «cancelada».
    @Test fun `un 2xx que no confirma la cancelacion no es exito`() = runBlocking {
        conServidor { server, tabla, _ ->
            server.enqueue(MockResponse().setBody("{}"))
            server.enqueue(MockResponse().setBody("""{"success":true,"message":"Orden cancelada exitosamente"}"""))
            assertTrue(runBlocking { tabla.cancelarEnLinea("v", "o", "x", autorizacion = "tok", sello = 7L) }.exceptionOrNull() is IllegalStateException)
            assertTrue(runBlocking { tabla.cancelarEnLinea("v", "o", "x", autorizacion = "tok", sello = 7L) }.isSuccess)
        }
    }

    @Test fun `con PIN y otra sesion la peticion no sale`() = runBlocking {
        conServidor { server, tabla, _ ->
            val r = runBlocking { tabla.cancelarEnLinea("v", "o", "x", autorizacion = "tok", sello = 6L) }
            assertTrue(r.exceptionOrNull() is SesionCambiada)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `sin PIN el DELETE va como hoy y el 403 overridable abre el teclado de siempre`() = runBlocking {
        conServidor { server, tabla, gerenteViejo ->
            server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody(prohibido))
            server.enqueue(MockResponse().setBody("""{"success":true}"""))
            val r = runBlocking { tabla.cancelarEnLinea("v", "o", "x") }
            assertTrue(r.isSuccess)
            assertEquals(1, gerenteViejo.teclados)
            val primera = server.recibida()
            assertNull(primera.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
            assertFalse(JSONObject(primera.body.readUtf8()).has("autorizacion"))
            assertEquals("tok-viejo", server.recibida().getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        }
    }
}
