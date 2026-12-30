package com.avoqado.pos.timeclock

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.RendirseRapido
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.timeclock.data.ChecadaPendienteEntity
import com.avoqado.pos.timeclock.data.ChecadaRegistrada
import com.avoqado.pos.timeclock.data.ColaDeChecadas
import com.avoqado.pos.timeclock.data.ESPERA_30_SEGUNDOS
import com.avoqado.pos.timeclock.data.ErrorDelServidor
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import com.avoqado.pos.timeclock.data.NO_TE_CONOCE_SIN_INTERNET
import com.avoqado.pos.timeclock.data.PersonaRecordada
import com.avoqado.pos.timeclock.data.Reconocido
import com.avoqado.pos.timeclock.data.SinRespuesta
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.timeclock.data.TipoDeChecada
import com.avoqado.pos.timeclock.data.TransporteDeChecadas
import com.avoqado.pos.timeclock.data.TransporteHttpDeChecadas
import com.avoqado.pos.timeclock.data.TurnoRecordado
import com.avoqado.pos.timeclock.data.turnoAcabado
import com.avoqado.pos.timeclock.data.model.StaffData
import com.avoqado.pos.timeclock.presentation.ofreceRegreso
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Identificarse y checar cuando no hay internet (hz:45c542ef:D4): la caja reconoce a quien ya puso su PIN aquí, con lo último que dijo el
 * SERVIDOR más lo que checó después; y guarda la checada antes de mandarla.
 */
