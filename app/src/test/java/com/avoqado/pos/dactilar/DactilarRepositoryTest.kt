package com.avoqado.pos.dactilar

import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.di.NetworkModule
import com.avoqado.pos.dactilar.RespuestaDactilar.Bien
import com.avoqado.pos.dactilar.RespuestaDactilar.Rechazo
import com.avoqado.pos.dactilar.RespuestaDactilar.SinPermiso
import com.avoqado.pos.dactilar.RespuestaDactilar.SinRed
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Un «SERVIDOR» de prueba que contesta en orden lo que se le encole; cada respuesta puede hacer algo antes de salir (lo que pasa en la
 * caja mientras la petición viaja). Lo que llegó se lee con [MockWebServer.takeRequest].
 */
internal class ServidorDeHuellas {
    val servidor = MockWebServer()
    private val respuestas = LinkedBlockingQueue<(RecordedRequest) -> MockResponse>()

    init {
        servidor.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                respuestas.poll(10, TimeUnit.SECONDS)?.invoke(request) ?: MockResponse().setResponseCode(599)
        }
        servidor.start()
    }

    fun contesta(respuesta: MockResponse) = contesta { respuesta }

    fun contesta(antes: (RecordedRequest) -> MockResponse) {
        respuestas += antes
    }

    fun pedido(): RecordedRequest = requireNotNull(servidor.takeRequest(5, TimeUnit.SECONDS)) { "no llegó ninguna petición" }

    /** La API real (Retrofit con el Json de la app) con el interceptor de permisos real; [plazoSeg] es el tiempo de lectura. */
    fun api(coordinador: ManagerOverrideCoordinator = mockk(relaxed = true), plazoSeg: Long = 2): ApiService {
        val cliente = OkHttpClient.Builder()
            .addInterceptor(ForbiddenInterceptor(ErrorNotifier(), coordinador))
            .readTimeout(plazoSeg, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        return Retrofit.Builder()
            .baseUrl(servidor.url("/api/v1/"))
            .client(cliente)
            .addConverterFactory(NetworkModule.provideJson().asConverterFactory("application/json".toMediaType()))
            .build()
            .create(ApiService::class.java)
    }

    fun apagar() = servidor.shutdown()

    companion object {
        fun bien(json: String, codigo: Int = 200) = MockResponse().setResponseCode(codigo).setBody(json)

        fun rechazo(code: String, mensaje: String, codigo: Int = 422) =
            MockResponse().setResponseCode(codigo).setBody("""{"message":"$mensaje","code":"$code"}""")

        const val APARATO = "Esta caja no tiene activado el lector de huellas."
        const val NO_DISPONIBLE = "Por ahora no se pueden registrar huellas. Usa tu PIN."
    }
}

/** La caja habla con el SERVIDOR para activarse, repartir, registrar y quitar huellas (hz:45c542ef:D1). */
class DactilarRepositoryTest {
    private val s = ServidorDeHuellas()
    private val coordinador = mockk<ManagerOverrideCoordinator>(relaxed = true)
    private val almacen = AlmacenEnMemoria()
    /** La sucursal de la sesión: cambiarla es cambiar de sucursal. */
    @Volatile private var sesion = "v1"
    private val repo = DactilarRepository(s.api(coordinador), almacen) { sesion }
    private val v1 = "v1"
    private val permiso = PermisoDeHuella(version = "2026-12-04", texto = "Para entrar con tu huella…", sha256 = "a".repeat(64))

    @After
    fun apagar() = s.apagar()

    private fun activada(venueId: String = v1, secreto: String = "secreto-1") = almacen.escribir(LlavesDactilares.caja(venueId), secreto)

    private fun json(pedido: RecordedRequest) = Json.parseToJsonElement(pedido.body.readUtf8()).jsonObject

    // -- cómo se lee lo que contesta --

