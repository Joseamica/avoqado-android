package com.avoqado.pos.timeclock

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.RendirseRapido
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.timeclock.data.ChecadaPendienteEntity
import com.avoqado.pos.timeclock.data.ChecadaRegistrada
import com.avoqado.pos.timeclock.data.ColaDeChecadas
import com.avoqado.pos.timeclock.data.DESCANSO_PIDE_INTERNET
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
                val respuesta = if (responseQueue.isEmpty()) ultima else super.dispatch(request)
                alPreguntar?.let { alPreguntar = null; it() }
                return respuesta
            }
        }
        start()
    }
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
            override suspend fun enviar(fila: ChecadaPendienteEntity, foto: ByteArray?, edadMs: Long?, conPrisa: Boolean, sinConfirmar: List<String>) =
                contesta(fila)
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

    init { memoria.ahora = { ahora.toEpochMilli() } }

    @After fun apagar() = server.shutdown()

    private fun contestaIdentify(turno: String? = null, desde: String = "2026-12-25T15:00:00.000Z", descanso: Boolean = false, firma: String? = "firma-ana", llave: String? = null, yaAcabo: String? = null, quien: String = "ana") =
        identify(MockResponse().setBody(
            """{"success":true,"staff":{"id":"$quien","firstName":"Ana","lastName":"Ruiz","role":"WAITER","roleDisplayName":"Mesera"},"requireClockInPhoto":true,
               "currentEntry":${turno?.let { """{"id":"$it","status":"CLOCKED_IN","isOnBreak":$descanso,"clockInTime":"$desde","activeBreak":${if (descanso) """{"id":"b-1"}""" else null},"llaveEntrada":${llave?.let { "\"$it\"" }}}""" }},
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
        contesta = { RespuestaHttp(200, """{"timeEntryId":"te-1","repetida":true,"yaTerminada":true}""") }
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

        contesta = { RespuestaHttp(201, """{"timeEntryId":"te-1"}""") }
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

        contesta = { RespuestaHttp(200, """{"timeEntryId":"te-1","repetida":true,"yaTerminada":true}""") }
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

        contesta = { RespuestaHttp(201, """{"timeEntryId":"te-1"}""") }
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

        contesta = { RespuestaHttp(409, """{"message":"Ya tienes entrada.","code":"YA_TIENE_ENTRADA"}""") }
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

        contesta = { RespuestaHttp(200, """{"timeEntryId":"te-1","repetida":true,"yaTerminada":true}""") }
        contestaIdentify(yaAcabo = suya)
        rechazaIdentify(503)
        assertFalse(identificada("8642").clockedIn)
    }

    @Test fun `no olvida el descanso que el SERVIDOR acaba de decir (Codex r3 #7)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)

        contesta = { RespuestaHttp(200, """{"timeEntryId":"te-1","repetida":true}""") }
        contestaIdentify(turno = "te-1", descanso = true, llave = dao.todas().single().llave)
        rechazaIdentify(503)
        assertEquals("te-1" to true, identificada().run { entryId to onBreak })
    }

    /** Entró aquí sin respuesta y salió a descanso en otra tablet. Con la primera pregunta en camino, su entrada por fin subió. */
    @Test fun `la confirmacion de su entrada no borra el descanso que ya venia en la respuesta (Codex r4 #1)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)

        contesta = { RespuestaHttp(200, """{"timeEntryId":"te-1","repetida":true}""") }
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
        memoria.olvidar("venue-1", PIN, memoria.siguiente())

        contesta = { RespuestaHttp(201, """{"timeEntryId":"te-1"}""") }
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

        contesta = { RespuestaHttp(409, """{"message":"Fuera de rango.","code":"HORA_FUERA_DE_RANGO"}""") }
        contestaIdentify()
        rechazaIdentify(503)
        alPreguntar = { alPreguntar = { listOf("0001", "0002", "0003").forEach { memoria.buscar("venue-1", it) } } }
        assertFalse(identificada().clockedIn)
    }

    @Test fun `la salida que sube mientras la hoja lee no la deja trabajando (Codex r3 #4)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        repo.checar(identificada(), TipoDeChecada.SALIDA, PIN)

        contesta = { RespuestaHttp(201, """{"timeEntryId":"te-1"}""") }
        hayRed = false
        dao.antesDeLeer = { runBlocking { withTimeoutOrNull(500) { cola.alDia("ana") } } }   // la hoja ya leyó el turno, y le faltan las que siguen por subir
        assertFalse(identificada().clockedIn)
    }

    /** Cerró la hoja antes de que contestara; terminó ese turno en otra caja y volvió a poner su PIN aquí. */
    @Test fun `la respuesta de una hoja que ya se cerro no deshace la de la siguiente (Codex r3 #5)`() = runBlocking {
        contestaIdentify()
        repo.checar(identificada(), TipoDeChecada.ENTRADA, PIN)
        val suya = dao.todas().single().llave

        contesta = { RespuestaHttp(201, """{"timeEntryId":"te-1"}""") }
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
            salio.countDown()
            vuelve.await()
            RespuestaHttp(200, """{"timeEntryId":"te-1","repetida":true}""")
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
        assertEquals(null to "e-1", descanso.timeEntryId to descanso.llaveEntrada)
        assertEquals("«Marcar entrada» con un turno abierto en la hoja no nombra ése", null to null, entrada.timeEntryId to entrada.llaveEntrada)
        assertEquals(listOf<Byte>(7), entrada.foto?.toList())
        assertEquals(3, dao.todas().map { it.llave }.toSet().size)
        assertTrue("El PIN nunca se guarda con la checada", dao.todas().none { PIN in it.toString() })
    }

    // MARK: - Iniciar descanso: lo único que pide internet

    private fun empiezaElDescanso(turno: String = "te-1") = server.enqueue(MockResponse().setBody(
        """{"success":true,"timeEntry":{"id":"$turno","clockInTime":"2026-12-25T15:00:00.000Z","status":"ON_BREAK","activeBreak":{"id":"b-7"}}}""",
    ))

    @Test fun `el descanso que empieza aqui se puede terminar aqui sin internet`() = runBlocking {
        contestaIdentify(turno = "te-1")
        val ana = identificada()
        server.takeRequest()
        empiezaElDescanso()
        assertEquals(ChecadaRegistrada(), repo.iniciarDescanso(ana, PIN, "meal", llave = "k-9").getOrThrow())
        val salio = server.takeRequest()
        assertTrue(salio.path!!.endsWith("/time-clock/break/start"))
        assertEquals("La del toque", "k-9", Json.parseToJsonElement(salio.body.readUtf8()).jsonObject["llave"]?.jsonPrimitive?.content)
        assertEquals("No pasa por la fila", 0, dao.todas().size)

        hayRed = false
        val sinInternet = identificada()
        assertTrue("La caja ya sabe que está en descanso", sinInternet.onBreak)
        repo.checar(sinInternet, TipoDeChecada.FIN_DESCANSO, PIN)
        assertEquals("b-7", dao.todas().single().descanso)
        assertFalse(identificada().onBreak)
    }

    @Test fun `si se pierde la respuesta del inicio, el regreso lo nombra con la llave del toque (Codex c8 #1)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        val ana = identificada()
        hayRed = false
        assertTrue(repo.iniciarDescanso(ana, PIN, "meal", llave = "k-9").isFailure)

        val sinInternet = identificada()
        assertFalse("No sabe si empezó: no dice que está en descanso", sinInternet.onBreak)
        repo.checar(sinInternet, TipoDeChecada.FIN_DESCANSO, PIN)
        assertEquals("k-9", dao.todas().single().descanso)
    }

    @Test fun `si en otro aparato salio y volvio a entrar, el regreso es del turno en que empezo el descanso (Codex c5 #4)`() = runBlocking {
        contestaIdentify(turno = "te-1")
        val ana = identificada()
        empiezaElDescanso(turno = "te-2")
        repo.iniciarDescanso(ana, PIN, "meal").getOrThrow()

        hayRed = false
        repo.checar(identificada(), TipoDeChecada.FIN_DESCANSO, PIN)
        assertEquals("te-2" to "b-7", dao.todas().single().let { it.timeEntryId to it.descanso })
    }

    @Test fun `antes de iniciar un descanso sube lo que esa persona tenia guardado`() = runBlocking {
        contestaIdentify(turno = "te-1", descanso = true)
        val ana = identificada()
        server.takeRequest()
        contesta = { RespuestaHttp(0, "") }
        repo.checar(ana, TipoDeChecada.FIN_DESCANSO, PIN)
        assertEquals(1, dao.todas().size)

        assertEquals(DESCANSO_PIDE_INTERNET, repo.iniciarDescanso(ana, PIN, "meal").exceptionOrNull()?.message)
        assertEquals("Si su regreso no ha subido, el inicio ni sale: el SERVIDOR diría que sigue en descanso", 1, server.requestCount)

        contesta = { RespuestaHttp(201, """{"success":true,"timeEntryId":"te-1"}""") }
        empiezaElDescanso()
        assertTrue(repo.iniciarDescanso(ana, PIN, "meal").isSuccess)
        assertEquals(0, dao.todas().size)
    }

    @Test fun `una checada que el SERVIDOR ya rechazo no le impide empezar su descanso`() = runBlocking {
        contesta = { RespuestaHttp(409, """{"message":"Ya tienes entrada.","code":"YA_TIENE_ENTRADA"}""") }
        val ana = StaffData(id = "ana", name = "Ana", clockedIn = true, entryId = "te-1", firma = "f")
        repo.checar(ana, TipoDeChecada.ENTRADA, PIN)
        empiezaElDescanso()
        assertTrue(repo.iniciarDescanso(ana, PIN, "meal").isSuccess)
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
        val r = TransporteHttpDeChecadas(client).enviar(fila, byteArrayOf(1, 2), 4_000, conPrisa = false, sinConfirmar = emptyList())

        assertEquals(201, r.code)
        val pedida = server.takeRequest()
        assertTrue("A la sucursal de la fila, no a la de la sesión", pedida.path!!.endsWith("/mobile/venues/venue-9/time-clock/registrar"))
        assertNull("De fondo no tiene prisa", pedida.getHeader(RendirseRapido.HEADER))
        assertEquals(
            Json.parseToJsonElement("""{"tipo":"FIN_DESCANSO","llave":"k-1","firma":"f-1","ocurrioAt":"2026-12-25T15:02:03Z","edadMs":4000,"timeEntryId":"te-1",
                "entradaDeAntes":"e-1","descanso":"b-1","nota":"ya","checkInPhoto":"AQI="}"""),
            Json.parseToJsonElement(pedida.body.readUtf8()),
        )

        server.enqueue(MockResponse().setResponseCode(503))
        TransporteHttpDeChecadas(client).enviar(fila.copy(tipo = "SALIDA", timeEntryId = null), null, null, conPrisa = true, sinConfirmar = listOf("e-1", "e-0"))
        val soloLaLlave = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("El SERVIDOR rechaza el turno y `llaveEntrada` juntos", listOf(null, "e-1", null),
            listOf("timeEntryId", "llaveEntrada", "entradaDeAntes").map { soloLaLlave[it]?.jsonPrimitive?.content })
        assertEquals(Json.parseToJsonElement("""["e-1","e-0"]"""), soloLaLlave["entradasSinConfirmar"])

        hayRed = false
        assertEquals(RespuestaHttp(0, ""), TransporteHttpDeChecadas(client).enviar(fila, null, null, conPrisa = true, sinConfirmar = emptyList()))
    }

    private companion object { const val PIN = "2468" }
}