class ChecadorSinInternetTest {
    /** Con la fila vacía contesta otra vez lo último; [alPreguntar] corre una vez, con la pregunta ya en el SERVIDOR. */
    private var ultima = MockResponse().setResponseCode(500)
    private var alPreguntar: (() -> Unit)? = null
    private val server = MockWebServer().apply {
        dispatcher = object : QueueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val respuesta = (if (responseQueue.isEmpty()) ultima else super.dispatch(request)).leidaAhora()
                alPreguntar?.let { alPreguntar = null; it() }
                return respuesta
            }
        }
        start()
    }
    /** Cuándo «leyó» el SERVIDOR cada respuesta: su reloj, y se numeran al contestar, en las dos rutas. */
    private val leidas = java.util.concurrent.atomic.AtomicLong()
    private fun leidoEn() = (ahora.toEpochMilli() + relojAtrasadoMs) * 1_000 + leidas.incrementAndGet()
    /** Cuánto va atrás el reloj de esta caja contra el del SERVIDOR. */
    private var relojAtrasadoMs = 0L
    private fun MockResponse.leidaAhora(): MockResponse {
        val cuerpo = getBody()?.readUtf8() ?: return this
        return if (""""firma":""" in cuerpo) clone().setBody(cuerpo.replaceFirst("{", """{"leidoEn":${leidoEn()},""")) else this
    }

    /** Cómo quedó la persona, como lo manda el SERVIDOR con cada checada (hz:47a60776:D7). Sin [turno]: ya no está adentro. [marca]: su última de descanso. */
    private fun quedo(turno: String? = null, llave: String? = null, descanso: String? = null, desde: String = "2026-12-25T15:00:00.000Z", marca: String? = null): String {
        fun texto(x: String?) = x?.let { "\"$it\"" }
        val suyo = turno?.let { """{"timeEntryId":"$it","clockInTime":"$desde","llaveEntrada":${texto(llave)},"descanso":${texto(descanso)},"marcaDeDescanso":${texto(marca ?: descanso?.let { ahora.toString() })}}""" }
        return """"ahora":{"turno":$suyo,"leidoEn":${leidoEn()}}"""
    }
    private fun subio(quedo: String, turno: String? = "te-1") =
        RespuestaHttp(201, """{${turno?.let { """"timeEntryId":"$it",""" }.orEmpty()}"guardado":true,$quedo}""")
    private fun rechaza(codigo: String, quedo: String) = RespuestaHttp(409, """{"message":"No se pudo.","code":"$codigo","details":{$quedo}}""")

    private fun identify(respuesta: MockResponse) { ultima = respuesta; server.enqueue(respuesta) }
    private var hayRed = true
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        if (!hayRed) throw IOException("Failed to connect to /10.0.0.1:3000")
        val original = chain.request()
        chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath)).build())
    }.build()
    private val memoria = MemoriaDelChecador(AlmacenEnMemoria())
    private val dao = ChecadasSobreSqlite()
    private var contesta: (ChecadaPendienteEntity) -> RespuestaHttp = { RespuestaHttp(0, "") }
    private val cola = ColaDeChecadas(
        dao,
        object : TransporteDeChecadas {
            override suspend fun enviar(fila: ChecadaPendienteEntity, foto: ByteArray?, edadMs: Long?, conPrisa: Boolean) = contesta(fila)
        },
        memoria,
        mockk<ConnectivityMonitor> {
            every { isConnected } returns MutableStateFlow(false)
            every { isServerReachable } returns MutableStateFlow(false)
        },
    )
    private var ahora = Instant.parse("2026-12-25T18:00:00Z")   // 12:00 en México
    private var sucursal = "venue-1"
    private val repo = TimeEntryRepository(mockk<SecureStorage> { every { venueId } answers { sucursal } }, client, memoria, cola).apply {
        reloj = { ahora.toEpochMilli() }
    }

    init {
        memoria.ahora = { ahora.toEpochMilli() }
        cola.reloj = { ahora.toEpochMilli() }
    }

    @After fun apagar() = server.shutdown()

    private fun contestaIdentify(turno: String? = null, desde: String = "2026-12-25T15:00:00.000Z", descanso: Boolean = false, firma: String? = "firma-ana", llave: String? = null, yaAcabo: String? = null, quien: String = "ana", marca: String? = null) =
        identify(MockResponse().setBody(
            """{"success":true,"staff":{"id":"$quien","firstName":"Ana","lastName":"Ruiz","role":"WAITER","roleDisplayName":"Mesera"},"requireClockInPhoto":true,
               "currentEntry":${turno?.let { """{"id":"$it","status":"CLOCKED_IN","isOnBreak":$descanso,"clockInTime":"$desde","activeBreak":${if (descanso) """{"id":"b-1"}""" else null},"llaveEntrada":${llave?.let { "\"$it\"" }},"marcaDeDescanso":${marca?.let { "\"$it\"" }}}""" }},
               "lastEntry":${yaAcabo?.let { """{"id":"te-1","clockInTime":"$desde","clockOutTime":"$desde","llaveEntrada":"$it"}""" }}
               ${firma?.let { ""","firma":"$it"""" }.orEmpty()}}""",
        ))
    private fun rechazaIdentify(status: Int, code: String? = null, mensaje: String = "PIN inválido") = identify(
        MockResponse().setResponseCode(status).setBody("""{"success":false,"message":"$mensaje"${code?.let { ""","code":"$it"""" }.orEmpty()}}"""),
    )
    private suspend fun identificada(pin: String = PIN) = repo.identifyStaff(pin).getOrThrow()

    // MARK: - Identificarse

    @Test fun `sin internet reconoce a quien ya puso su PIN aqui, con su ultimo turno`() = runBlocking {
        contestaIdentify(turno = "te-1", descanso = true)
        val conInternet = identificada()
        assertFalse(conInternet.sinInternet)
        assertEquals("firma-ana", conInternet.firma)
        assertNotNull("Con 5 s para conectar, no 30: hay alguien enfrente", server.takeRequest().getHeader(RendirseRapido.HEADER))

        hayRed = false
        val sinInternet = identificada()
        assertEquals(
            StaffData(
                id = "ana", name = "Ana Ruiz", role = "WAITER", roleDisplayName = "Mesera", clockedIn = true, onBreak = true,
                clockInTime = "2026-12-25T15:00:00.000Z", requireClockInPhoto = true, entryId = "te-1", firma = "firma-ana", descanso = "b-1",
                sinInternet = true,
            ),
            sinInternet,
        )
    }

    @Test fun `quien nunca ha puesto su PIN aqui no puede, y se lo dice`() = runBlocking {
        hayRed = false
        val error = repo.identifyStaff(PIN).exceptionOrNull()
        assertTrue(error is SinRespuesta)
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, error?.message)
    }

    @Test fun `un SERVIDOR que truena, o un portal del WiFi, cuentan como sin internet`() = runBlocking {
        contestaIdentify()
        identificada()
        rechazaIdentify(503, mensaje = "Mantenimiento")
        assertTrue(identificada().sinInternet)
        server.enqueue(MockResponse().setBody("<html>Acepta los términos</html>"))
        assertTrue(identificada().sinInternet)
    }

    @Test fun `un PIN que el SERVIDOR rechaza deja de servir sin internet, y otros rechazos no lo tocan`() = runBlocking {
        contestaIdentify()
        identificada()
        rechazaIdentify(429, mensaje = "Demasiados intentos")
        rechazaIdentify(403, "ATTENDANCE_DISABLED", "Apagada")
        repeat(2) { assertTrue(repo.identifyStaff(PIN).exceptionOrNull() is ErrorDelServidor) }
        assertTrue(memoria.buscar("venue-1", PIN) is Reconocido.Es)

        rechazaIdentify(401)
        repo.identifyStaff(PIN)
        assertEquals(Reconocido.NoLoConoce, memoria.buscar("venue-1", PIN))

        contestaIdentify()
        identificada()
        rechazaIdentify(409, "HUELLA_PIN_VIEJO", "Escribe tu PIN")
        repo.identifyStaff(PIN)
        assertEquals(Reconocido.NoLoConoce, memoria.buscar("venue-1", PIN))
    }

    /** Cerró la hoja antes de que contestara. En eso el gerente le dio ese PIN a Laura, que se identificó aquí. */
    @Test fun `el rechazo atrasado de un PIN no olvida a quien se identifico despues con el (Codex r5 #4)`() = runBlocking {
        val pregunto = CountDownLatch(1)
        val llega = CountDownLatch(1)
        rechazaIdentify(401)
        alPreguntar = { pregunto.countDown(); llega.await() }
        val laAtrasada = async(Dispatchers.IO) { repo.identifyStaff(PIN) }
        withContext(Dispatchers.IO) { pregunto.await() }

        contestaIdentify(turno = "te-2", quien = "laura")
        identificada()
        llega.countDown()
        assertTrue(laAtrasada.await().exceptionOrNull() is ErrorDelServidor)
        hayRed = false
        assertEquals("laura" to "te-2", identificada().run { id to entryId })
    }

    /** Al revés: la que llega tarde es la respuesta de cuando ese PIN todavía era de ella. */
    @Test fun `un PIN que ya le rechazaron no vuelve a servir porque llegue una respuesta anterior`() = runBlocking {
        contestaIdentify(quien = "beto")
        identificada("1357")
        val pregunto = CountDownLatch(1)
        val llega = CountDownLatch(1)
        contestaIdentify()
        alPreguntar = { pregunto.countDown(); llega.await() }
        val laAtrasada = async(Dispatchers.IO) { identificada() }
        withContext(Dispatchers.IO) { pregunto.await() }

        rechazaIdentify(401)
        assertTrue(repo.identifyStaff(PIN).exceptionOrNull() is ErrorDelServidor)
        llega.countDown()
        assertEquals("ana", laAtrasada.await().id)
        hayRed = false
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, repo.identifyStaff(PIN).exceptionOrNull()?.message)
    }

    @Test fun `sin internet la persona y su turno se leen juntos, aunque su PIN pase a otra en ese momento (Codex r5 #5)`() = runBlocking {
        contestaIdentify(turno = "te-1", descanso = true)
        identificada()
        hayRed = false
        val laura = PersonaRecordada("laura", "Laura", firma = "f", turno = TurnoRecordado("2026-12-25T16:00:00Z", timeEntryId = "te-2"), vistoEn = ahora.toEpochMilli())
        val leyendo = cola.deUnaVez {
            async(Dispatchers.IO) { identificada() }.also {
                withContext(Dispatchers.IO) { Thread.sleep(1_500) }   // ya buscó el PIN, o espera su lugar
                memoria.recordar("venue-1", PIN, laura, memoria.epoca())
            }
        }
        assertEquals("laura" to "te-2", leyendo.await().run { id to entryId })
    }

    @Test fun `con un SERVIDOR sin firma todo sigue como hoy`() = runBlocking {
        contestaIdentify(firma = null)
        assertNull(identificada().firma)
        hayRed = false
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, repo.identifyStaff(PIN).exceptionOrNull()?.message)
    }

    @Test fun `tres PIN sin reconocer esperan 30 segundos`() = runBlocking {
        contestaIdentify()
        identificada()
        hayRed = false
        repeat(3) { assertEquals(NO_TE_CONOCE_SIN_INTERNET, repo.identifyStaff("111$it").exceptionOrNull()?.message) }
        ahora = ahora.plusMillis(29_999)
        assertEquals("Ni el PIN bueno: si no, el tercer intento diría cuál es", ESPERA_30_SEGUNDOS, repo.identifyStaff(PIN).exceptionOrNull()?.message)
        ahora = ahora.plusMillis(1)
        assertTrue(identificada().sinInternet)
    }

    @Test fun `lo que checo aqui y el SERVIDOR no contesta cambia lo que ve, con y sin internet`() = runBlocking {
        contestaIdentify()
        val ana = identificada()
        repo.checar(ana, TipoDeChecada.ENTRADA, PIN)

        contestaIdentify()   // el SERVIDOR todavía no sabe de esa Entrada
        val conInternet = identificada()
        assertTrue(conInternet.clockedIn)
        assertNull(conInternet.entryId)
        assertEquals(dao.todas().single().llave, conInternet.llaveEntrada)
        hayRed = false
        assertEquals(conInternet.llaveEntrada, identificada().llaveEntrada)
    }

    @Test fun `una entrada por subir no tapa el descanso que el SERVIDOR ya sabe (Codex r6 #1)`() = runBlocking {
        contestaIdentify()
        val ana = identificada()
        repo.checar(ana, TipoDeChecada.ENTRADA, PIN)   // el SERVIDOR la registró, y se perdió la respuesta

        val suya = dao.todas().single().llave

        ahora = ahora.plusSeconds(3_600)
        // Y salió a descanso en otra tablet. Esta caja está adelantada una hora: para el SERVIDOR, entró antes.
        fun enDescanso() = contestaIdentify(turno = "te-1", desde = "2026-12-25T17:00:00.000Z", descanso = true, llave = suya)
        enDescanso()
        val conInternet = identificada()
        assertEquals("te-1" to true, conInternet.entryId to conInternet.onBreak)
        hayRed = false
        val sinInternet = identificada()
        assertEquals("te-1" to true, sinInternet.entryId to sinInternet.onBreak)
        assertEquals("Sigue por subir", 1, dao.todas().size)

        hayRed = true
        ahora = ahora.plusSeconds(16 * 3_600)   // las 5 de la mañana
        enDescanso()
        assertTrue("Tampoco si pasó la noche sin subir (Codex r8 #2 de la terminal)", identificada().onBreak)
    }

    /** La respuesta de su entrada se perdió, y en otra tablet la terminó: aquí la fila la contaba como abierta. */
    @Test fun `con internet primero sube lo suyo y luego pregunta, para no decir que sigue trabajando quien ya salio`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)

        ahora = ahora.plusSeconds(3_600)
        contesta = { subio(quedo()) }
        repeat(2) { contestaIdentify() }
        assertFalse(identificada().clockedIn)
        assertEquals("Vuelve a preguntar: lo que supo antes de subir ya es viejo", 3, server.requestCount)
        assertEquals(0, dao.todas().size)
        hayRed = false
        assertFalse(identificada().clockedIn)
    }

    @Test fun `lo que sube al poner el PIN cambia el turno que se enseña`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)

        contesta = { subio(quedo("te-1")) }
        contestaIdentify()
        contestaIdentify(turno = "te-1", descanso = true)   // y ya salió a descanso en otra tablet
        assertEquals("te-1" to true, identificada().run { entryId to onBreak })
    }

    @Test fun `si la segunda pregunta se queda sin respuesta vale lo que ya subio, y si la rechaza se lo dice (Codex r2 #4 y #8)`() = runBlocking {
        contestaIdentify()
        val ana = identificada()
        contesta = { RespuestaHttp(0, "") }
        repo.checar(ana, TipoDeChecada.ENTRADA, PIN)
        val suya = dao.todas().single().llave
        contestaIdentify()
        rechazaIdentify(503)
        assertEquals("Nada subió: sigue contando la de aquí", suya, identificada().llaveEntrada)

        contesta = { subio(quedo()) }
        contestaIdentify()
        rechazaIdentify(503)
        assertFalse("Al subir se supo que ese turno ya terminó", identificada().clockedIn)

        contesta = { RespuestaHttp(0, "") }
        repo.checar(ana, TipoDeChecada.ENTRADA, PIN)
        contestaIdentify()
        rechazaIdentify(409, "HUELLA_PIN_VIEJO", "Escribe tu PIN")
        assertEquals("HUELLA_PIN_VIEJO", (repo.identifyStaff(PIN).exceptionOrNull() as ErrorDelServidor).code)
    }

    /** El SERVIDOR leyó su turno, y antes de que llegara la respuesta la caja subió su salida. */
    @Test fun `lo que contesto el SERVIDOR antes de que subiera su salida no la revive (Codex r2 #2)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.SALIDA, PIN)

        contesta = { subio(quedo()) }
        contestaIdentify(turno = "te-1")
        contestaIdentify()
        alPreguntar = { runBlocking { cola.alDia("ana") } }
        assertFalse(identificada().clockedIn)
        assertEquals(0, dao.todas().size)
        hayRed = false
        assertFalse(identificada().clockedIn)
    }

    /** Entró y salió a descanso en otra caja, y aquí había repetido la Entrada sin internet. */
    @Test fun `si al subir choca su entrada repetida, la hoja enseña lo que dice el SERVIDOR (Codex r2 #5)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)

        contesta = { rechaza("YA_TIENE_ENTRADA", quedo("te-1", descanso = "b-1")) }
        contestaIdentify(turno = "te-1", descanso = true)
        assertEquals("te-1" to true, identificada().run { entryId to onBreak })
    }

    // MARK: - Subió lo suyo, y la segunda pregunta se quedó sin respuesta (Codex r3)

    @Test fun `si su PIN antes era de otra persona, no abre la hoja de la otra (Codex r3 #1)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada().copy(id = "laura"), TipoDeChecada.ENTRADA, PIN)

        contesta = { RespuestaHttp(201, """{"timeEntryId":"te-9"}""") }
        contestaIdentify(quien = "laura")
        rechazaIdentify(503)
        assertEquals("laura" to "te-9", identificada().run { id to entryId })
    }

    @Test fun `si su PIN es nuevo, la caja ya la conoce por la primera respuesta (Codex r3 #1 y #6)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)
        val suya = dao.todas().single().llave

        contesta = { subio(quedo()) }
        contestaIdentify(yaAcabo = suya)
        rechazaIdentify(503)
        assertFalse(identificada("8642").clockedIn)
    }

    @Test fun `no olvida el descanso que el SERVIDOR acaba de decir (Codex r3 #7)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)

        contesta = { subio(quedo("te-1", it.llave, descanso = "b-1")) }
        contestaIdentify(turno = "te-1", descanso = true, llave = dao.todas().single().llave)
        rechazaIdentify(503)
        assertEquals("te-1" to true, identificada().run { entryId to onBreak })
    }

    /** Entró aquí sin respuesta y salió a descanso en otra tablet. Con la primera pregunta en camino, su entrada por fin subió. */
    @Test fun `la confirmacion de su entrada no borra el descanso que ya venia en la respuesta (Codex r4 #1)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)

        contesta = { subio(quedo("te-1", it.llave, descanso = "b-1")) }
        contestaIdentify(turno = "te-1", descanso = true, llave = dao.todas().single().llave)
        rechazaIdentify(503)
        alPreguntar = { runBlocking { cola.alDia("ana") } }
        assertEquals("te-1" to true, identificada().run { entryId to onBreak })
        hayRed = false
        assertTrue(identificada().onBreak)
    }

    @Test fun `la salida que subio cuando la caja ya no la conocia tampoco se pierde (Codex r4 #2)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.SALIDA, PIN)
        memoria.olvidar("venue-1", PIN, memoria.momento())

        contesta = { subio(quedo()) }
        contestaIdentify(turno = "te-1")
        rechazaIdentify(503)
        alPreguntar = { runBlocking { cola.alDia("ana") } }
        assertFalse(identificada().clockedIn)
        hayRed = false
        assertFalse(identificada().clockedIn)
    }

    @Test fun `las dos preguntas son de la misma sucursal aunque la caja ya este en otra (Codex r4 #4)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)
        server.takeRequest()

        contesta = { RespuestaHttp(201, """{"timeEntryId":"te-1"}""") }
        contestaIdentify()
        contestaIdentify(turno = "te-1")
        alPreguntar = { sucursal = "venue-2" }
        assertEquals("te-1", identificada().entryId)
        assertEquals(2, List(2) { server.takeRequest().path!! }.count { "/venues/venue-1/" in it })
        hayRed = false
        assertEquals("La otra sucursal no la conoce", NO_TE_CONOCE_SIN_INTERNET, repo.identifyStaff(PIN).exceptionOrNull()?.message)
    }

    /** La primera respuesta contaba la entrada que seguía por subir. Al subir la rechazaron, y la segunda pregunta ya no contestó. */
    @Test fun `si le rechazan su entrada no queda la respuesta que la contaba, aunque la caja no deje buscar por PIN (Codex r4 #5)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)

        contesta = { rechaza("HORA_FUERA_DE_RANGO", quedo()) }
        contestaIdentify()
        rechazaIdentify(503)
        alPreguntar = { alPreguntar = { listOf("0001", "0002", "0003").forEach { memoria.buscar("venue-1", it) } } }
        assertFalse(identificada().clockedIn)
    }

    @Test fun `la salida que sube mientras la hoja lee no la deja trabajando (Codex r3 #4)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.SALIDA, PIN)

        contesta = { subio(quedo()) }
        hayRed = false
        dao.antesDeLeer = { runBlocking { withTimeoutOrNull(500) { cola.alDia("ana") } } }   // la hoja ya leyó el turno, y le faltan las que siguen por subir
        assertFalse(identificada().clockedIn)
    }

    /** Cerró la hoja antes de que contestara; terminó ese turno en otra caja y volvió a poner su PIN aquí. */
    @Test fun `la respuesta de una hoja que ya se cerro no deshace la de la siguiente (Codex r3 #5)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)
        val suya = dao.todas().single().llave

        contesta = { subio(quedo("te-1", suya)) }
        contestaIdentify()
        contestaIdentify(turno = "te-1", llave = suya)
        val pregunto = CountDownLatch(1)
        val llega = CountDownLatch(1)
        alPreguntar = { alPreguntar = { pregunto.countDown(); llega.await() } }
        val laCerrada = launch(Dispatchers.IO) { identificada() }
        withContext(Dispatchers.IO) { pregunto.await() }
        laCerrada.cancel()

        contestaIdentify(yaAcabo = suya)
        assertFalse(identificada().clockedIn)
        llega.countDown()
        cola.alDia("ana")   // espera a que termine la de la hoja cerrada
        hayRed = false
        assertFalse(identificada().clockedIn)
    }

    @Test fun `si lo suyo no sube pero el SERVIDOR dice que ese turno ya termino, no sale trabajando y su checada no se pierde (Codex r1 #4)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN, foto = byteArrayOf(1))
        val suya = dao.todas().single().llave

        contestaIdentify(yaAcabo = suya)
        assertFalse(identificada().clockedIn)
        hayRed = false
        assertFalse(identificada().clockedIn)
        assertEquals("Sigue por subir, con su foto", suya to 1, dao.todas().single().llave to dao.foto(suya)?.size)
    }

    @Test fun `la respuesta atrasada de su entrada no revive un turno que ya termino en otra tablet (Codex r9 #1 de la terminal)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)
        val salio = CountDownLatch(1)
        val vuelve = CountDownLatch(1)
        contesta = {   // el reintento la encontró abierta; mientras vuelve la respuesta, sale en otra tablet y se identifica aquí
            subio(quedo("te-1", it.llave)).also { salio.countDown(); vuelve.await() }
        }
        launch(Dispatchers.IO) { cola.alDia("ana") }
        withContext(Dispatchers.IO) { salio.await() }
        repeat(2) { contestaIdentify() }
        val ella = async(Dispatchers.IO) { identificada() }
        withContext(Dispatchers.IO) { repeat(2) { server.takeRequest() } }
        vuelve.countDown()

        assertFalse(ella.await().clockedIn)
        assertEquals("El reintento sí salió", 0, dao.todas().size)
        hayRed = false
        assertFalse(identificada().clockedIn)
    }

    @Test fun `el turno anterior que el SERVIDOR todavia enseña no esconde la entrada de ahora (Codex r7 #1, y r8 #3 de la terminal)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)   // no alcanzó a subir
        val suya = dao.todas().single().llave

        for (desde in listOf("2026-12-24T20:00:00.000Z", "2026-12-25T14:00:00.000Z")) {   // salió en otra tablet que sigue sin internet: ayer, o hoy mismo
            hayRed = true
            ahora = ahora.plusSeconds(60)
            contestaIdentify(turno = "te-antes", desde = desde, llave = "la-de-antes")
            assertEquals("Su salida nombra la entrada de ahora", null to suya, identificada().run { entryId to llaveEntrada })
            hayRed = false
            assertEquals(true to suya, identificada().run { clockedIn to llaveEntrada })
        }
    }

    @Test fun `quien ya marco su salida no vuelve a estar trabajando porque su entrada siga por subir (Codex r7 #2)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)   // el SERVIDOR la registró, y se perdió la respuesta
        ahora = ahora.plusSeconds(60)
        contestaIdentify(turno = "te-1", desde = "2026-12-25T17:59:58.000Z", llave = dao.todas().single().llave)
        repo.checar(identificada(), TipoDeChecada.SALIDA, PIN)

        ahora = ahora.plusSeconds(60)
        contestaIdentify()   // su gerente cerró ese turno desde el panel
        assertFalse(identificada().clockedIn)
        hayRed = false
        assertFalse(identificada().clockedIn)
        assertEquals("Siguen por subir", 2, dao.todas().size)
    }

    @Test fun `quien salio y volvio a entrar sin internet sigue trabajando aunque el SERVIDOR todavia enseñe el turno anterior`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.SALIDA, PIN)
        ahora = ahora.plusSeconds(3_600)
        contestaIdentify(turno = "te-1")
        val fuera = identificada()
        assertFalse(fuera.clockedIn)
        ahora = ahora.plusSeconds(1)
        repo.checar(fuera, TipoDeChecada.ENTRADA, PIN)

        ahora = ahora.plusSeconds(60)
        contestaIdentify(turno = "te-1")
        val dentro = identificada()
        assertEquals(dao.todas().last().llave to null, dentro.llaveEntrada to dentro.entryId)
        hayRed = false
        assertEquals(dentro.llaveEntrada, identificada().llaveEntrada)
    }

    @Test fun `sin internet, un turno de ayer que nadie cerro ofrece Entrada`() = runBlocking {
        contestaIdentify(turno = "te-1")
        identificada()
        hayRed = false
        ahora = Instant.parse("2026-12-26T15:00:00Z")   // 9:00 del día siguiente
        val ana = identificada()
        assertFalse(ana.clockedIn)
        assertNull(ana.entryId)
    }

    @Test fun `cuando se acaba un turno que nadie cerro`() {
        // Entró a las 9:00 (México): a las 4:00 del día siguiente.
        assertFalse(turnoAcabado("2026-12-25T15:00:00Z", Instant.parse("2026-12-26T09:59:00Z")))
        assertTrue(turnoAcabado("2026-12-25T15:00:00Z", Instant.parse("2026-12-26T10:00:00Z")))
        // Entró a las 22:00: trabaja de noche, por lo menos 12 h.
        assertFalse(turnoAcabado("2026-12-26T04:00:00Z", Instant.parse("2026-12-26T15:59:00Z")))
        assertTrue(turnoAcabado("2026-12-26T04:00:00Z", Instant.parse("2026-12-26T16:00:00Z")))
        assertFalse("Una hora que no se entiende no cierra nada", turnoAcabado("ayer", Instant.parse("2026-12-26T16:00:00Z")))
    }

    // MARK: - Checar

    @Test fun `cada checada se guarda con su persona, su firma y el turno del que habla`() = runBlocking {
        val adentro = StaffData(id = "ana", name = "Ana Ruiz", clockedIn = true, entryId = "te-1", firma = "firma-ana")
        assertEquals(ChecadaRegistrada(guardadaAqui = true, sinConexion = true), repo.checar(adentro, TipoDeChecada.SALIDA, PIN, nota = "n".repeat(600)).getOrThrow())
        repo.checar(adentro.copy(id = "beto", entryId = null, llaveEntrada = "e-1"), TipoDeChecada.FIN_DESCANSO, PIN)
        repo.checar(adentro.copy(id = "caro"), TipoDeChecada.ENTRADA, PIN, foto = byteArrayOf(7))

        val (salida, descanso, entrada) = dao.todas()
        assertEquals(listOf("venue-1", "ana", "Ana Ruiz", "SALIDA", "firma-ana", "te-1", null), salida.run { listOf(venueId, staffId, nombre, tipo, firma, timeEntryId, llaveEntrada) })
        assertEquals("Lo más que acepta el SERVIDOR", 500, salida.nota?.length)
        assertEquals(ahora.toEpochMilli(), salida.ocurrioAt)
        assertEquals("Un descanso no espera a su entrada", null to null, descanso.timeEntryId to descanso.llaveEntrada)
        assertEquals("«Marcar entrada» con un turno abierto en la hoja no nombra ése", null to null, entrada.timeEntryId to entrada.llaveEntrada)
        assertEquals(listOf<Byte>(7), entrada.foto?.toList())
        assertEquals(3, dao.todas().map { it.llave }.toSet().size)
        assertTrue("El PIN nunca se guarda con la checada", dao.todas().none { PIN in it.toString() })
    }

    // MARK: - El descanso, como las demás checadas (hz:47a60776:D7)

    @Test fun `sin internet se inicia el descanso y la hoja lo ve al momento, tambien cuando el SERVIDOR todavia la ve trabajando`() = runBlocking {
        contestaIdentify(turno = "te-1")
        val ana = identificada()
        hayRed = false
        assertEquals(ChecadaRegistrada(guardadaAqui = true, sinConexion = true), repo.checar(ana, TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9").getOrThrow())

        val inicio = dao.todas().single()
        assertEquals(listOf("k-9", "INICIO_DESCANSO", ahora.toEpochMilli()), inicio.run { listOf(llave, tipo, ocurrioAt) })
        assertEquals("Su turno, para la hoja; no espera a ninguna entrada", "te-1" to null, inicio.run { timeEntryId to llaveEntrada })
        assertEquals("Sin internet", true to "k-9", identificada().run { onBreak to descanso })

        hayRed = true
        ahora = ahora.plusSeconds(60)
        contestaIdentify(turno = "te-1")   // ya volvió, pero el inicio sigue por subir
        val conInternet = identificada()
        assertFalse(conInternet.sinInternet)
        assertEquals("Con internet", true to "k-9", conInternet.run { onBreak to descanso })

        ahora = ahora.plusSeconds(1_800)
        repo.checar(conInternet, TipoDeChecada.FIN_DESCANSO, PIN)
        assertEquals("Regresa del que inició", "k-9", dao.todas().last().descanso)
        hayRed = false
        assertFalse(identificada().onBreak)
        assertEquals("Los dos siguen por subir, en orden", listOf("INICIO_DESCANSO", "FIN_DESCANSO"), dao.todas().map { it.tipo })
    }

    @Test fun `con el reloj de la caja atrasado, la hoja tambien ve el descanso que se acaba de guardar (Codex, codigo r1 #7)`() = runBlocking {
        contestaIdentify(turno = "te-1", desde = "2026-12-25T18:15:00.000Z")   // entró a las 12:15; el reloj de esta caja apenas va por las 12:00
        val ana = identificada()
        hayRed = false
        repo.checar(ana, TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9").getOrThrow()
        assertEquals(true to "k-9", identificada().run { onBreak to descanso })
    }

    @Test fun `si ya habia regresado en otra tablet, al subir el inicio esta no la recuerda en descanso (Codex, codigo r1 #5)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        val ana = identificada()
        contesta = { subio(quedo("te-1")) }
        repo.checar(ana, TipoDeChecada.INICIO_DESCANSO, PIN).getOrThrow()
        assertEquals(0, dao.todas().size)
        hayRed = false
        assertEquals("Sigue trabajando", true to false, identificada().run { clockedIn to onBreak })
    }

    @Test fun `tampoco si ya la recordaba en ese descanso (Codex, codigo r2 #4)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9")   // el SERVIDOR lo guardó y su respuesta se perdió
        contestaEnDescanso("k-9")
        assertTrue(identificada().onBreak)

        contesta = { subio(quedo("te-1")) }   // regresó en otra tablet
        assertTrue(cola.alDia("ana"))
        assertEquals(0, dao.todas().size)
        hayRed = false
        assertEquals("Sigue trabajando", true to false, identificada().run { clockedIn to onBreak })
    }

    private fun contestaEnDescanso(llave: String, marca: String = ahora.toString()) = identify(MockResponse().setBody("""{"success":true,"staff":{"id":"ana","firstName":"Ana","lastName":"Ruiz"},"firma":"firma-ana",
        "currentEntry":{"id":"te-1","status":"ON_BREAK","isOnBreak":true,"clockInTime":"2026-12-25T15:00:00.000Z","activeBreak":{"id":"b-1","llaveInicio":"$llave"},"marcaDeDescanso":"$marca"}}"""))

    @Test fun `un regreso que no sabia de cual descanso era suelta el que termino, y no otro (Codex, codigo r3 #2)`() = runBlocking {
        for (sigue in listOf(null, "k-9")) {
            contestaIdentify(turno = "te-1")
            val ana = identificada()
            hayRed = false
            repo.checar(ana, TipoDeChecada.FIN_DESCANSO, PIN)   // «¿Regresas de un descanso?»: lo inició en otra tablet que no ha subido
            assertNull(dao.todas().single().descanso)

            hayRed = true
            contestaEnDescanso("k-9")   // ya subió el inicio
            contesta = { hayRed = false; subio(quedo("te-1", descanso = sigue)) }   // y se cae otra vez al volver a preguntar
            val despues = identificada()
            assertEquals(0, dao.todas().size)
            assertEquals("El SERVIDOR dice que sigue en $sigue", true to sigue, despues.run { clockedIn to descanso })
            hayRed = true
            contesta = { RespuestaHttp(0, "") }
        }
    }

    @Test fun `con la app recien abierta, la salida nombra su entrada aunque haya un descanso en medio (hz 5930cb52 D2)`() = runBlocking {
        contestaIdentify()
        val ana = identificada()
        hayRed = false
        repo.checar(ana, TipoDeChecada.ENTRADA, PIN, llave = "e-1")
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9")
        repo.checar(identificada(), TipoDeChecada.SALIDA, PIN, llave = "s-1")
        assertEquals("e-1", dao.porLlave("s-1")?.llaveEntrada)
    }

    @Test fun `al confirmarse su entrada con otra hora, el descanso que sigue por subir no se pierde de la hoja (Codex, codigo r2 #5)`() = runBlocking {
        contestaIdentify()
        val ana = identificada()
        hayRed = false
        repo.checar(ana, TipoDeChecada.ENTRADA, PIN, llave = "e-1")   // el reloj de esta caja va 45 minutos atrás
        ahora = ahora.plusSeconds(1_800)
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9")
        assertTrue(identificada().onBreak)

        contesta = { if (it.tipo == "ENTRADA") subio(quedo("te-1", it.llave, desde = "2026-12-25T18:45:00.000Z")) else RespuestaHttp(0, "") }
        assertFalse("El descanso sigue por subir", cola.alDia("ana"))
        assertEquals(listOf("k-9"), dao.todas().map { it.llave })
        assertEquals("te-1" to true, identificada().run { entryId to onBreak })
    }

    @Test fun `si el inicio sube mientras se espera la respuesta del PIN, se vuelve a preguntar (Codex, codigo r1 #6)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN)   // sin internet: se guardó
        server.takeRequest()
        contesta = { subio(quedo("te-1", descanso = it.llave)) }

        server.enqueue(MockResponse().setBodyDelay(1, java.util.concurrent.TimeUnit.SECONDS).setBody("""{"success":true,"staff":{"id":"ana","firstName":"Ana","lastName":"Ruiz"},
            "firma":"firma-ana","currentEntry":{"id":"te-1","status":"CLOCKED_IN","isOnBreak":false,"clockInTime":"2026-12-25T15:00:00.000Z"}}"""))
        contestaIdentify(turno = "te-1", descanso = true)
        val ella = async(Dispatchers.IO) { identificada() }
        withContext(Dispatchers.IO) { server.takeRequest() }
        cola.alDia("ana")   // la fila sube sola justo ahora

        assertTrue(ella.await().onBreak)
        hayRed = false
        assertTrue(identificada().onBreak)
    }

    // MARK: - Con dos tablets, la hoja dice lo que dice el SERVIDOR (hz:47a60776:D7)

    /** Aquí sólo llegó a subir su descanso: la entrada chocó con el turno de la mañana, que cerró en otra tablet sin internet. */
    private suspend fun conLaEntradaEnEsperaYEnDescanso() {
        contestaIdentify()
        val ana = identificada()
        contesta = { if (it.tipo == "ENTRADA") rechaza("YA_TIENE_ENTRADA", quedo("te-manana")) else subio(quedo("te-manana"), turno = null) }
        repo.checar(ana, TipoDeChecada.ENTRADA, PIN, llave = "e-1")
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9").getOrThrow()
        assertEquals("El SERVIDOR guardó el descanso; la entrada sigue en espera", listOf("e-1"), dao.todas().map { it.llave })
    }

    @Test fun `la entrada que se acepta despues de su descanso la deja en descanso (Codex, codigo r4 #2)`() = runBlocking {
        conLaEntradaEnEsperaYEnDescanso()
        contesta = { subio(quedo("te-1", "e-1", descanso = "k-9")) }
        cola.alDia("ana")
        assertEquals(0, dao.todas().size)
        hayRed = false
        assertEquals("te-1" to "k-9", identificada().run { entryId to descanso })
    }

    /** Codex, dirección #2: su salida de la mañana ya subió, y al reintentar la entrada nadie contesta. */
    @Test fun `con su entrada en espera, la hoja con internet deja terminar el descanso`() = runBlocking {
        conLaEntradaEnEsperaYEnDescanso()
        contesta = { RespuestaHttp(0, "") }
        contestaIdentify()
        val ana = identificada()
        assertEquals(listOf(false, false, true), ana.run { listOf(clockedIn, sinInternet, entradaEnEspera) })
        assertTrue(ofreceRegreso(ana))
        repo.checar(ana, TipoDeChecada.FIN_DESCANSO, PIN).getOrThrow()
        assertEquals("Detrás de su entrada, sin nombrar cuál", "FIN_DESCANSO" to null, dao.todas().last().run { tipo to descanso })

        contestaIdentify(yaAcabo = "e-1")   // su entrada sí estaba, y ese turno ya terminó
        assertFalse(identificada().entradaEnEspera)
    }

    @Test fun `la respuesta que leyo antes de su regreso no la vuelve a poner en descanso (Codex, codigo r4 #3)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9")
        ahora = ahora.plusSeconds(1_800)
        repo.checar(identificada(), TipoDeChecada.FIN_DESCANSO, PIN)

        contesta = { subio(quedo("te-1", descanso = if (it.tipo == "INICIO_DESCANSO") it.llave else null)) }
        contestaEnDescanso("k-9")   // la leyó entre los dos
        rechazaIdentify(503)
        alPreguntar = { runBlocking { cola.alDia("ana") } }
        assertEquals(true to false, identificada().run { clockedIn to onBreak })
        assertEquals(0, dao.todas().size)
        hayRed = false
        assertFalse(identificada().onBreak)
    }

    private fun en(minutos: Long) = ahora.plusSeconds(minutos * 60)

    /** Codex, dirección #1: el SERVIDOR guardó el inicio y se perdió su respuesta; regresó en otra tablet, y al reintentar aquí nadie contesta. */
    @Test fun `lo que el SERVIDOR ya tiene no se le suma otra vez a lo que contesta, tampoco despues sin internet`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9")
        assertTrue(identificada().onBreak)

        val regreso = en(30)
        ahora = en(40)
        contestaIdentify(turno = "te-1", marca = "$regreso")
        assertEquals("Ya regresó", true to false, identificada().run { clockedIn to onBreak })
        assertEquals("Sigue por subir: falta su confirmación", listOf("k-9"), dao.todas().map { it.llave })
        hayRed = false
        assertFalse(identificada().onBreak)

        ahora = ahora.plusSeconds(3_600)
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-10")
        assertEquals("El siguiente sí se puede marcar", "k-10", identificada().descanso)
    }

    @Test fun `el descanso de la mañana que sigue por subir no tapa el que el SERVIDOR dice que sigue (Codex, codigo r5 #1)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        identificada()
        hayRed = false
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9")
        ahora = en(15)
        repo.checar(identificada(), TipoDeChecada.FIN_DESCANSO, PIN)

        hayRed = true
        val otro = en(165)
        ahora = en(195)
        contestaEnDescanso("k-otra", "$otro")   // lo inició en otra tablet; lo de aquí no alcanza a subir
        assertEquals("k-otra", identificada().descanso)
        hayRed = false
        assertEquals("k-otra", identificada().descanso)
        repo.checar(identificada(), TipoDeChecada.FIN_DESCANSO, PIN)
        assertFalse("Y se termina aquí", identificada().onBreak)
    }

    /** Lo terminó aquí con «¿Regresas de un descanso?», sin saber de cuál; la otra tablet ya subió el inicio, y este regreso sigue sin poder subir. */
    @Test fun `un regreso sin nombre que sigue por subir termina el que ya habia empezado, aunque el reloj de la PC vaya una hora atras (Codex, codigo r5 #2)`() = runBlocking {
        for (atrasado in listOf(0L, 3_600_000L)) {
            relojAtrasadoMs = atrasado
            hayRed = true
            contestaIdentify(turno = "te-1")
            identificada()
            hayRed = false
            fun delServidor(minutos: Long) = "${en(minutos).plusMillis(atrasado)}"
            val (antes, despues) = delServidor(-30) to delServidor(20)
            repo.checar(identificada(), TipoDeChecada.FIN_DESCANSO, PIN, llave = "f-$atrasado").getOrThrow()

            ahora = en(30)
            hayRed = true
            contestaEnDescanso("k-otra", antes)
            assertEquals("Atrasado $atrasado: ya regresó", true to false, identificada().run { clockedIn to onBreak })
            contestaEnDescanso("k-otra", despues)
            assertTrue("Atrasado $atrasado: ése empezó después de aquel regreso", identificada().onBreak)
            dao.borrar("f-$atrasado")
        }
    }

    /** Su entrada chocó, el inicio subió y se perdió la respuesta; regresó en otra tablet y, al aceptarse la entrada, él ya dice que trabaja. */
    @Test fun `la entrada que se acepta no revive un descanso que ya termino en otra tablet (Codex, codigo r5 #3)`() = runBlocking {
        contestaIdentify()
        identificada()
        hayRed = false
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN, llave = "e-1")
        ahora = en(60)
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9")
        val regreso = en(30)
        ahora = en(40)
        contesta = { if (it.tipo == "ENTRADA") subio(quedo("te-1", "e-1", marca = "$regreso")) else RespuestaHttp(0, "") }
        assertFalse(cola.alDia("ana"))
        assertEquals(listOf("k-9"), dao.todas().map { it.llave })
        assertEquals(listOf("te-1", false), identificada().run { listOf(entryId, onBreak) })
    }

    @Test fun `si la app muere con la respuesta guardada y la fila sin borrar, no vuelve a su descanso (Codex, codigo r5 #4)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        identificada()
        hayRed = false
        repo.checar(identificada(), TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9")
        val regreso = en(30)
        ahora = en(40)
        contesta = { dao.borra = false; subio(quedo("te-1", marca = "$regreso")) }
        cola.alDia("ana")
        assertEquals("La fila se quedó", listOf("k-9"), dao.todas().map { it.llave })
        assertEquals(true to false, identificada().run { clockedIn to onBreak })
    }

    @Test fun `si el disco no deja guardar el inicio, la caja lo recuerda igual por la ruta de siempre (Codex, codigo r5 #6)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        val ana = identificada()
        dao.guarda = false
        identify(MockResponse().setBody("""{"success":true}"""))
        assertEquals(ChecadaRegistrada(), repo.checar(ana, TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9").getOrThrow())
        hayRed = false
        val enDescanso = identificada()
        assertEquals("k-9", enDescanso.descanso)

        hayRed = true
        ahora = en(30)
        repo.checar(enDescanso, TipoDeChecada.FIN_DESCANSO, PIN).getOrThrow()
        hayRed = false
        assertEquals(true to false, identificada().run { clockedIn to onBreak })
    }

    @Test fun `el descanso que inicio en otra tablet se termina aqui por su llave`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"success":true,"staff":{"id":"ana","firstName":"Ana","lastName":"Ruiz"},"firma":"firma-ana","currentEntry":{"id":"te-1",
            "status":"ON_BREAK","isOnBreak":true,"clockInTime":"2026-12-25T15:00:00.000Z","activeBreak":{"id":"b-1","llaveInicio":"k-otra"}}}"""))
        repo.checar(identificada(), TipoDeChecada.FIN_DESCANSO, PIN)
        assertEquals("k-otra", dao.todas().single().descanso)
    }

    @Test fun `terminar un descanso que esta caja no conoce sube sin nombrar ninguno`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.FIN_DESCANSO, PIN)
        assertNull(dao.todas().single().descanso)
        hayRed = false
        assertEquals("Sigue trabajando", true to false, identificada().run { clockedIn to onBreak })
    }

    @Test fun `sin firma el descanso va por la ruta de siempre, con la llave del toque`() = runBlocking {
        val sinFirma = StaffData(id = "ana", name = "Ana", clockedIn = true, entryId = "te-1")
        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        assertEquals(ChecadaRegistrada(), repo.checar(sinFirma, TipoDeChecada.INICIO_DESCANSO, PIN, llave = "k-9").getOrThrow())
        val salio = server.takeRequest()
        assertTrue(salio.path!!.endsWith("/time-clock/break/start"))
        assertEquals("k-9", Json.parseToJsonElement(salio.body.readUtf8()).jsonObject["llave"]?.jsonPrimitive?.content)
        assertEquals("No pasa por la fila", 0, dao.todas().size)
    }

    @Test fun `sin firma, o si el disco no deja guardar, va por las rutas de siempre`() = runBlocking {
        val adentro = StaffData(id = "ana", name = "Ana", clockedIn = true, entryId = "te-1")
        server.enqueue(MockResponse().setBody("""{"success":true,"timeEntry":{"totalHours":"7.5"}}"""))
        assertEquals(ChecadaRegistrada(horas = 7.5), repo.checar(adentro, TipoDeChecada.SALIDA, PIN).getOrThrow())
        val vieja = server.takeRequest()
        assertTrue(vieja.path!!.endsWith("/time-clock/clock-out"))
        assertEquals("te-1", Json.parseToJsonElement(vieja.body.readUtf8()).jsonObject["timeEntryId"]?.jsonPrimitive?.content)

        dao.guarda = false
        server.enqueue(MockResponse().setBody("""{"success":true}"""))
        assertEquals(ChecadaRegistrada(), repo.checar(adentro.copy(firma = "f"), TipoDeChecada.FIN_DESCANSO, PIN).getOrThrow())
        assertTrue(server.takeRequest().path!!.endsWith("/time-clock/break/end"))
    }

    @Test fun `lo que rechaza se puede quitar de la fila`() = runBlocking {
        contesta = { RespuestaHttp(409, """{"message":"Ya tienes entrada registrada.","code":"YA_TIENE_ENTRADA"}""") }
        val error = repo.checar(StaffData(id = "ana", name = "Ana", firma = "f"), TipoDeChecada.ENTRADA, PIN).exceptionOrNull() as ErrorDelServidor
        repo.olvidarChecada(error.llave!!)
        assertEquals(0, dao.todas().size)
    }

    // MARK: - Lo que viaja

    @Test fun `la peticion lleva la checada con los nombres del SERVIDOR`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"success":true,"timeEntryId":"te-1"}"""))
        val fila = ChecadaPendienteEntity(
            llave = "k-1", venueId = "venue-9", staffId = "ana", nombre = "Ana", tipo = "FIN_DESCANSO", ocurrioAt = Instant.parse("2026-12-25T15:02:03Z").toEpochMilli(),
            firma = "f-1", timeEntryId = "te-1", llaveEntrada = "e-1", descanso = "b-1", nota = "ya",
        )
        val r = TransporteHttpDeChecadas(client).enviar(fila, byteArrayOf(1, 2), 4_000, conPrisa = false)

        assertEquals(201, r.code)
        val pedida = server.takeRequest()
        assertTrue("A la sucursal de la fila, no a la de la sesión", pedida.path!!.endsWith("/mobile/venues/venue-9/time-clock/registrar"))
        assertNull("De fondo no tiene prisa", pedida.getHeader(RendirseRapido.HEADER))
        assertEquals(
            Json.parseToJsonElement("""{"tipo":"FIN_DESCANSO","llave":"k-1","firma":"f-1","ocurrioAt":"2026-12-25T15:02:03Z","edadMs":4000,"timeEntryId":"te-1",
                "entradaDeAntes":"e-1","descanso":"b-1","sinEsperar":true,"nota":"ya","checkInPhoto":"AQI="}"""),
            Json.parseToJsonElement(pedida.body.readUtf8()),
        )

        server.enqueue(MockResponse().setResponseCode(503))
        TransporteHttpDeChecadas(client).enviar(fila.copy(timeEntryId = null), null, null, conPrisa = true)
        val soloLaLlave = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("El SERVIDOR rechaza el turno y `llaveEntrada` juntos", listOf(null, "e-1", null),
            listOf("timeEntryId", "llaveEntrada", "entradaDeAntes").map { soloLaLlave[it]?.jsonPrimitive?.content })

        hayRed = false
        assertEquals(RespuestaHttp(0, ""), TransporteHttpDeChecadas(client).enviar(fila, null, null, conPrisa = true))
    }

    private companion object { const val PIN = "2468" }
}
