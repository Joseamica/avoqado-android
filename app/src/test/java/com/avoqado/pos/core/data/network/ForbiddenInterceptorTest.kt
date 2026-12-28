package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ForbiddenInterceptorTest {

    private lateinit var server: MockWebServer
    private lateinit var errorNotifier: ErrorNotifier
    private lateinit var client: OkHttpClient

    /**
     * Doble de prueba: responde el token que le digamos, sin UI ni red.
     *
     * `awaitToken` es el punto donde el interceptor BLOQUEA su hilo esperando a
     * que alguien teclee. En el test se resuelve al instante.
     */
    private class FakeCoordinator(
        private val tokenToReturn: String?,
    ) : ManagerOverrideCoordinator(mockk(relaxed = true)) {
        var askedFor: String? = null
        var rafagaRecibida: String? = "sin-llamar"

        override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? {
            askedFor = permission
            rafagaRecibida = rafaga
            return tokenToReturn
        }
    }

    private fun clientWith(coordinator: ManagerOverrideCoordinator): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(ForbiddenInterceptor(errorNotifier, coordinator))
            .build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        errorNotifier = ErrorNotifier()
        client = clientWith(FakeCoordinator(null))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `403 traduce el mensaje del server sin perder el codigo del permiso`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":"Forbidden","message":"Permission 'orders:create' required","required":"orders:create","userRole":"VIEWER"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        // El mensaje del server es para depurar ("Permission 'orders:create'
        // required"); lo que ve el mesero tiene que estar en su idioma y decirle qué
        // hacer, nombrando la ACCIÓN que le bloquearon y nunca el código técnico.
        val shown = errorNotifier.forbiddenError.value?.mensaje
        assertEquals(
            "No tienes permiso para hacer esto. Pídele a un administrador que te active «abrir una cuenta».",
            shown,
        )
    }

    // Estos dos tests afirmaban lo contrario hasta 2026-08-13: que un cuerpo
    // inválido o vacío DEBÍA presentarse como falta de permisos. Esa premisa era
    // el bug — un 403 sin nuestro cuerpo no lo mandó nuestra API. Se invierten a
    // propósito, no se relajan.

    @Test
    fun `403 con cuerpo invalido no se presenta como falta de permiso`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("not json"),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `403 sin cuerpo no se presenta como falta de permiso`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody(""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `403 handled by the feature does not open the global permission dialog`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody(
                    """{"success":false,"data":null,"error":{"code":"CHECKOUT_TERMINAL_MISMATCH","message":"Esta terminal no está configurada como caja de vales.","retryable":false}}""",
                ),
        )

        val request = Request.Builder()
            .url(server.url("/mobile/venues/venue-1/area-ticket-checkouts"))
            .header("X-Avoqado-Local-Error", "1")
            .build()
        client.newCall(request).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `200 response does not set error`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `401 response does not set error`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":"Unauthorized"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `clear resets error to null`() {
        errorNotifier.notify("some error")
        assertEquals("some error", errorNotifier.forbiddenError.value?.mensaje)

        errorNotifier.clear()
        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    // MARK: - Un 403 que NO viene de nuestra API no es falta de permiso
    //
    // Medido en hardware el 2026-08-13: con el túnel de ngrok caído, la app
    // decía "No tienes permisos para esta acción" y mandaba a buscar un
    // problema de roles que no existía. En producción la API vive detrás de
    // Cloudflare, que también responde 403 con HTML (WAF, rate limit, reglas
    // de país), y las terminales de PlayTelecom operan dentro de redes
    // corporativas de Walmart con proxy — el mismo 403 ajeno.

    @Test
    fun `403 con HTML de ngrok no se presenta como falta de permiso`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setHeader("Content-Type", "text/html")
                .setBody("<!DOCTYPE html><html><body>ERR_NGROK_727</body></html>"),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `403 con HTML de Cloudflare no se presenta como falta de permiso`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setHeader("Content-Type", "text/html; charset=UTF-8")
                .setBody("<!DOCTYPE html><html><head><title>Attention Required! | Cloudflare</title></head></html>"),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `403 con cuerpo vacio no se presenta como falta de permiso`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody(""))

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `403 con JSON ajeno sin nuestros campos no se presenta como falta de permiso`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"detail":"blocked by policy"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    // MARK: - El candado de PLAN tampoco es falta de permiso
    //
    // Sólo el 403 del candado de plan trae `featureCode`. Presentarlo como
    // "no tienes permisos" manda al mesero a pedirle permisos a su jefe en vez
    // de al upsell — el bug silencioso que iOS ya documenta haber evitado
    // (`APIClient.swift`), y que Android sí tenía.

    @Test
    fun `403 de candado de plan no se presenta como falta de permiso`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"Forbidden","message":"Feature not available","featureCode":"INVENTORY_TRACKING"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `403 de permiso real sigue avisando`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"Forbidden","message":"Permission 'orders:void' required","required":"orders:void"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertEquals(
            "No tienes permiso para hacer esto. Pídele a un administrador que te active «cancelar productos».",
            errorNotifier.forbiddenError.value?.mensaje,
        )
    }

    // hz:ddfcd1d0:D5 (full-testing en la D3, F1): el «no» de una sucursal con las ventas apagadas no es falta de permiso.
    @Test
    fun `403 de ventas apagadas dice ventas apagadas y no manda a revisar permisos`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"message":"La sucursal \"Centro\" no está habilitada para registrar ventas","code":"VENUE_SALES_DISABLED","errorName":"Error"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertEquals(ErrorNotifier.TITULO_VENTAS_APAGADAS, errorNotifier.forbiddenError.value?.titulo)
        assertEquals(ErrorNotifier.VENTAS_APAGADAS, errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `un 403 de permiso despues del de ventas apagadas recupera su titulo`() {
        errorNotifier.notify("x", ErrorNotifier.TITULO_VENTAS_APAGADAS)
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":"Forbidden","message":"Permission 'orders:void' required","required":"orders:void"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertEquals(ErrorNotifier.TITULO_SIN_PERMISO, errorNotifier.forbiddenError.value?.titulo)
    }

    // hz:4c6cc82a:D14: el SERVIDOR lo dice en inglés y no se traduce allá; a la persona se le dice en español qué pasa y qué hacer.
    @Test
    fun `403 de quien ya no tiene acceso a la sucursal lo dice en espanol y con su titulo`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":"Forbidden","message":"No access to this venue"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertEquals("Sin acceso", errorNotifier.forbiddenError.value?.titulo)
        assertEquals(
            "Ya no tienes acceso a esta sucursal. Pide a tu gerente que te active o entra con otra cuenta.",
            errorNotifier.forbiddenError.value?.mensaje,
        )
    }

    // hz:4c6cc82a:D14: tarjetas de regalo, máquina de efectivo y vales enseñan su propio error, y para éste decían «pide el permiso».
    @Test
    fun `quien ya no tiene acceso lo lee aunque la pantalla ensene su propio error, y la respuesta le llega igual`() {
        val cuerpo = """{"error":"Forbidden","message":"No access to this venue"}"""
        server.enqueue(MockResponse().setResponseCode(403).setBody(cuerpo))

        val respuesta = client.newCall(
            Request.Builder().url(server.url("/")).header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1").build(),
        ).execute()

        assertEquals("Sin acceso", errorNotifier.forbiddenError.value?.titulo)
        assertEquals(ServerErrorText.SIN_ACCESO_A_LA_SUCURSAL, errorNotifier.forbiddenError.value?.mensaje)
        assertEquals(403, respuesta.code)
        assertEquals(cuerpo, respuesta.body?.string())
    }

    @Test
    fun `con error propio, la falta de un permiso del puesto la sigue explicando la pantalla`() {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":"Forbidden","message":"Permission 'gift-cards:read' required","required":"gift-cards:read"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/")).header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1").build()).execute()

        assertNull(errorNotifier.forbiddenError.value)
    }

    @Test
    fun `una tarea de fondo no interrumpe a nadie, tampoco a quien ya no tiene acceso`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"Forbidden","message":"No access to this venue"}"""))

        client.newCall(
            Request.Builder().url(server.url("/"))
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1").header(ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1").build(),
        ).execute()

        assertNull(errorNotifier.forbiddenError.value)
    }

    @Test
    fun `los demas rechazos de acceso conservan su texto y su titulo`() {
        val texto = "No tienes acceso a este establecimiento"
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"Forbidden","message":"$texto"}"""))

        client.newCall(Request.Builder().url(server.url("/")).build()).execute()

        assertEquals(ErrorNotifier.TITULO_SIN_PERMISO, errorNotifier.forbiddenError.value?.titulo)
        assertEquals(texto, errorNotifier.forbiddenError.value?.mensaje)
    }

    // MARK: - PIN de autorización de gerente
    //
    // El 403 `overridable` es el ÚNICO que abre el teclado. El de plan y el del
    // intermediario NO: ningún código de encargado arregla un plan sin pagar ni
    // un túnel caído, y ofrecer el teclado ahí sería un bucle sin salida.

    private val overridable403 =
        """{"error":"Forbidden","message":"Permission 'orders:merge' required","required":"orders:merge","userRole":"WAITER","overridable":true}"""

    @Test
    fun `403 overridable pide el codigo y reintenta la peticion con el header`() {
        val coordinator = FakeCoordinator("tok_abc")
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody(overridable403),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))

        val response = client.newCall(Request.Builder().url(server.url("/merge")).build()).execute()

        assertEquals(200, response.code)
        assertEquals("orders:merge", coordinator.askedFor)
        server.takeRequest()
        val retried = server.takeRequest()
        assertEquals("tok_abc", retried.getHeader("X-Permission-Override"))
        // Éxito: no se pinta el diálogo de "no tienes permiso".
        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    /** hz:nube0000:na59c6c6 (Codex r1 #2): la petición sigue aunque RECEPCIÓN ya esté en la ficha de otra persona. */
    @Test
    fun `la peticion que dice de que es lo ensena en el teclado del gerente`() {
        val coordinator = ManagerOverrideCoordinator(mockk(relaxed = true))
        server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody(overridable403))
        val pedido = Request.Builder().url(server.url("/undo"))
            .tag(ContextoDelGerente::class.java, ContextoDelGerente("Para deshacer la llegada de Ana"))
            .tag(SelloDePeticion::class.java, SelloDePeticion(1)).build()

        var codigo = 0
        val hilo = kotlin.concurrent.thread { clientWith(coordinator).newCall(pedido).execute().use { codigo = it.code } }
        val teclado = runBlocking { withTimeout(3_000) { coordinator.prompt.filterNotNull().first() } }

        assertEquals("Para deshacer la llegada de Ana", teclado.contexto)
        coordinator.cancel(teclado.id)
        hilo.join(3_000)
        assertEquals("al cancelar, la petición termina con su 403", 403, codigo)
    }

    private fun conSello(ruta: String) = Request.Builder().url(server.url(ruta)).tag(SelloDePeticion::class.java, SelloDePeticion(1)).build()

    /** hz:4df35876:D1 (Codex r1 #2): lo que se tocó en una mesa ya no se corta al salir; su teclado no se queda para quien entra después. */
    @Test
    fun `entra otra persona con el teclado del gerente abierto - se quita solo, y la peticion no se repite`() {
        val coordinator = ManagerOverrideCoordinator(mockk(relaxed = true))
        val sesion = java.util.concurrent.atomic.AtomicLong(1)
        val cliente = OkHttpClient.Builder().addInterceptor(ForbiddenInterceptor(errorNotifier, coordinator) { it == sesion.get() }).build()
        server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody(overridable403))
        var codigo = 0
        val hilo = kotlin.concurrent.thread { cliente.newCall(conSello("/comp")).execute().use { codigo = it.code } }
        runBlocking { withTimeout(3_000) { coordinator.prompt.filterNotNull().first() } }

        sesion.set(2)

        hilo.join(3_000)
        val seQuito = coordinator.prompt.value == null
        coordinator.prompt.value?.let { coordinator.cancel(it.id) }
        assertEquals("el teclado se quitó solo", true, seQuito)
        assertEquals(403, codigo)
        assertEquals(1, server.requestCount)
        assertNull(errorNotifier.forbiddenError.value)
    }

    /** hz:4df35876:D1 (Codex r1 #5): «No tienes permiso» es de quien lo tocó, no de quien ya entró. */
    @Test
    fun `un no de permisos que llega con otra persona adentro no le abre el dialogo`() {
        for ((sigue, dialogos) in listOf(true to 1, false to 0)) {
            errorNotifier.clear()
            val cliente = OkHttpClient.Builder().addInterceptor(ForbiddenInterceptor(errorNotifier, FakeCoordinator(null)) { sigue }).build()
            server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json")
                .setBody(overridable403.replace(",\"overridable\":true", "")))
            assertEquals(403, cliente.newCall(conSello("/comp")).execute().use { it.code })
            assertEquals("sigue=$sigue", dialogos, if (errorNotifier.forbiddenError.value == null) 0 else 1)
        }
    }

    /**
     * 🔴 Regresión del review 2026-08-16 (el hallazgo más caro del lote).
     *
     * La ruta del dinero corre con `callTimeout(15 s)` y HEREDA este
     * interceptor. Si el teclado se abre dentro de esa llamada, un gerente que
     * tarda en llegar hace que OkHttp la cancele con `InterruptedIOException`
     * — y `OrderRepository.isQueueableError` la clasifica como fallo de red.
     * Una venta que el server RECHAZÓ por permisos terminaba encolada, pintada
     * como cobrada, sumada al corte y con comanda impresa.
     *
     * Marcada como fail-fast, el 403 tiene que volver como RESPUESTA —jamás
     * como excepción— para que el repositorio lo trate como rechazo de negocio.
     */
    /** D24: la marca de ráfaga llega al coordinador; sin marca, `null` (cada petición su PIN, como siempre). */
    @Test
    fun `la marca de rafaga llega al coordinador y sin marca va null`() {
        val coordinator = FakeCoordinator(null)
        val client = clientWith(coordinator)
        repeat(2) {
            server.enqueue(
                MockResponse().setResponseCode(403)
                    .setHeader("Content-Type", "application/json")
                    .setBody(overridable403),
            )
        }

        client.newCall(
            Request.Builder().url(server.url("/reports")).header(ForbiddenInterceptor.RAFAGA_HEADER, "carga-7").build(),
        ).execute().close()
        assertEquals("carga-7", coordinator.rafagaRecibida)

        client.newCall(
            Request.Builder().url(server.url("/merge")).post("{}".toRequestBody("application/json".toMediaType())).build(),
        ).execute().close()
        assertNull(coordinator.rafagaRecibida)
    }

    @Test
    fun `una peticion fail-fast NO abre el teclado y devuelve el 403 tal cual`() {
        val coordinator = FakeCoordinator("tok_abc")
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody(overridable403),
        )

        val response = client.newCall(
            Request.Builder()
                .url(server.url("/orders"))
                .header(ForbiddenInterceptor.FAIL_FAST_HEADER, "1")
                .build(),
        ).execute()

        // El 403 llega como respuesta: el repositorio lo convierte en
        // ServerException(403), que NO es encolable.
        assertEquals(403, response.code)
        // Nadie esperó a un humano dentro de la llamada.
        assertNull(coordinator.askedFor)
        // Y el cajero SÍ se entera: no es un "no" mudo.
        assertNotNull(errorNotifier.forbiddenError.value?.mensaje)
        // Una sola petición: no hubo reintento.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `si el usuario cancela, el 403 llega tal cual y SIN dialogo generico`() {
        val coordinator = FakeCoordinator(null)
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody(overridable403),
        )

        val response = client.newCall(Request.Builder().url(server.url("/merge")).build()).execute()

        assertEquals(403, response.code)
        assertEquals("orders:merge", coordinator.askedFor)
        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `un 403 con el header ya puesto NO vuelve a pedir codigo (sin bucle)`() {
        val coordinator = FakeCoordinator("tok_abc")
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody(overridable403),
        )

        val response = client.newCall(
            Request.Builder().url(server.url("/merge")).header("X-Permission-Override", "tok_viejo").build(),
        ).execute()

        assertEquals(403, response.code)
        assertNull(coordinator.askedFor)
        assertEquals(
            "No tienes permiso para hacer esto. Pídele a un administrador que te active «fusionar cuentas».",
            errorNotifier.forbiddenError.value?.mensaje,
        )
    }

    @Test
    fun `si el token no alcanza, el reintento avisa en vez de quedarse mudo`() {
        val coordinator = FakeCoordinator("tok_quemado")
        val client = clientWith(coordinator)

        // Los dos 403 son overridable: el segundo llega YA con el header, así que
        // el teclado no se vuelve a abrir — pero el "no" tiene que verse.
        repeat(2) {
            server.enqueue(
                MockResponse().setResponseCode(403)
                    .setHeader("Content-Type", "application/json")
                    .setBody(overridable403),
            )
        }

        val response = client.newCall(Request.Builder().url(server.url("/merge")).build()).execute()

        assertEquals(403, response.code)
        assertEquals("orders:merge", coordinator.askedFor)
        assertEquals(
            "No tienes permiso para hacer esto. Pídele a un administrador que te active «fusionar cuentas».",
            errorNotifier.forbiddenError.value?.mensaje,
        )
    }

    @Test
    fun `403 SIN overridable sigue abriendo el dialogo de siempre`() {
        val coordinator = FakeCoordinator("tok_abc")
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"Forbidden","message":"Permission 'orders:merge' required","required":"orders:merge"}"""),
        )

        client.newCall(Request.Builder().url(server.url("/merge")).build()).execute()

        assertNull(coordinator.askedFor)
        assertEquals(
            "No tienes permiso para hacer esto. Pídele a un administrador que te active «fusionar cuentas».",
            errorNotifier.forbiddenError.value?.mensaje,
        )
    }

    /** hz:801a9cf9:D2 (Codex r12): el «no» era de la cajera que salió; el gerente que ya había entrado leía que a él le falta permiso. */
    @Test
    fun `si mientras viajaba entro otra persona, el no de la anterior no le sale, tampoco tras el PIN`() {
        val sinPin = """{"error":"Forbidden","message":"Permission 'payments:refund' required","required":"payments:refund"}"""
        val ventasApagadas = """{"message":"La sucursal no está habilitada para registrar ventas","code":"VENUE_SALES_DISABLED"}"""
        for ((cuerpo, vueltas) in listOf(sinPin to 1, ventasApagadas to 1, overridable403 to 2)) for (sigue in listOf(false, true)) {
            var miradas = 0
            // Tras el PIN: seguía al pedirlo y al reenviar, y se fue mientras viajaba el reenvío.
            val cliente = OkHttpClient.Builder()
                .addInterceptor(ForbiddenInterceptor(errorNotifier, FakeCoordinator("tok_quemado")) { assertEquals(7L, it); sigue || ++miradas < 2 * vueltas - 1 })
                .build()
            val antes = server.requestCount
            repeat(vueltas) { server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody(cuerpo)) }
            val pedido = Request.Builder().url(server.url("/refund")).tag(SelloDePeticion::class.java, SelloDePeticion(7)).build()
            assertEquals("el «no» llega tal cual a quien lo pidió", 403, cliente.newCall(pedido).execute().use { it.code })
            assertEquals("vueltas $vueltas", vueltas, server.requestCount - antes)
            val aviso = errorNotifier.forbiddenError.value
            assertEquals("vueltas $vueltas: sólo a quien sigue", sigue, aviso != null)
            assertEquals("vueltas $vueltas: y con su dueño", 7L.takeIf { sigue }, aviso?.sesion)
            errorNotifier.clear()
        }
    }

    @Test
    fun `403 de plan sigue sin pedir codigo (va al upsell, no al PIN)`() {
        val coordinator = FakeCoordinator("tok_abc")
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"Forbidden","message":"Feature not available","featureCode":"INVENTORY_TRACKING","overridable":true}"""),
        )

        client.newCall(Request.Builder().url(server.url("/x")).build()).execute()

        assertNull(coordinator.askedFor)
        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `403 de intermediario sigue sin pedir codigo (ningun PIN arregla un tunel caido)`() {
        val coordinator = FakeCoordinator("tok_abc")
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "text/html")
                .setBody("<!DOCTYPE html><html><body>tunnel down</body></html>"),
        )

        client.newCall(Request.Builder().url(server.url("/x")).build()).execute()

        assertNull(coordinator.askedFor)
        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    @Test
    fun `un 403 overridable en tarea de FONDO no abre el teclado a nadie`() {
        val coordinator = FakeCoordinator("tok_abc")
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody(overridable403),
        )

        client.newCall(
            Request.Builder().url(server.url("/merge")).header("X-Avoqado-Background", "1").build(),
        ).execute()

        // El replay del outbox corre solo: pedirle un código a nadie dejaría el
        // hilo de red bloqueado hasta el timeout. Va a cuarentena, como siempre.
        assertNull(coordinator.askedFor)
        assertNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    /**
     * 🔴 El caso real medido el 2026-08-16, que es el 403 de permiso NORMAL —sin
     * `overridable`— y por eso no lo cubría el test de arriba.
     *
     * Un CASHIER cobrando veía en la pantalla de PROPINA el modal "No tienes
     * permiso… «tpv:read»", porque la app consulta sola qué terminales están
     * conectadas y esa ruta exige el permiso de ADMINISTRAR terminales. La
     * consulta corre sola: su "no" no puede saltar encima de una venta.
     */
    @Test
    fun `un 403 de permiso normal en tarea de FONDO tampoco saca el modal`() {
        val coordinator = FakeCoordinator("tok_abc")
        val client = clientWith(coordinator)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"error":"Forbidden","message":"Permission 'tpv:read' required","required":"tpv:read","userRole":"CASHIER"}""",
                ),
        )

        val response = client.newCall(
            Request.Builder()
                .url(server.url("/mobile/venues/venue-1/terminals/online"))
                .header(ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                .build(),
        ).execute()

        // Ni modal, ni teclado de gerente: el 403 vuelve tal cual y quien llamó
        // decide qué hacer con él (aquí, seguir con la opción de tarjeta viva).
        assertNull(errorNotifier.forbiddenError.value?.mensaje)
        assertNull(coordinator.askedFor)
        assertEquals(403, response.code)
        assertEquals(1, server.requestCount)
    }

    /**
     * El contrapunto obligatorio: marcar de fondo NO puede volverse un silencio
     * general. La MISMA ruta, cuando nace de un toque ("Cobrar con terminal"),
     * sigue avisando — si no, el cajero se queda con un botón mudo.
     */
    @Test
    fun `el mismo 403 SIN la marca de fondo sigue avisando`() {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """{"error":"Forbidden","message":"Permission 'tpv:read' required","required":"tpv:read","userRole":"CASHIER"}""",
                ),
        )

        client.newCall(
            Request.Builder().url(server.url("/mobile/venues/venue-1/terminals/online")).build(),
        ).execute()

        // Se afirma que AVISA, no el texto exacto: cómo se nombra el permiso es
        // asunto de `ServerErrorText`/`PermissionLabels` y tiene sus propios tests.
        assertNotNull(errorNotifier.forbiddenError.value?.mensaje)
    }

    // MARK: - hz:a3cf9914:D28: el reenvío con el PIN que pierde la respuesta sale MARCADO, con su tipo de siempre

    /**
     * Un servidor en 127.0.0.1 y la URL con esa dirección. Con «localhost» OkHttp puede tener dos direcciones (IPv4 e IPv6) y, tras un
     * corte, probar la otra: la excepción final sería «no se pudo conectar» y la prueba ya no mediría el corte.
     */
    private fun <T> conServidorLocal(block: (MockWebServer, HttpUrl) -> T): T {
        val local = MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        try {
            return block(local, local.url("/mobile/venues/v1/orders/o1/merge").newBuilder().host("127.0.0.1").build())
        } finally {
            local.shutdown()
        }
    }

    private fun prohibidoRenovable() =
        MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody(overridable403)

    private fun corte() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    /** Cuántas peticiones salieron con el token del gerente. */
    private fun MockWebServer.conToken(): Int =
        (0 until requestCount).count { takeRequest().getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) != null }

    private fun pedir(cliente: OkHttpClient, url: HttpUrl, leerCuerpo: Boolean = false) {
        cliente.newCall(Request.Builder().url(url).build()).execute().use { if (leerCuerpo) it.body!!.string() }
    }

    @Test
    fun `reenvio con corte antes de los encabezados (OkHttp lo repite una vez, dos cortes en la fila) - la misma clase de excepcion que sin PIN, y marcada`() {
        val sinPin = conServidorLocal { local, url ->
            local.enqueue(corte())
            assertThrows(java.io.IOException::class.java) { pedir(clientWith(FakeCoordinator("tok")), url) }
        }
        val conPin = conServidorLocal { local, url ->
            local.enqueue(prohibidoRenovable())
            // El 403 dejó su conexión en la alberca: OkHttp repite el reenvío UNA vez en una conexión nueva (Dudas #14).
            local.enqueue(corte())
            local.enqueue(corte())
            val e = assertThrows(java.io.IOException::class.java) { pedir(clientWith(FakeCoordinator("tok")), url) }
            assertEquals("el token salió en el reenvío y en la repetición de OkHttp", 2, local.conToken())
            e
        }
        assertEquals(sinPin.javaClass, conPin.javaClass)
        assertEquals(sinPin.cause?.javaClass, conPin.cause?.javaClass)
        assertTrue(conPin.message, conPin.message!!.startsWith("unexpected end of stream"))
        assertFalse(sinPin.sinConfirmarTrasAutorizar())
        assertTrue(conPin.sinConfirmarTrasAutorizar())
    }

    @Test
    fun `reenvio con cuerpo cortado - igual`() {
        val cuerpo = """{"ok":true,"relleno":"${"x".repeat(2000)}"}"""
        val cortado = { MockResponse().setBody(cuerpo).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        val sinPin = conServidorLocal { local, url ->
            local.enqueue(cortado())
            assertThrows(java.io.IOException::class.java) { pedir(clientWith(FakeCoordinator("tok")), url, leerCuerpo = true) }
        }
        val conPin = conServidorLocal { local, url ->
            local.enqueue(prohibidoRenovable())
            local.enqueue(cortado())
            val e = assertThrows(java.io.IOException::class.java) { pedir(clientWith(FakeCoordinator("tok")), url, leerCuerpo = true) }
            assertEquals(1, local.conToken())
            e
        }
        assertEquals(sinPin.javaClass, conPin.javaClass)
        assertEquals(sinPin.message, conPin.message)
        assertFalse(sinPin.sinConfirmarTrasAutorizar())
        assertTrue(conPin.sinConfirmarTrasAutorizar())
    }

    @Test
    fun `reenvio con 504 - llega la respuesta 504 con su cuerpo y X-Avoqado-Con-Autorizacion`() {
        conServidorLocal { local, url ->
            local.enqueue(prohibidoRenovable())
            local.enqueue(MockResponse().setResponseCode(504).setBody("""{"error":"Gateway Timeout"}"""))
            clientWith(FakeCoordinator("tok")).newCall(Request.Builder().url(url).build()).execute().use { r ->
                assertEquals(504, r.code)
                assertEquals("1", r.header(ForbiddenInterceptor.CON_AUTORIZACION_HEADER))
                assertEquals("""{"error":"Gateway Timeout"}""", r.body!!.string())
            }
            assertEquals(1, local.conToken())
        }
    }

    @Test
    fun `401, renueva la sesion, reenvia con el encabezado y 200 - exito`() {
        conServidorLocal { local, url ->
            val storage = mockk<SecureStorage>(relaxed = true)
            every { storage.refreshToken } returns "refresh-viejo"
            every { storage.updateTokensSiSigue(any(), any(), any()) } returns true
            val renovador = TokenRefreshAuthenticator(storage, RefrescoExclusivo())
            renovador.refreshBaseUrl = local.url("/").newBuilder().host("127.0.0.1").build().toString().removeSuffix("/")
            val cliente = OkHttpClient.Builder()
                .addInterceptor(ForbiddenInterceptor(errorNotifier, FakeCoordinator("tok")))
                .authenticator(renovador)
                .build()
            local.enqueue(prohibidoRenovable())
            local.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Unauthorized","message":"Token has expired"}"""))
            local.enqueue(MockResponse().setResponseCode(200).setBody("""{"accessToken":"access-nuevo","refreshToken":"refresh-nuevo"}"""))
            local.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))

            cliente.newCall(Request.Builder().url(url).build()).execute().use { r ->
                assertEquals(200, r.code)
                assertEquals("""{"ok":true}""", r.body!!.string())
                assertEquals("1", r.header(ForbiddenInterceptor.CON_AUTORIZACION_HEADER))
            }
            assertNull(local.takeRequest().getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
            assertEquals("tok", local.takeRequest().getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
            assertEquals("/mobile/auth/refresh", local.takeRequest().path)
            val trasRenovar = local.takeRequest()
            assertEquals("tok", trasRenovar.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
            assertEquals("Bearer access-nuevo", trasRenovar.getHeader("Authorization"))
        }
    }

    @Test
    fun `control - sin reenvio nada se marca`() {
        conServidorLocal { local, url ->
            local.enqueue(MockResponse().setResponseCode(504).setBody("{}"))
            clientWith(FakeCoordinator("tok")).newCall(Request.Builder().url(url).build()).execute().use { r ->
                assertEquals(504, r.code)
                assertNull(r.header(ForbiddenInterceptor.CON_AUTORIZACION_HEADER))
            }
            assertEquals(0, local.conToken())
        }
    }

    // hz:133bb4b6:D4: tras cambiar de sucursal sin SERVIDOR, una pantalla pide la sucursal nueva con el token todavía de la anterior.
    private val sinAccesoAlVenue = """{"success":false,"message":"No tienes acceso a este venue"}"""

    private fun conPorLigar(porLigar: () -> Boolean, antesDeLlegar: () -> Unit = {}): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(ForbiddenInterceptor(errorNotifier, FakeCoordinator(null), sucursalPorLigar = porLigar))
            .addInterceptor { chain -> antesDeLlegar(); chain.proceed(chain.request()) }
            .build()

    @Test
    fun `D4 - sin acceso al venue con la sucursal por ligar no abre la ventana`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody(sinAccesoAlVenue))
        conPorLigar({ true }).newCall(Request.Builder().url(server.url("/")).build()).execute().use { assertEquals(403, it.code) }
        assertNull(errorNotifier.forbiddenError.value)
    }

    @Test
    fun `D4 - la liga que termina mientras viaja no cambia nada - cuenta como salio`() {
        var porLigar = true
        server.enqueue(MockResponse().setResponseCode(403).setBody(sinAccesoAlVenue))
        conPorLigar({ porLigar }, antesDeLlegar = { porLigar = false })
            .newCall(Request.Builder().url(server.url("/")).build()).execute().close()
        assertNull(errorNotifier.forbiddenError.value)
    }

    @Test
    fun `D4 - control - con la sucursal ya ligada el mismo 403 abre la ventana como hoy`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody(sinAccesoAlVenue))
        conPorLigar({ false }).newCall(Request.Builder().url(server.url("/")).build()).execute().close()
        assertEquals("No tienes permiso", errorNotifier.forbiddenError.value?.titulo)
    }

    @Test
    fun `D4 - control - por ligar, otro rechazo del SERVIDOR sigue abriendo la ventana`() {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":"Forbidden","message":"Permission 'orders:create' required","required":"orders:create"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"success":false,"message":"No tienes acceso a este establecimiento"}"""))
        val cliente = conPorLigar({ true })
        cliente.newCall(Request.Builder().url(server.url("/")).build()).execute().close()
        assertNotNull(errorNotifier.forbiddenError.value)
        errorNotifier.clear()
        cliente.newCall(Request.Builder().url(server.url("/")).build()).execute().close()
        assertNotNull(errorNotifier.forbiddenError.value)
    }
}