    @Test fun `un 5xx sin code, un HUELLA_REINTENTA, un tiempo agotado o la conexión cortada es SinRed`() = runBlocking {
        activada()
        s.contesta(MockResponse().setResponseCode(500).setBody("<html>Bad gateway</html>"))
        assertEquals(SinRed, repo.huellas(v1, 0))

        s.contesta(ServidorDeHuellas.rechazo("HUELLA_REINTENTA", "No se pudo guardar. Intenta otra vez.", 503))
        assertEquals("se reintenta como sin red: con la misma llave es seguro", SinRed, repo.guardarAlta(v1, "llave", listOf("AQ=="), 0))

        s.contesta(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals("no se sabe si llegó", SinRed, repo.quitar(v1, "sv-1", "rev-1", null))

        s.contesta(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(SinRed, repo.personas(v1, null, 1))

        s.contesta(ServidorDeHuellas.bien("esto no es json"))
        assertEquals("un 2xx que no se entiende tampoco es un rechazo", SinRed, repo.permiso(v1, "sv-1"))
    }

    @Test fun `un 403 es SinPermiso y no abre el teclado del gerente por su cuenta`() = runBlocking {
        activada()
        s.contesta(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":"Forbidden","message":"No tienes permiso","required":"teams:update","overridable":true}"""),
        )
        assertEquals(SinPermiso, repo.activarCaja(v1, null))
        verify(exactly = 0) { coordinador.awaitToken(any(), any(), any()) }

        s.contesta(MockResponse().setResponseCode(403).setBody("<html>Attention Required! | Cloudflare</html>"))
        assertEquals("el 403 de un intermediario no habla de permisos", SinRed, repo.empezarAlta(v1, "sv-1", "1234", permiso, "tok"))
    }

    @Test fun `un rechazo del SERVIDOR trae su code y su message tal cual`() = runBlocking {
        activada()
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_PIN_DE_LA_PERSONA", "Ese no es el PIN de Persona Uno."))
        assertEquals(
            Rechazo("HUELLA_PIN_DE_LA_PERSONA", "Ese no es el PIN de Persona Uno."),
            repo.empezarAlta(v1, "sv-1", "9999", permiso, "tok"),
        )

        s.contesta(MockResponse().setResponseCode(404).setBody("""{"message":"No se encontró a esa persona."}"""))
        assertEquals(Rechazo("HTTP_404", "No se encontró a esa persona."), repo.permiso(v1, "sv-x"))
        assertEquals("un rechazo cualquiera no toca lo guardado", "secreto-1", almacen.leer(LlavesDactilares.caja(v1)))
    }

    // -- lo que manda --

    @Test fun `guardarAlta se rinde rapido con el SERVIDOR colgado aunque el cliente espere 30 s`() = runBlocking {
        // Sesión del dedo (9-dic, paso 9): «Guardando…» esperó ~30 s. Como la ruta del dinero: 15 s en total y «Reintentar» (la misma
        // llave: el SERVIDOR contesta lo guardado si ya llegó).
        assertEquals(15_000L, DactilarRepository.PLAZO_DE_GUARDAR_MS)
        val corto = DactilarRepository(s.api(coordinador, plazoSeg = 30), almacen, plazoDeGuardarMs = 500) { sesion }
        activada()
        s.contesta(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val desde = System.nanoTime()
        val r = corto.guardarAlta(v1, "llave", listOf("AQ=="), 0)
        val tardo = (System.nanoTime() - desde) / 1_000_000

        assertEquals(SinRed, r)
        assertTrue("se rindió a los $tardo ms", tardo < 3_000)
        assertEquals("salió una vez", "/api/v1/mobile/venues/v1/dactilar/altas/guardar", s.pedido().path)
    }

    @Test fun `guardarAlta manda la llave y las plantillas tal cual`() = runBlocking {
        activada()
        s.contesta(
            ServidorDeHuellas.bien("""{"staffVenueId":"sv-1","staffId":"st-1","revision":"rev-1","cambio":1,"version":7,"yaEstaba":true}"""),
        )

        val r = repo.guardarAlta(v1, "llave-sellada", listOf("AAEC", "AwQF"), versionComparada = 6)

        assertEquals(Bien(AltaGuardada("sv-1", "st-1", "rev-1", cambio = 1, version = 7, yaEstaba = true)), r)
        val pedido = s.pedido()
        assertEquals("POST", pedido.method)
        assertEquals("/api/v1/mobile/venues/v1/dactilar/altas/guardar", pedido.path)
        assertEquals("secreto-1", pedido.getHeader(DactilarRepository.ENCABEZADO_CAJA))
        val cuerpo = json(pedido)
        assertEquals("llave-sellada", cuerpo["llave"]!!.jsonPrimitive.content)
        assertEquals(ParametrosDactilares.FORMATO, cuerpo["formato"]!!.jsonPrimitive.content)
        assertEquals(listOf("AAEC", "AwQF"), cuerpo["plantillas"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(6, cuerpo["versionComparada"]!!.jsonPrimitive.int)
        assertEquals(setOf("llave", "formato", "plantillas", "versionComparada"), cuerpo.keys)
    }

    @Test fun `las siete rutas, con el secreto de la caja en todas menos al activar`() = runBlocking {
        activada(secreto = "secreto-1")
        s.contesta(ServidorDeHuellas.bien("""{"activadaAt":"2026-12-07T10:00:00.000Z","secreto":"secreto-2"}"""))
        s.contesta(ServidorDeHuellas.bien("""{"version":"2026-12-04","texto":"Aviso","sha256":"${"a".repeat(64)}"}"""))
        s.contesta(ServidorDeHuellas.bien("""{"llave":"L","revision":"rev-9","venceAt":"2026-12-07T10:10:00.000Z","version":3}""", 201))
        s.contesta(ServidorDeHuellas.bien("""{"version":3,"sinCambios":true}"""))
        s.contesta(ServidorDeHuellas.bien("""{"personas":[{"staffVenueId":"sv-1","nombre":"Persona Uno","rol":"CASHIER","tieneHuella":false,"revision":null}],"total":1,"pagina":2}"""))
        s.contesta(ServidorDeHuellas.bien("""{"quitada":false,"motivo":"cambio"}"""))

        assertEquals(Bien(Unit), repo.activarCaja(v1, "tok-activar"))
        val activar = s.pedido()
        assertEquals("POST /api/v1/mobile/venues/v1/dactilar/caja", "${activar.method} ${activar.path}")
        assertNull("al activar todavía no hay secreto que mandar", activar.getHeader(DactilarRepository.ENCABEZADO_CAJA))
        assertEquals("tok-activar", activar.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertEquals("1", activar.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))

        assertEquals(Bien(permiso.copy(texto = "Aviso")), repo.permiso(v1, "sv-1"))
        val delPermiso = s.pedido()
        assertEquals("GET /api/v1/mobile/venues/v1/dactilar/permiso?staffVenueId=sv-1", "${delPermiso.method} ${delPermiso.path}")

        assertEquals(Bien(AltaEmpezada("L", "rev-9", "2026-12-07T10:10:00.000Z", 3)), repo.empezarAlta(v1, "sv-1", "1234", permiso, null))
        val empezar = s.pedido()
        assertEquals("POST /api/v1/mobile/venues/v1/dactilar/altas", "${empezar.method} ${empezar.path}")
        assertNull("sin autorización no se manda el encabezado", empezar.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        val cuerpo = json(empezar)
        assertEquals("sv-1", cuerpo["staffVenueId"]!!.jsonPrimitive.content)
        assertEquals("1234", cuerpo["pinDeLaPersona"]!!.jsonPrimitive.content)
        assertEquals("la versión y la huella del aviso que se enseñó", "2026-12-04", cuerpo["consentimientoVersion"]!!.jsonPrimitive.content)
        assertEquals("a".repeat(64), cuerpo["consentimientoSha256"]!!.jsonPrimitive.content)

        assertEquals(Bien(ListaDeHuellas(version = 3, sinCambios = true)), repo.huellas(v1, 3))
        val lista = s.pedido()
        assertEquals("GET /api/v1/mobile/venues/v1/dactilar?version=3", "${lista.method} ${lista.path}")

        val pagina = repo.personas(v1, "Persona", 2)
        assertEquals(Bien(PaginaDePersonas(listOf(PersonaParaRegistrar("sv-1", "Persona Uno", "CASHIER", false, null)), 1, 2)), pagina)
        val personas = s.pedido()
        assertEquals("GET /api/v1/mobile/venues/v1/dactilar/personas?buscar=Persona&pagina=2", "${personas.method} ${personas.path}")

        assertEquals(Bien(Quitada(quitada = false, motivo = "cambio")), repo.quitar(v1, "sv-1", "rev-1", "tok-quitar"))
        val quitar = s.pedido()
        assertEquals("DELETE /api/v1/mobile/venues/v1/dactilar/sv-1?revision=rev-1", "${quitar.method} ${quitar.path}")
        assertEquals("tok-quitar", quitar.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))

        listOf(delPermiso, empezar, lista, personas, quitar).forEach {
            assertEquals("${it.path} lleva el secreto nuevo", "secreto-2", it.getHeader(DactilarRepository.ENCABEZADO_CAJA))
            assertEquals("${it.path} presenta su propio error", "1", it.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        }
    }

    // -- activar --

    @Test fun `activar guarda el secreto y la caja queda Activada`() = runBlocking {
        assertEquals(EstadoDeLaCaja.Desconocida, repo.caja.value)
        s.contesta(ServidorDeHuellas.bien("""{"activadaAt":"2026-12-07T10:00:00.000Z","secreto":"nuevo"}"""))

        assertEquals(Bien(Unit), repo.activarCaja(v1, "tok"))

        assertEquals("nuevo", almacen.leer(LlavesDactilares.caja(v1)))
        assertEquals(EstadoDeLaCaja.Activada, repo.caja.value)
    }

    @Test fun `dos activaciones van de una en una y queda el secreto que el SERVIDOR dio al último`() = runBlocking {
        // Codex windows r1 #8: con dos «Activar» en vuelo (dos aperturas de la página), la respuesta de la primera llegaba después y
        // pisaba el secreto de la segunda, que es el único que el SERVIDOR reconoce.
        val soltarLaPrimera = CountDownLatch(1)
        s.contesta {
            soltarLaPrimera.await(5, TimeUnit.SECONDS)
            ServidorDeHuellas.bien("""{"activadaAt":"2026-12-07T10:00:00.000Z","secreto":"primero"}""")
        }
        s.contesta(ServidorDeHuellas.bien("""{"activadaAt":"2026-12-07T10:00:01.000Z","secreto":"segundo"}"""))

        val primera = async(Dispatchers.IO) { repo.activarCaja(v1, "tok-1") }
        s.pedido()
        val segunda = async(Dispatchers.IO) { repo.activarCaja(v1, "tok-2") }
        val dosEnVuelo = withTimeoutOrNull(1_000) { while (s.servidor.requestCount < 2) delay(10) } != null
        soltarLaPrimera.countDown()

        assertFalse("nunca dos activaciones en vuelo", dosEnVuelo)
        assertEquals(Bien(Unit), primera.await())
        assertEquals(Bien(Unit), segunda.await())
        assertEquals("segundo", almacen.leer(LlavesDactilares.caja(v1)))
    }

    @Test fun `si se cancela quien activa a media petición, el secreto que dio el SERVIDOR queda guardado`() = runBlocking {
        // Re-revisión (ola E): el GERENTE sale de la página con «Activar» en vuelo; el SERVIDOR ya emitió el secreto nuevo (el anterior
        // dejó de valer) y la caja lo perdía: el siguiente sondeo traía HUELLA_APARATO.
        val soltar = CountDownLatch(1)
        s.contesta {
            soltar.await(5, TimeUnit.SECONDS)
            ServidorDeHuellas.bien("""{"activadaAt":"2026-12-07T10:00:00.000Z","secreto":"nuevo"}""")
        }
        val pagina = launch(Dispatchers.IO) { repo.activarCaja(v1, "tok") }
        s.pedido()   // ya salió

        pagina.cancel()   // se destruyó la página
        soltar.countDown()
        pagina.join()

        assertEquals("nuevo", almacen.leer(LlavesDactilares.caja(v1)))
        assertEquals(EstadoDeLaCaja.Activada, repo.caja.value)
        // Y el candado de las activaciones quedó libre.
        s.contesta(ServidorDeHuellas.bien("""{"activadaAt":"2026-12-07T10:00:01.000Z","secreto":"otro"}"""))
        assertEquals(Bien(Unit), withTimeoutOrNull(5_000) { repo.activarCaja(v1, "tok-2") })
        assertEquals("otro", almacen.leer(LlavesDactilares.caja(v1)))
    }

    @Test fun `activar sin poder guardar el secreto lo dice, y con el almacén sin abrir ni se pide`() = runBlocking {
        repo.revisarCaja(v1)
        almacen.guarda = false
        s.contesta(ServidorDeHuellas.bien("""{"activadaAt":"2026-12-07T10:00:00.000Z","secreto":"nuevo"}"""))

        assertEquals(DactilarRepository.NO_SE_PUDO_GUARDAR, repo.activarCaja(v1, "tok"))
        assertEquals(EstadoDeLaCaja.SinActivar, repo.caja.value)
        s.pedido()

        almacen.abierto = false
        assertEquals(DactilarRepository.NO_SE_PUDO_GUARDAR, repo.activarCaja(v1, "tok"))
        assertNull("no se pidió otro secreto que tampoco se podría guardar", s.servidor.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    // -- rechazos de la caja --

    @Test fun `HUELLA_APARATO borra lista, cajita y el secreto de esa sucursal`() = runBlocking {
        activada(v1, "s1")
        activada("v2", "s2")
        almacen.escribir(LlavesDactilares.lista(v1), "lista")
        almacen.escribir(LlavesDactilares.pines(v1), "pines")
        repo.revisarCaja(v1)
        assertEquals(EstadoDeLaCaja.Activada, repo.caja.value)
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_APARATO", ServidorDeHuellas.APARATO))

        assertEquals(Rechazo("HUELLA_APARATO", ServidorDeHuellas.APARATO), repo.huellas(v1, 3))

        assertNull(almacen.leer(LlavesDactilares.lista(v1)))
        assertNull(almacen.leer(LlavesDactilares.pines(v1)))
        assertNull("el secreto que el SERVIDOR ya no reconoce", almacen.leer(LlavesDactilares.caja(v1)))
        assertEquals("el de la otra sucursal no", "s2", almacen.leer(LlavesDactilares.caja("v2")))
        assertEquals(EstadoDeLaCaja.SinActivar, repo.caja.value)
    }

    @Test fun `HUELLA_APARATO tardío no borra un secreto nuevo`() = runBlocking {
        activada(v1, "viejo")
        s.contesta {
            almacen.escribir(LlavesDactilares.caja(v1), "nuevo")   // mientras viajaba, un gerente volvió a activar la caja
            ServidorDeHuellas.rechazo("HUELLA_APARATO", ServidorDeHuellas.APARATO)
        }

        repo.huellas(v1, 0)

        assertEquals("nuevo", almacen.leer(LlavesDactilares.caja(v1)))
        assertEquals(EstadoDeLaCaja.Activada, repo.caja.value)
    }

    @Test fun `HUELLA_APARATO tardío de otra sucursal no vacía la nueva`() = runBlocking {
        activada(v1, "s1")
        s.contesta {
            almacen.vaciar()   // mientras viajaba se cambió de sucursal: la caja ya bajó la lista de la otra
            almacen.escribir(LlavesDactilares.lista("v2"), "lista de v2")
            ServidorDeHuellas.rechazo("HUELLA_APARATO", ServidorDeHuellas.APARATO)
        }

        assertTrue(repo.huellas(v1, 0) is Rechazo)

        assertEquals("lista de v2", almacen.leer(LlavesDactilares.lista("v2")))
        assertEquals("ni se borra un secreto con un rechazo de otra época", "s1", almacen.leer(LlavesDactilares.caja(v1)))
    }

    @Test fun `un rechazo de la sucursal anterior que salió después de cambiar no vacía la nueva ni cambia la caja`() = runBlocking {
        // Codex windows r1 #4: el sondeo de la anterior pregunta DESPUÉS de vaciar y de cambiar de sucursal: ya con la época nueva.
        activada(v1, "s1")
        activada("v2", "s2")
        sesion = "v2"
        almacen.vaciar()
        almacen.escribir(LlavesDactilares.lista("v2"), "lista de v2")
        repo.revisarCaja("v2")
        assertEquals(EstadoDeLaCaja.Activada, repo.caja.value)
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_APARATO", ServidorDeHuellas.APARATO))
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_NO_DISPONIBLE", ServidorDeHuellas.NO_DISPONIBLE))

        assertTrue(repo.huellas(v1, 0) is Rechazo)
        assertTrue(repo.huellas(v1, 0) is Rechazo)

        assertEquals("lista de v2", almacen.leer(LlavesDactilares.lista("v2")))
        assertEquals(EstadoDeLaCaja.Activada, repo.caja.value)
    }

    @Test fun `HUELLA_APARATO de una petición que salió con el almacén sin abrir no borra nada`() = runBlocking {
        activada(v1, "s1")
        almacen.escribir(LlavesDactilares.lista(v1), "lista")
        almacen.abierto = false
        s.contesta { almacen.abierto = true; ServidorDeHuellas.rechazo("HUELLA_APARATO", ServidorDeHuellas.APARATO) }

        repo.huellas(v1, 0)

        assertEquals("lista", almacen.leer(LlavesDactilares.lista(v1)))
        assertEquals("s1", almacen.leer(LlavesDactilares.caja(v1)))
    }

    @Test fun `HUELLA_NO_DISPONIBLE conserva el secreto, vacía lista y cajita, y la caja queda NoDisponible hasta un 2xx`() = runBlocking {
        activada(v1, "s1")
        almacen.escribir(LlavesDactilares.lista(v1), "lista")
        almacen.escribir(LlavesDactilares.pines(v1), "pines")
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_NO_DISPONIBLE", ServidorDeHuellas.NO_DISPONIBLE))

        assertEquals(Rechazo("HUELLA_NO_DISPONIBLE", ServidorDeHuellas.NO_DISPONIBLE), repo.huellas(v1, 3))

        assertNull(almacen.leer(LlavesDactilares.lista(v1)))
        assertNull(almacen.leer(LlavesDactilares.pines(v1)))
        assertEquals("la activación vive en el SERVIDOR: el secreto se queda", "s1", almacen.leer(LlavesDactilares.caja(v1)))
        assertEquals(EstadoDeLaCaja.NoDisponible, repo.caja.value)
        repo.revisarCaja(v1)
        assertEquals("sigue NoDisponible aunque haya secreto", EstadoDeLaCaja.NoDisponible, repo.caja.value)

        s.contesta(ServidorDeHuellas.bien("""{"version":0,"sinCambios":true}"""))
        repo.huellas(v1, 0)
        assertEquals("volvió la llave del SERVIDOR: la caja sigue activada sola", EstadoDeLaCaja.Activada, repo.caja.value)
    }

    @Test fun `HUELLA_APARATO tras un HUELLA_NO_DISPONIBLE deja la caja SinActivar y se puede activar otra vez`() = runBlocking {
        activada(v1, "s1")
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_NO_DISPONIBLE", ServidorDeHuellas.NO_DISPONIBLE))
        repo.huellas(v1, 0)
        assertEquals(EstadoDeLaCaja.NoDisponible, repo.caja.value)
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_APARATO", ServidorDeHuellas.APARATO))

        repo.huellas(v1, 0)

        assertEquals(EstadoDeLaCaja.SinActivar, repo.caja.value)
        repo.revisarCaja(v1)
        assertEquals("ya no se queda en NoDisponible: la página ofrece «Activar en esta caja»", EstadoDeLaCaja.SinActivar, repo.caja.value)
    }

    @Test fun `al arrancar, una caja con secreto está Activada aun sin red y una sin secreto SinActivar`() {
        repo.revisarCaja(v1)
        assertEquals(EstadoDeLaCaja.SinActivar, repo.caja.value)
        assertFalse(repo.estaActivada(v1))

        activada(v1)
        repo.revisarCaja(v1)
        assertEquals(EstadoDeLaCaja.Activada, repo.caja.value)
        assertTrue(repo.estaActivada(v1))

        almacen.abierto = false
        repo.revisarCaja("v2")
        assertEquals("con el almacén sin abrir no se sabe: no cambia", EstadoDeLaCaja.Activada, repo.caja.value)
    }

    // -- ola C (hz:45c542ef:D1) --

    @Test fun `HUELLA_SESION o un 422 que la caja no conoce no vacían, no borran el secreto ni cambian la caja`() = runBlocking {
        // Codex windows r2 #3: el SERVIDOR rechaza la SESIÓN (es de otra sucursal), no la activación de ESTA caja: «ahora no», como sin red.
        activada(v1, "s1")
        almacen.escribir(LlavesDactilares.lista(v1), "lista")
        almacen.escribir(LlavesDactilares.pines(v1), "pines")
        repo.revisarCaja(v1)
        val sesion = "Esta sesión es de otra sucursal: vuelve a entrar."
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_SESION", sesion))
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_ALGO_NUEVO", "Algo que esta caja todavía no conoce."))
        s.contesta(MockResponse().setResponseCode(422).setBody("""{"message":"Sin code."}"""))
        s.contesta(ServidorDeHuellas.rechazo("HUELLA_SESION", sesion))

        assertEquals("la lista", Rechazo("HUELLA_SESION", sesion), repo.huellas(v1, 3))
        assertTrue(repo.huellas(v1, 3) is Rechazo)
        assertTrue(repo.huellas(v1, 3) is Rechazo)
        assertEquals("activar", Rechazo("HUELLA_SESION", sesion), repo.activarCaja(v1, null))
        repo.revisarCaja(v1)

        assertEquals("lista", almacen.leer(LlavesDactilares.lista(v1)))
        assertEquals("pines", almacen.leer(LlavesDactilares.pines(v1)))
        assertEquals("s1", almacen.leer(LlavesDactilares.caja(v1)))
        assertEquals(0L, almacen.epoca())
        assertEquals(EstadoDeLaCaja.Activada, repo.caja.value)
    }

    @Test fun `Activar termina un vaciado que no llegó al disco y guarda el secreto`() = runBlocking {
        // Codex windows r2 #4: el archivo estaba ocupado al vaciar y ya no; «Activar» decía «No pude guardar…» hasta reiniciar.
        val p = PreferenciasFalsas().apply { restauraAlFallar = true }
        val cifrado = AlmacenDactilarCifrado { p.prefs }
        cifrado.escribir(LlavesDactilares.lista(v1), "lista vieja")
        p.commitFalla = true
        cifrado.vaciar()
        assertFalse(cifrado.disponible)
        p.commitFalla = false   // el disco ya contesta
        val conElDisco = DactilarRepository(s.api(coordinador), cifrado) { sesion }
        s.contesta(ServidorDeHuellas.bien("""{"activadaAt":"2026-12-07T10:00:00.000Z","secreto":"nuevo"}"""))

        assertEquals(Bien(Unit), conElDisco.activarCaja(v1, "tok"))

        assertEquals("nuevo", cifrado.leer(LlavesDactilares.caja(v1)))
        assertNull("lo viejo se fue con el vaciado", cifrado.leer(LlavesDactilares.lista(v1)))
        assertEquals(EstadoDeLaCaja.Activada, conElDisco.caja.value)
    }

    // -- nada sale por un log --

    @Test fun `los cuerpos y respuestas con PIN, llave, plantillas o secreto no los imprimen`() {
        val textos = listOf(
            EmpezarAltaBody("sv-1", "4321", "2026-12-04", "b".repeat(64)).toString(),
            GuardarAltaBody("LLAVE-SECRETA", ParametrosDactilares.FORMATO, listOf("PLANTILLA-1"), 3).toString(),
            AltaEmpezada("LLAVE-SECRETA", "rev-1", "2026-12-07T10:10:00.000Z", 3).toString(),
            CajaActivada("2026-12-07T10:00:00.000Z", "SECRETO-DE-LA-CAJA").toString(),
        )
        textos.forEach { texto ->
            listOf("4321", "LLAVE-SECRETA", "PLANTILLA-1", "SECRETO-DE-LA-CAJA").forEach { assertFalse(texto, it in texto) }
        }
    }
}
