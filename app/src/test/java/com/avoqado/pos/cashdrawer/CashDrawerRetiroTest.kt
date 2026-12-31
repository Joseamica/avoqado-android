package com.avoqado.pos.cashdrawer

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ComprobanteDeRetiro
import com.avoqado.pos.cashdrawer.data.ComprobantesDeRetiroPorImprimir
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.cashdrawer.data.ResultadoDelRetiro
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.llaveDelRetiro
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.di.registroDeRed
import com.avoqado.pos.dactilar.HuellaDelPin
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Task 9 del retiro con autorización de gerente: el retiro (con o sin autorización) va por el camino de siempre — fila, cola
 * durable CON su autorización, comprobante en disco y POST — y el replay lo sube con el mismo token. Un rechazo al momento lo
 * deshace todo; un 409 de cierre en proceso no.
 */
class CashDrawerRetiroTest {

    @get:Rule val temporal = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    /** La escritura de la cola truena (disco lleno, la app muere a media escritura). */
    private var fallarAlEscribirLaCola = false
    /** La escritura de la cola «sale bien» pero no queda nada: `encolar` lo detecta al releer. */
    private var ignorarEscriturasDeLaCola = false
    /** Se llama con cada escritura de la cola, ANTES de guardarla: para ver qué había en disco en ese instante. */
    private var alEscribirLaCola: (String?) -> Unit = {}
    private val dao = FakeCashDrawerDao().apply { runBlocking { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) } }
    private val storage = almacenConCola()
    private val store by lazy {
        ComprobantesDeRetiroPorImprimir(PreferenceDataStoreFactory.create(scope = scope, produceFile = { temporal.root.resolve("retiro_comprobantes.preferences_pb") }))
    }
    private val enElCable: MutableList<Request> = java.util.Collections.synchronizedList(mutableListOf())

    @After fun cerrar() { scope.cancel() }

    // MARK: - Andamio

    private fun almacenConCola(colaInicial: String? = null) = mockk<SecureStorage>(relaxed = true).also { st ->
        var cola: String? = colaInicial
        every { st.venueId } returns VENUE_ID
        every { st.venueName } returns "Testarudo Cafe"
        every { st.userId } returns "staff-1"
        every { st.userFirstName } returns "Ana"
        every { st.userLastName } returns "Ruiz"
        every { st.pendingDrawerOpsJson(any()) } answers { cola }
        every { st.setPendingDrawerOpsJson(any(), any()) } answers {
            alEscribirLaCola(secondArg())
            if (fallarAlEscribirLaCola) throw IllegalStateException("no se pudo escribir la cola")
            if (!ignorarEscriturasDeLaCola) cola = secondArg()
        }
    }

    private fun cola(): List<PendingDrawerOp> =
        storage.pendingDrawerOpsJson(VENUE_ID)
            ?.let { Json { ignoreUnknownKeys = true }.decodeFromString(ListSerializer(PendingDrawerOp.serializer()), it) }
            ?: emptyList()

    /** `responder` null = sin red. Guarda cada petición (con sus headers) ANTES de contestar. */
    private fun servidor(responder: (Request) -> Pair<Int, String>?): OkHttpClient = servidor(null, responder)

    private var previa: Int? = null // el código de una respuesta anterior de la misma llamada (un reintento de OkHttp)

    /** [encabezado] va en cada respuesta (p. ej. la marca del reenvío con el PIN del gerente). */
    private fun servidor(encabezado: Pair<String, String>?, responder: (Request) -> Pair<Int, String>?): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            enElCable += request
            val call = llamadaFalsa()
            every { call.execute() } answers {
                val r = responder(request) ?: throw IOException("sin red: ${request.url.encodedPath}")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(r.first).message("x")
                    .apply { encabezado?.let { header(it.first, it.second) } }
                    .apply {
                        previa?.let {
                            priorResponse(Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(it).message("x").build())
                        }
                    }
                    .body(r.second.toResponseBody("application/json".toMediaType())).build()
            }
            call
        }
    }

    private fun repo(client: OkHttpClient, comprobantes: ComprobantesDeRetiroPorImprimir = store) = CashDrawerRepository(
        dao, storage, client, sinCobrosEnCola(), conectividadDePrueba(), database = null, comprobantes = comprobantes,
    )

    private fun retiroDelServidor(authorizedBy: String = "null") =
        """{"success":true,"data":${eventoJson("srv-ev-1", "PAY_OUT", "50.00", note = "Proveedor", localId = "loc-1")},"authorizedBy":$authorizedBy}"""

    private fun comprobante(localId: String = "loc-1") = ComprobanteDeRetiro(
        venueId = VENUE_ID, localId = localId, venueName = "Testarudo Cafe", nombreDelAparato = "Caja 1",
        fechaTexto = "10/11/2026", horaTexto = "13:05", concepto = "Proveedor", amountCents = 5_000,
        hizo = "Ana Ruiz", rolDeQuienHizo = "Cajero", autorizadoPor = "Daniel Pérez",
    )

    private fun retiros() = dao.events.values.filter { it.type == "PAY_OUT" }
    private fun pagoAlRetiro(r: Request) = r.url.encodedPath.endsWith("/pay-out")

    // MARK: - El retiro al momento

    /** hz:66afeac5:D6 (Codex r4 #1): si la sesión se cierra mientras se confirma, el retiro se rechaza o lleva a su autor, nunca sin autor. */
    @Test fun `un retiro nunca queda sin autor si la sesion se cierra al confirmarlo`() = runBlocking {
        var salio = false
        every { storage.venueId } answers { if (salio) null else VENUE_ID.also { salio = true } }   // se cierra justo después de leer dónde
        every { storage.userId } answers { if (salio) null else "staff-1" }

        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1")

        assertTrue("retiro sin autor: ${retiros()}", retiros().all { it.staffId == "staff-1" })
        assertTrue("en la cola sin autor: ${cola()}", cola().all { it.autor == "staff-1" })
    }

    /**
     * hz:fa9f0001:D1 (Codex r1 #3): la fila y la cola del retiro llevan la MISMA hora. Al adoptar otra caja, Room y la cola se parten
     * con esa hora; con dos lecturas del reloj, una caja abierta entre ellas dejaba la fila en A y el envío en B. El disco que tarda
     * hace que las dos lecturas viejas sí difieran.
     */
    @Test fun `la fila y la cola del retiro llevan la misma hora`() = runBlocking {
        val discoLento = object : FakeCashDrawerDao() {
            override suspend fun insertEvent(event: CashDrawerEventEntity) { super.insertEvent(event); Thread.sleep(5) }
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) }

        repoCon(discoLento, servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1")

        val fila = discoLento.events.values.single { it.type == "PAY_OUT" }
        assertEquals("la cola tiene otra hora que la fila: ${cola()}", fila.createdAt, cola().single { it.localId == "loc-1" }.at)
    }

    /** Codex r6 #1: quién y dónde se leen de un golpe, nunca a media salida (autor ya vacío y sucursal todavía puesta). */
    @Test fun `un retiro no se lee a media salida`() = runBlocking {
        val (saliendo, salio) = AtomicBoolean() to AtomicBoolean()
        every { storage.userId } answers { if (saliendo.get()) null else "staff-1" }
        every { storage.venueId } answers { if (salio.get()) null else VENUE_ID }
        val empezo = CountDownLatch(1)
        // `SecureStorage.clearSession` y las entradas son `@Synchronized`: el candado es el propio almacén.
        val salida = thread { synchronized(storage) { saliendo.set(true); empezo.countDown(); Thread.sleep(300); salio.set(true) } }
        empezo.await()

        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1")
        salida.join()

        assertTrue("retiro sin autor: ${retiros()}", retiros().all { it.staffId == "staff-1" })
        assertTrue("en la cola sin autor: ${cola()}", cola().all { it.autor == "staff-1" })
    }

    /** Codex r6 #2: la entrada de efectivo se queda en la sucursal donde se hizo, aunque la sesión se cierre a media consulta. */
    @Test fun `una entrada de efectivo no queda en una cola sin sucursal si la sesion se cierra`() = runBlocking {
        val salio = AtomicBoolean()
        every { storage.venueId } answers { if (salio.get()) null else VENUE_ID }
        every { storage.userId } answers { if (salio.get()) null else "staff-1" }
        val dao = object : FakeCashDrawerDao() {
            override suspend fun getOpenSession(venueId: String, cajaId: String?) =
                super.getOpenSession(venueId, cajaId).also { salio.set(true) }
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) }

        CashDrawerRepository(dao, storage, servidor { null }, sinCobrosEnCola(), conectividadDePrueba(), database = null, comprobantes = store)
            .addPayIn(PAY_IN_CENTS, "Cambio")

        assertEquals(VENUE_ID, dao.events.values.single().venueId)
        assertEquals("staff-1", cola().single().autor)
        verify(exactly = 0) { storage.setPendingDrawerOpsJson("", any()) }
        assertTrue("el POST va a su sucursal: ${enElCable.map { it.url }}", enElCable.all { "/venues/$VENUE_ID/" in it.url.encodedPath })
    }

    /** Codex r7: la caja del aparato se lee UNA vez: si el DUEÑO la cambia en ese instante, el movimiento no cae en la principal. */
    @Test fun `un movimiento no cae en la principal si cambian la caja del aparato al confirmarlo`() = runBlocking {
        fun conCambio(): () -> CajaDelAparato? {
            var lecturas = 0
            return { if (lecturas++ == 0) CajaDelAparato(nombre = "Ninguna", ninguna = true) else CajaDelAparato(id = "caja-2", nombre = "Barra") }
        }
        val repo = repo(servidor { null })
        repo.cajaDelAparato = conCambio()
        val error = runCatching { repo.addPayIn(PAY_IN_CENTS, "Cambio") }.exceptionOrNull()
        assertEquals("No se registró la entrada: no hay una caja abierta.", error?.message)
        repo.cajaDelAparato = conCambio()
        repo.addPayOut(5_000, "Proveedor", localId = "loc-1")

        assertTrue("movimientos en la caja principal: ${dao.events.values}", dao.events.isEmpty())
    }

    /** Codex r5 #2: con varias cajas, tampoco cae en la principal porque la sesión se cerró antes de leer cuál es la de este aparato. */
    @Test fun `un retiro no cae en la caja principal si la sesion se cierra al confirmarlo`() = runBlocking {
        var lecturas = 0
        every { storage.venueId } answers { if (lecturas++ == 0) VENUE_ID else null }
        val repo = repo(servidor { null })
        repo.cajaDelAparato = { if (storage.venueId == null) null else CajaDelAparato(id = "caja-2", nombre = "Barra") }

        repo.addPayOut(5_000, "Proveedor", localId = "loc-1")

        assertTrue("retiro en la caja principal: ${retiros()}", retiros().isEmpty())
    }

    @Test fun `201 confirma, quita la cola y trae el autorizador del servidor`() = runBlocking {
        val r = repo(servidor { 201 to retiroDelServidor("""{"id":"sv-9","name":"Daniel"}""") })
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1")

        val hecho = r as ResultadoDelRetiro.Hecho
        assertTrue(hecho.confirmado)
        assertEquals("Daniel", hecho.autorizadoPor)
        assertEquals("srv-ev-1", hecho.evento.id)
        assertEquals("un solo retiro", 1, retiros().size)
        assertTrue("la cola debía quedar vacía: ${cola()}", cola().isEmpty())
    }

    @Test fun `al confirmarse, el papel del retiro queda ligado al id del servidor para reimprimirlo`() = runBlocking {
        repo(servidor { 201 to retiroDelServidor() })
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertEquals("srv-ev-1", retiros().single().id)
        assertEquals("Daniel Pérez", store.buscar(VENUE_ID, "srv-ev-1")?.autorizadoPor)
    }

    @Test fun `con autorizacion, la peticion lleva X-Permission-Override y la marca de error local`() = runBlocking {
        repo(servidor { 201 to retiroDelServidor() }).addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1")

        val peticion = enElCable.single(::pagoAlRetiro)
        assertEquals("tok-1", peticion.header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertNotNull(peticion.header(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertTrue(peticion.body!!.let { b -> okio.Buffer().also { b.writeTo(it) }.readUtf8() }.contains("\"localId\":\"loc-1\""))
    }

    @Test fun `sin red se guarda y se encola CON su autorizacion, y el replay la manda`() = runBlocking {
        val r = repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1")

        assertEquals(ResultadoDelRetiro.Hecho(retiros().single(), autorizadoPor = null, confirmado = false), r)
        assertEquals("tok-1", cola().single().autorizacion)

        enElCable.clear()
        repo(servidor { 200 to retiroDelServidor() }).reproducirPendientes()

        val reenvio = enElCable.single(::pagoAlRetiro)
        assertEquals("tok-1", reenvio.header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertNotNull(reenvio.header(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
        assertTrue(cola().isEmpty())
        assertEquals(1, retiros().size)
    }

    private fun repoCon(dao: FakeCashDrawerDao, client: OkHttpClient) =
        CashDrawerRepository(dao, storage, client, sinCobrosEnCola(), conectividadDePrueba(), database = null, comprobantes = store)

    private fun entradaDelServidor(localId: String?) =
        """{"success":true,"data":${eventoJson("srv-in", "PAY_IN", "100.00", note = "Cambio", localId = localId)}}"""

    /** hz:b258abec:D3: la app muere a media entrada. Al abrir sale UNA vez en Caja, también sin red, y sube una sola vez. */
    @Test fun `una entrada cortada a la mitad se repone al abrir y sube una vez`() = runBlocking {
        val muere = object : FakeCashDrawerDao() {
            var viva = true
            override suspend fun insertEvent(event: CashDrawerEventEntity) { if (viva) super.insertEvent(event) else throw ProcesoMuerto() }
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) }
        // Otra igual, del mismo importe y minuto, que sí confirmó el SERVIDOR: la cortada no se confunde con ella (Codex r3 #1).
        repoCon(muere, servidor { 201 to entradaDelServidor(null) }).addPayIn(PAY_IN_CENTS, "Cambio")
        muere.viva = false
        runCatching { repoCon(muere, servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio") }
        val llave = cola().single().localId!!
        assertEquals(listOf("srv-in"), muere.events.values.map { it.id })
        muere.viva = true

        val sinRed = repoCon(muere, servidor { null }) // la app vuelve a abrir
        repeat(2) { sinRed.reproducirPendientes() }
        assertEquals(listOf("srv-in", llave), muere.events.values.map { it.id })
        assertEquals(PAY_IN_CENTS to "staff-1", muere.events.getValue(llave).let { it.amountCents to it.staffId })

        val otra = entradaDelServidor(llave).replace("srv-in", "srv-in-2")
        repoCon(muere, servidor { 201 to otra }).reproducirPendientes()
        assertEquals(listOf("srv-in", "srv-in-2"), muere.events.values.map { it.id })
        assertTrue(cola().isEmpty())
    }

    /**
     * Ya confirmada, pero la app murió antes de sacarla de la cola: su fila tiene el id y la hora del SERVIDOR y no se repone otra, por
     * más que difieran los relojes (Codex r3 #1).
     */
    @Test fun `una entrada ya confirmada que sigue en la cola no se repite al abrir`() = runBlocking {
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        dao.events.values.single().let { dao.promoverEvento(it.id, it.copy(id = "srv-in", createdAt = it.createdAt + 3_600_000)) }

        repo(servidor { null }).reproducirPendientes()

        assertEquals(listOf("srv-in"), dao.events.values.map { it.id })
    }

    /** Codex r2 #1: el replay no confirma una entrada que todavía no tiene fila: salía dos veces en «Movimientos». */
    @Test fun `el replay espera a que la entrada que se guarda tenga su fila`() = runBlocking {
        val enLaFila = CountDownLatch(1)
        val seguir = CountDownLatch(1)
        val lenta = object : FakeCashDrawerDao() {
            override suspend fun insertEvent(event: CashDrawerEventEntity) {
                if (event.type == "PAY_IN" && event.id != "srv-in") { enLaFila.countDown(); seguir.await() }
                super.insertEvent(event)
            }
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) }
        // Sin red: los dos envíos (el directo y el del replay) salen, pero ninguno confirma; la base falsa no aguanta dos promociones a la vez.
        val r = repoCon(lenta, servidor { null })

        val entrada = async(Dispatchers.IO) { r.addPayIn(PAY_IN_CENTS, "Cambio") }
        enLaFila.await()
        val replay = async(Dispatchers.IO) { r.reproducirPendientes() }
        Thread.sleep(300)
        assertTrue("se mandó sin fila", enElCable.isEmpty())
        seguir.countDown()
        entrada.await(); replay.await()

        assertTrue("con su fila, sí se manda", enElCable.isNotEmpty())
        assertEquals(listOf(cola().single().localId), lenta.events.values.map { it.id })
        assertFalse(cola().single().sinFila)
    }

    /** Codex r2 #2 y r3 #2: «Intenta de nuevo» sólo si no quedó nada. Si sigue en la cola, dice que no la repita y sale cuando la base sirva. */
    @Test fun `una entrada cuya fila falla dice si hay que repetirla`() = runBlocking {
        val llena = object : FakeCashDrawerDao() {
            var sirve = false
            override suspend fun insertEvent(event: CashDrawerEventEntity) = if (sirve) super.insertEvent(event) else throw IllegalStateException("base llena")
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) }
        val r = repoCon(llena, servidor { null })
        suspend fun aviso() = runCatching { r.addPayIn(PAY_IN_CENTS, "Cambio") }.exceptionOrNull()?.message

        assertEquals("No se pudo guardar la entrada en el aparato. Intenta de nuevo.", aviso())
        assertTrue(cola().isEmpty())

        alEscribirLaCola = { if (it == null) fallarAlEscribirLaCola = true } // ya no se puede sacar de la cola
        assertEquals("La entrada quedó guardada para subir, pero todavía no se puede mostrar. No la registres otra vez.", aviso())
        assertTrue("se mandó", enElCable.isEmpty())

        // Codex r4 #2: vuelve la red y la base sigue sin aceptar: no se manda, o saldría de la cola sin haberse visto nunca.
        alEscribirLaCola = {}
        fallarAlEscribirLaCola = false
        val conRed = repoCon(llena, servidor { 201 to entradaDelServidor(null) })
        conRed.reproducirPendientes()
        assertTrue("se mandó sin fila", enElCable.isEmpty())
        assertEquals(1, cola().size)

        llena.sirve = true
        conRed.reproducirPendientes() // sin reiniciar la app
        assertEquals(listOf("srv-in"), llena.events.values.map { it.id })
        assertTrue(cola().isEmpty())
    }

    /**
     * Codex r7 #1 y r8 #2, con el disco sano: el aparato se liga a la caja que abrió OTRO cajero justo mientras se guarda una entrada. La
     * mudanza espera: ve la entrada completa (cola y fila) y las mueve juntas. Antes podía mover sólo la cola y borrar la caja de la fila.
     */
    @Test fun `la mudanza de la caja espera a que la entrada quede completa`() = runBlocking {
        val enLaFila = CountDownLatch(1)
        val seguir = CountDownLatch(1)
        val lenta = object : FakeCashDrawerDao() {
            override suspend fun insertEvent(event: CashDrawerEventEntity) {
                if (event.type == "PAY_IN") { enLaFila.countDown(); seguir.await() }
                super.insertEvent(event)
            }
        }.apply { insertSession(sesionLocal("prov-1", openedAt = haceMinutos(60))) }
        val r = repoCon(lenta, servidor { if (it.url.encodedPath.endsWith("/current")) 200 to sesionJson("srv-otro", aperturaDelServer) else null })

        val entrada = async(Dispatchers.IO) { runCatching { r.addPayIn(PAY_IN_CENTS, "Cambio") } }
        enLaFila.await()
        val mudanza = async(Dispatchers.IO) { r.syncFromApi() }
        Thread.sleep(300)
        assertTrue("se mudó con la entrada a medias", "prov-1" in lenta.sessions)
        seguir.countDown()
        entrada.await(); mudanza.await()

        val fila = lenta.events.values.single { it.type == "PAY_IN" }
        assertTrue("la entrada quedó en una caja que ya no existe: ${fila.sessionId}", fila.sessionId in lenta.sessions)
    }

    /** Codex r5 #2 y r6 #2: el corte cuenta la entrada que faltaba reponer; si la base no la acepta, no se cierra con un sobrante falso. */
    @Test fun `el cierre cuenta la entrada que faltaba reponer`() = runBlocking {
        val muere = object : FakeCashDrawerDao() {
            var viva = false
            override suspend fun insertEvent(event: CashDrawerEventEntity) {
                if (viva || event.type != "PAY_IN") super.insertEvent(event) else throw ProcesoMuerto()
            }
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60), startingAmountCents = 50_000)) }
        runCatching { repoCon(muere, servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio") }

        assertTrue(runCatching { repoCon(muere, servidor { null }).closeSession("srv-1", 50_000 + PAY_IN_CENTS, null) }.isFailure)
        assertEquals("OPEN", muere.sessions.getValue("srv-1").status)

        muere.viva = true
        repoCon(muere, servidor { null }).closeSession("srv-1", 50_000 + PAY_IN_CENTS, null)

        assertEquals(0, muere.sessions.getValue("srv-1").overShortCents)
    }

    /** Codex r4 #1: si el disco no guardó que su fila ya está, no se manda todavía: confirmada y con la marca, se repondría doble. */
    @Test fun `una entrada que conserva la marca no se manda hasta quitarsela`() = runBlocking {
        var escrituras = 0
        alEscribirLaCola = { fallarAlEscribirLaCola = ++escrituras >= 2 } // se encola; quitarle la marca falla
        repo(servidor { 201 to entradaDelServidor(null) }).addPayIn(PAY_IN_CENTS, "Cambio")
        assertTrue("se mandó con la marca", enElCable.none { it.url.encodedPath.endsWith("/pay-in") })
        assertEquals("sale en Caja", 1, dao.events.size)

        alEscribirLaCola = {}
        fallarAlEscribirLaCola = false
        repo(servidor { 201 to entradaDelServidor(null) }).reproducirPendientes()
        assertEquals(listOf("srv-in"), dao.events.values.map { it.id })
        assertTrue(cola().isEmpty())
    }

    /** Codex r3 #3: la app muere con la fila todavía en la caja provisional: al abrir se va a la caja que tiene su operación. */
    @Test fun `una entrada cortada en la caja provisional se repone en la vigente`() = runBlocking {
        var alias: String? = null
        every { storage.drawerSessionAliasesJson(any()) } answers { alias }
        every { storage.setDrawerSessionAliasesJson(any(), any()) } answers { alias = secondArg() }
        lateinit var antes: CashDrawerRepository
        val muere = object : FakeCashDrawerDao() {
            var viva = false
            override suspend fun insertEvent(event: CashDrawerEventEntity) { super.insertEvent(event); if (!viva) throw ProcesoMuerto() }
            override suspend fun getOpenSession(venueId: String, cajaId: String?) =
                super.getOpenSession(venueId, cajaId).also { antes.guardarAliasDeCaja("prov-1", "srv-9") }
        }.apply { insertSession(sesionLocal("prov-1", openedAt = haceMinutos(60))) }
        antes = repoCon(muere, servidor { null })
        runCatching { antes.addPayIn(PAY_IN_CENTS, "Cambio") }
        val op = cola().single()
        assertTrue(op.sinFila)
        muere.viva = true

        // Codex r4 #3: el alias quedó, pero la caja del servidor todavía no está en el aparato: se queda en la que se ve abierta.
        repoCon(muere, servidor { null }).reproducirPendientes()
        assertEquals("prov-1", muere.events.values.single().sessionId)

        // Con la caja del servidor ya aquí, se va a ella.
        muere.insertSession(sesionLocal("srv-9", openedAt = haceMinutos(60)))
        storage.setPendingDrawerOpsJson(VENUE_ID, Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), listOf(op)))
        repoCon(muere, servidor { null }).reproducirPendientes()
        assertEquals("srv-9", muere.events.values.single().sessionId)
    }

    /** No es una `Exception`: es «el proceso se fue». */
    private class ProcesoMuerto : Error("el proceso murió a media entrada")

    /** Codex r1 #2: la caja recibe su id del servidor justo entre leerla y guardar la fila: la entrada se va con ella, no se queda en la vieja. */
    @Test fun `una entrada no se queda en la caja provisional que se acaba de mudar`() = runBlocking {
        var alias: String? = null
        every { storage.drawerSessionAliasesJson(any()) } answers { alias }
        every { storage.setDrawerSessionAliasesJson(any(), any()) } answers { alias = secondArg() }
        lateinit var repo: CashDrawerRepository
        val dao = object : FakeCashDrawerDao() {
            override suspend fun getOpenSession(venueId: String, cajaId: String?) =
                super.getOpenSession(venueId, cajaId).also { repo.guardarAliasDeCaja("prov-1", "srv-9"); insertSession(sesionLocal("srv-9", openedAt = haceMinutos(60))) }
        }.apply { insertSession(sesionLocal("prov-1", openedAt = haceMinutos(60))) }
        repo = CashDrawerRepository(dao, storage, servidor { null }, sinCobrosEnCola(), conectividadDePrueba(), database = null, comprobantes = store)

        repo.addPayIn(PAY_IN_CENTS, "Cambio")

        assertEquals("srv-9", dao.events.values.single().sessionId)
        assertEquals("srv-9", cola().single().sessionId)
    }

    @Test fun `el reintento de un PAY_IN no cambia`() = runBlocking {
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        enElCable.clear()

        repo(servidor { 200 to """{"success":true,"data":${eventoJson("srv-in", "PAY_IN", "100.00")}}""" }).reproducirPendientes()

        val reenvio = enElCable.single { it.url.encodedPath.endsWith("/pay-in") }
        assertNull(reenvio.header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertNull(reenvio.header(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
    }

    /** Fallo de revisión #2: el teclado global sólo daría un token suelto, que `/pay-out` nunca acepta. */
    @Test fun `un retiro sin autorizacion se reproduce sin token, con marca local`() = runBlocking {
        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1")
        assertNull(cola().single().autorizacion)
        enElCable.clear()

        repo(servidor { 200 to retiroDelServidor() }).reproducirPendientes()

        val reenvio = enElCable.single(::pagoAlRetiro)
        assertNull(reenvio.header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertNotNull(reenvio.header(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
    }

    @Test fun `el primer POST sin token lleva la marca local`() = runBlocking {
        repo(servidor { 201 to retiroDelServidor() }).addPayOut(5_000, "Proveedor", localId = "loc-1")

        val peticion = enElCable.single(::pagoAlRetiro)
        assertNull(peticion.header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        assertNotNull(peticion.header(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
    }

    /** Fallo de revisión #4: nunca un `Hecho(confirmado = false)` sin una operación durable que lo vaya a mandar. */
    @Test fun `si la cola no se puede guardar, se deshace y no se manda nada`() = runBlocking {
        ignorarEscriturasDeLaCola = true
        val r = repo(servidor { 201 to retiroDelServidor() })
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertEquals(ResultadoDelRetiro.Rechazado("No se pudo guardar el retiro en el aparato. Intenta de nuevo."), r)
        assertTrue("quedó la fila", retiros().isEmpty())
        assertTrue("salió el POST", enElCable.none(::pagoAlRetiro))
        assertTrue("quedó el comprobante", store.pendientes(VENUE_ID).isEmpty())
    }

    @Test fun `si falla anotar el comprobante, Rechazado y no queda nada`() = runBlocking {
        val roto = mockk<ComprobantesDeRetiroPorImprimir> {
            coEvery { anotar(any()) } throws IOException("disco lleno")
            coEvery { quitar(any(), any()) } just Runs
        }
        val r = repo(servidor { 201 to retiroDelServidor() }, comprobantes = roto)
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertEquals(ResultadoDelRetiro.Rechazado("No se pudo guardar el retiro en el aparato. Intenta de nuevo."), r)
        assertTrue("quedó la fila", retiros().isEmpty())
        assertTrue("quedó en la cola: ${cola()}", cola().isEmpty())
        assertTrue("salió el POST", enElCable.none(::pagoAlRetiro))
    }

    @Test fun `403 al momento se deshace - ni fila ni cola`() = runBlocking {
        val r = repo(servidor { 403 to """{"error":"Forbidden","message":"Ese código no autoriza este retiro"}""" })
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1")

        assertEquals(ResultadoDelRetiro.Rechazado("Ese código no autoriza este retiro"), r)
        assertTrue("quedó la fila del retiro rechazado", retiros().isEmpty())
        assertTrue("quedó en la cola: ${cola()}", cola().isEmpty())
    }

    /**
     * hz:29f1cd57:D2 (Codex r6 y r7): el dinero ya salió del cajón. Lo que conteste alguien en medio (un filtro de red, la página del WiFi) ni deshace el
     * retiro ni lo da por registrado: se queda guardado y sube después.
     */
    @Test fun `la respuesta que no es de Avoqado ni deshace ni confirma un retiro o una entrada`() = runBlocking {
        // El 200 trae todo lo que traería el de Avoqado: sólo el folio que regresa los distingue, y aquí no regresa el de la petición.
        for ((code, folio) in listOf(403 to null, 200 to null, 200 to "otro-folio")) {
            val enMedio = OkHttpClient.Builder().addInterceptor { c ->
                val cuerpo = if (code == 403) """{"message":"Blocked by corporate proxy","required":"payments:create"}"""
                else if (pagoAlRetiro(c.request())) retiroDelServidor() else entradaDelServidor(null)
                Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                    .apply { folio?.let { header("X-Correlation-ID", it) } }.body(cuerpo.toResponseBody()).build()
            }.build()
            val r = repo(enMedio).addPayOut(5_000, "Proveedor", localId = "loc-$code-$folio")
            assertTrue("$code: $r", r is ResultadoDelRetiro.Hecho && !r.confirmado)
            repo(enMedio).addPayIn(PAY_IN_CENTS, "Cambio")
        }
        assertEquals(3, retiros().size)
        assertEquals("los seis siguen por subir", List(3) { listOf("PAY_OUT", "PAY_IN") }.flatten(), cola().filter { it.rechazadaEn == null }.map { it.kind })
    }

    @Test fun `400, 422 y un 409 cualquiera al momento tambien se deshacen`() = runBlocking {
        for (code in listOf(400, 422, 409)) {
            val r = repo(servidor { code to """{"message":"no ($code)"}""" }).addPayOut(5_000, "Proveedor", localId = "loc-$code")
            assertEquals(ResultadoDelRetiro.Rechazado("no ($code)"), r)
        }
        assertTrue(retiros().isEmpty())
        assertTrue(cola().isEmpty())
    }

    /** Full-testing en la SAMSUNG (15-dic): el SERVIDOR manda «Permission 'payments:create' required»; la cajera lo lee en español. */
    @Test fun `el permiso que pide el servidor sale en español, como en el retiro`() = runBlocking {
        val error = runCatching {
            repo(servidor { 403 to """{"error":"Forbidden","message":"Permission 'payments:create' required","required":"payments:create"}""" })
                .addPayIn(PAY_IN_CENTS, "Cambio")
        }.exceptionOrNull()

        assertEquals(
            "No se registró la entrada: No tienes permiso para hacer esto. Pídele a un administrador que te active «cobrar».",
            error?.message,
        )
        assertTrue(dao.events.values.none { it.type == "PAY_IN" })
    }

    /** hz:fa9f0001:D2: la entrada rechazada al momento (403 sin permiso) ya no se queda sumada al esperado del aparato. */
    @Test fun `una entrada rechazada al momento se deshace y dice por que - ni fila ni cola`() = runBlocking {
        val error = runCatching {
            repo(servidor { 403 to """{"error":"Forbidden","message":"No tienes permiso para registrar entradas","required":"payments:create"}""" })
                .addPayIn(PAY_IN_CENTS, "Cambio")
        }.exceptionOrNull()

        assertTrue("no avisó: $error", error is com.avoqado.pos.cashdrawer.data.EntradaNoRegistrada)
        assertEquals("No se registró la entrada: No tienes permiso para registrar entradas", error?.message)
        assertTrue("quedó la fila: ${dao.events.values}", dao.events.values.none { it.type == "PAY_IN" })
        assertTrue("quedó en la cola: ${cola()}", cola().isEmpty())
    }

    /** Codex r1 #1: un 403 que no es de Avoqado (la página de un proxy o un portal) no la deshace. */
    @Test fun `una entrada con un 403 que no es de Avoqado se queda en Caja y en la cola`() = runBlocking {
        repo(servidor { 403 to "<html><body>Forbidden</body></html>" }).addPayIn(PAY_IN_CENTS, "Cambio")

        assertEquals(1, dao.events.values.count { it.type == "PAY_IN" })
        assertEquals(1, cola().count { it.kind == "PAY_IN" && it.rechazadaEn == null })
    }

    /** Codex r1 #3: si el disco no guarda la marca del rechazo, no se borra la fila (la operación viva subiría sin contarse en Caja). */
    @Test fun `una entrada rechazada cuya marca no se guarda se queda como estaba`() = runBlocking {
        repo(servidor { fallarAlEscribirLaCola = true; 403 to """{"error":"Forbidden","message":"No tienes permiso para registrar entradas","required":"payments:create"}""" }).addPayIn(PAY_IN_CENTS, "Cambio")
        fallarAlEscribirLaCola = false

        assertEquals(1, dao.events.values.count { it.type == "PAY_IN" })
        assertEquals(1, cola().count { it.kind == "PAY_IN" && it.rechazadaEn == null })
    }

    /** Dirección A (Astra): un JSON cualquiera con `message` puede ser de un proxy; sólo el «no» que nombra el permiso la deshace. */
    @Test fun `una entrada con un 403 en JSON que no nombra el permiso se queda en Caja y en la cola`() = runBlocking {
        repo(servidor { 403 to """{"error":"Forbidden","message":"Access denied"}""" }).addPayIn(PAY_IN_CENTS, "Cambio")

        assertEquals(1, dao.events.values.count { it.type == "PAY_IN" })
        assertEquals(1, cola().count { it.kind == "PAY_IN" && it.rechazadaEn == null })
    }

    /**
     * hz:fa9f0001:D2, dirección A: un solo envío por entrada. Mientras el primero sigue en curso (el PIN del gerente esperando), el replay
     * se detiene en ella y no la manda; así el «no» del SERVIDOR se deshace sin que otro envío la haya registrado. Al soltarla, avisa.
     */
    @Test fun `el replay no manda la entrada cuyo primer envio sigue en curso, y al soltarla pide que la cola siga`() = runBlocking {
        val enCurso = CountDownLatch(1)
        val contestar = CountDownLatch(1)
        val r = repo(servidor { req ->
            if (req.url.encodedPath.endsWith("/pay-in")) { enCurso.countDown(); contestar.await() }
            403 to """{"error":"Forbidden","message":"No tienes permiso para registrar entradas","required":"payments:create"}"""
        })
        var avisos = 0
        r.alSoltarUnaEntrada = { avisos++ }

        val entrada = async(Dispatchers.IO) { runCatching { r.addPayIn(PAY_IN_CENTS, "Cambio") } }
        enCurso.await()
        r.reproducirPendientes()
        assertEquals("el replay la mandó otra vez", 1, enElCable.count { it.url.encodedPath.endsWith("/pay-in") })

        contestar.countDown()
        val error = entrada.await().exceptionOrNull()
        assertTrue("no avisó: $error", error is com.avoqado.pos.cashdrawer.data.EntradaNoRegistrada)
        assertTrue("quedó en la cola: ${cola()}", cola().isEmpty())
        assertEquals("la cola detenida no se despertó", 1, avisos)
    }

    /** Codex r3 #2: sólo el «no» por `payments:create` la deshace; otro permiso, un 400/422/409 o un JSON genérico pueden ser de otro. */
    @Test fun `una entrada con otro permiso o un 4xx generico se queda en Caja y en la cola`() = runBlocking {
        val respuestas = listOf(
            403 to """{"error":"Forbidden","message":"No","required":"menu:read"}""",
            400 to """{"message":"Bad request"}""", 422 to """{"message":"Unprocessable"}""", 409 to """{"message":"Conflict"}""",
        )
        for ((code, cuerpo) in respuestas) repo(servidor { code to cuerpo }).addPayIn(PAY_IN_CENTS, "Cambio $code")

        assertEquals(respuestas.size, dao.events.values.count { it.type == "PAY_IN" })
        assertEquals(respuestas.size, cola().count { it.kind == "PAY_IN" && it.rechazadaEn == null })
    }

    /** Codex r3 #1: el «no» que llega tras un reenvío (el PIN del gerente ya gastado, o un 503 reintentado) no prueba que no se registró. */
    @Test fun `una entrada cuyo no llega de un reenvio se queda en Caja y en la cola`() = runBlocking {
        val marca = com.avoqado.pos.core.data.network.ForbiddenInterceptor.CON_AUTORIZACION_HEADER to "1"
        repo(servidor(marca) { 403 to """{"error":"Forbidden","message":"No tienes permiso para registrar entradas","required":"payments:create"}""" })
            .addPayIn(PAY_IN_CENTS, "Cambio")

        assertEquals(1, dao.events.values.count { it.type == "PAY_IN" })
        assertEquals(1, cola().count { it.kind == "PAY_IN" && it.rechazadaEn == null })
    }

    /** Codex r4 #3: el 401 que renovó la sesión pasó antes de ejecutar la operación; el 403 de después sí prueba que no se registró. */
    @Test fun `una entrada rechazada tras renovar la sesion si se deshace, y tras un 503 reintentado no`() = runBlocking {
        val no = """{"error":"Forbidden","message":"No tienes permiso para registrar entradas","required":"payments:create"}"""
        previa = 401
        runCatching { repo(servidor { 403 to no }).addPayIn(PAY_IN_CENTS, "Tras renovar") }
        assertTrue("tras renovar no se deshizo", dao.events.values.none { it.type == "PAY_IN" })

        previa = 503
        repo(servidor { 403 to no }).addPayIn(PAY_IN_CENTS, "Tras un 503")
        assertEquals(1, dao.events.values.count { it.type == "PAY_IN" })
        assertEquals(1, cola().count { it.kind == "PAY_IN" && it.rechazadaEn == null })
    }

    @Test fun `una entrada con 5xx al momento se queda en Caja y en la cola`() = runBlocking {
        repo(servidor { 503 to "{}" }).addPayIn(PAY_IN_CENTS, "Cambio")

        assertEquals(1, dao.events.values.count { it.type == "PAY_IN" })
        assertEquals(1, cola().count { it.kind == "PAY_IN" && it.rechazadaEn == null })
    }

    @Test fun `409 de cierre en proceso no - sigue en cola`() = runBlocking {
        val r = repo(servidor { 409 to """{"code":"SHIFT_CLOSE_IN_PROGRESS","message":"Cerrando turno"}""" })
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1")

        assertEquals(ResultadoDelRetiro.Hecho(retiros().single(), autorizadoPor = null, confirmado = false), r)
        assertEquals("loc-1", cola().single().localId)
        assertEquals("tok-1", cola().single().autorizacion)
    }

    @Test fun `una cola guardada antes de este cambio se sigue leyendo`() {
        val guardadoAntes = """[{"kind":"PAY_OUT","sessionId":"srv-1","amountCents":5000,"note":"pago","localId":"loc-1","at":1756400000000}]"""
        val op = Json { ignoreUnknownKeys = true }.decodeFromString(ListSerializer(PendingDrawerOp.serializer()), guardadoAntes).single()
        assertNull(op.autorizacion)
        assertEquals(5000, op.amountCents)
    }

    @Test fun `la llave del retiro es la misma que la del servidor`() {
        assertEquals("pay-out:loc-1:500000", llaveDelRetiro("loc-1", 500_000))
    }

    // MARK: - El comprobante (Codex r3 #7)

    @Test fun `al llegar el POST ya estan la fila, la cola y el comprobante`() = runBlocking {
        var alLlegar: Triple<Boolean, Boolean, Boolean>? = null
        repo(servidor { peticion ->
            if (pagoAlRetiro(peticion)) {
                alLlegar = Triple(
                    dao.events.containsKey("loc-1"),
                    cola().any { it.localId == "loc-1" },
                    runBlocking { store.pendientes(VENUE_ID) }.any { it.localId == "loc-1" },
                )
            }
            201 to retiroDelServidor()
        }).addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertEquals("al llegar el POST: (fila, cola, comprobante)", Triple(true, true, true), alLlegar)
        // Sigue pendiente, ya con el id que le dio el servidor (para que «Reimprimir» lo encuentre en la fila confirmada).
        assertEquals("el papel sigue pendiente hasta imprimirse", listOf(comprobante().copy(idDelServidor = "srv-ev-1")), store.pendientes(VENUE_ID))
    }

    @Test fun `un rechazo al momento tambien quita el comprobante`() = runBlocking {
        repo(servidor { 403 to """{"message":"no"}""" })
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertTrue(store.pendientes(VENUE_ID).isEmpty())
    }

    /**
     * Fallo de revisión #1: el papel se quita PRIMERO. Si deshacer se interrumpe después (aquí: la cola no se deja escribir), no queda
     * un comprobante que la recuperación imprimiría como reimpresión de un retiro que el servidor rechazó.
     */
    @Test fun `si deshacer el rechazo se interrumpe al quitar la cola, no queda comprobante`() = runBlocking {
        val r = repo(servidor { fallarAlEscribirLaCola = true; 403 to """{"message":"no"}""" })
        runCatching { r.addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante()) }

        assertTrue("quedó el comprobante de un retiro rechazado", store.pendientes(VENUE_ID).isEmpty())
        assertTrue("la fila se borra antes que la operación", retiros().isEmpty())
        assertEquals("la operación sigue (su replay recibirá el rechazo y lo marcará)", "loc-1", cola().single().localId)
    }

    /** Fallo de revisión #1: cerrar la pantalla (cancelar la corrutina) con la respuesta en camino no deja el rechazo a medias. */
    @Test fun `si cancelan la corrutina con la respuesta en camino, el rechazo igual se deshace`() = runBlocking {
        lateinit var trabajo: Job
        val r = repo(servidor { trabajo.cancel(); 403 to """{"message":"no"}""" })
        trabajo = launch { r.addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante()) }
        trabajo.join()

        assertTrue("quedó el comprobante", store.pendientes(VENUE_ID).isEmpty())
        assertTrue("quedó la fila", retiros().isEmpty())
        assertTrue("quedó en la cola: ${cola()}", cola().isEmpty())
    }

    @Test fun `el comprobante de otro negocio no sale en este`() = runBlocking {
        store.anotar(comprobante().copy(venueId = "otro"))
        store.anotar(comprobante("loc-2"))
        assertEquals(listOf("loc-2"), store.pendientes(VENUE_ID).map { it.localId })
        store.quitar(VENUE_ID, "loc-2")
        assertTrue(store.pendientes(VENUE_ID).isEmpty())
    }

    // MARK: - Auditoría final (H6–H11)

    /** H7: el papel va ANTES de publicar la operación. Si anotarlo falla, la operación nunca llegó a la cola: el replay no pudo verla. */
    @Test fun `si falla anotar el comprobante, la operacion nunca llega a la cola`() = runBlocking {
        var colaAlAnotar: List<PendingDrawerOp>? = null
        val roto = mockk<ComprobantesDeRetiroPorImprimir> {
            coEvery { anotar(any()) } answers { colaAlAnotar = cola(); throw IOException("disco lleno") }
            coEvery { quitar(any(), any()) } just Runs
        }
        val r = repo(servidor { 201 to retiroDelServidor() }, comprobantes = roto)
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertEquals(ResultadoDelRetiro.Rechazado("No se pudo guardar el retiro en el aparato. Intenta de nuevo."), r)
        assertEquals("al anotar el papel la operación ya estaba publicada", emptyList<PendingDrawerOp>(), colaAlAnotar)
        assertTrue(cola().isEmpty())
        assertTrue(retiros().isEmpty())
        assertTrue(enElCable.none(::pagoAlRetiro))
    }

    /** H7: si la app muere justo después de publicar la operación (antes del POST), su comprobante ya está en disco. */
    @Test fun `cuando la operacion llega a la cola su comprobante ya esta guardado`() = runBlocking {
        var papelAlPublicar: Boolean? = null
        alEscribirLaCola = { json ->
            if (papelAlPublicar == null && json?.contains("loc-1") == true) {
                papelAlPublicar = runBlocking { store.pendientes(VENUE_ID) }.any { it.localId == "loc-1" }
            }
        }
        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertEquals("al publicar la operación, ¿ya estaba el papel?", true, papelAlPublicar)
        assertEquals("loc-1", cola().single().localId)
    }

    /** H8: el replay se detiene en el retiro «en vuelo»: no manda (ni confirma) uno que addPayOut todavía puede deshacer. */
    @Test fun `el replay no manda el retiro mientras addPayOut lo esta registrando`() = runBlocking {
        val enElPost = CompletableDeferred<Unit>()
        val soltar = java.util.concurrent.CountDownLatch(1)
        val r = repo(servidor { peticion ->
            if (pagoAlRetiro(peticion)) { enElPost.complete(Unit); soltar.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            201 to retiroDelServidor()
        })

        val retiro = async(Dispatchers.IO) { r.addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1") }
        enElPost.await()
        val replay = async(Dispatchers.IO) { r.reproducirPendientes() }
        delay(300) // le da tiempo al replay de colarse, si pudiera
        soltar.countDown()
        retiro.await()
        replay.await()

        assertEquals("el retiro salió dos veces", 1, synchronized(enElCable) { enElCable.count(::pagoAlRetiro) })
        assertTrue(cola().isEmpty())
        assertEquals(1, retiros().size)
    }

    // MARK: - La pantalla contesta en un tope (hz:ae1ef5f1:D1)

    private fun cierre(r: Request) = r.url.encodedPath.endsWith("/close")
    private fun localIdDe(r: Request) =
        Json.parseToJsonElement(okio.Buffer().also { r.body!!.writeTo(it) }.readUtf8()).jsonObject["localId"]!!.jsonPrimitive.content

    /** WiFi bien y el SERVIDOR mudo: la hoja se quedaba ~35 s en «Registrando…». El retiro ya está guardado: contesta en el tope y sube solo. */
    @Test fun `con el SERVIDOR colgado el retiro contesta en el tope, guardado, y la cola lo sube con la misma llave y la misma autorizacion`() = runBlocking {
        val colgado = CountDownLatch(1)
        val r = repo(servidor { colgado.await(); 201 to retiroDelServidor() }).apply { topeDelRetiroMs = 300 }

        val retiro = async(Dispatchers.IO) { r.addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante()) }
        val resultado = withTimeoutOrNull(5_000) { retiro.await() }
        val alContestar = Triple(cola().map { it.localId to it.autorizacion }, retiros().map { it.id }, r.movimientosSinSubir(VENUE_ID))
        colgado.countDown()
        retiro.await()

        assertEquals("no contestó en el tope", false, (resultado as? ResultadoDelRetiro.Hecho)?.confirmado)
        assertEquals("(cola, filas, sin subir)", Triple(listOf("loc-1" to "tok-1"), listOf("loc-1"), 1), alContestar)
        assertEquals("el papel sigue pendiente", listOf("loc-1"), store.pendientes(VENUE_ID).map { it.localId })

        r.reproducirPendientes()

        val envios = synchronized(enElCable) { enElCable.filter(::pagoAlRetiro) }
        assertEquals(listOf("loc-1", "loc-1"), envios.map(::localIdDe))
        assertEquals(listOf("tok-1", "tok-1"), envios.map { it.header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) })
        assertTrue("quedó en la cola: ${cola()}", cola().isEmpty())
        assertEquals("un solo retiro", listOf("srv-ev-1"), retiros().map { it.id })
    }

    /** La cola espera a la red con su candado puesto: el retiro ni siquiera se guardaba hasta que terminara. */
    @Test fun `con la cola colgada el retiro se guarda y contesta sin esperarla`() = runBlocking {
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        val laColaEspera = CountDownLatch(1)
        val colgado = CountDownLatch(1)
        val r = repo(servidor { req ->
            if (pagoAlRetiro(req)) 201 to retiroDelServidor() else { laColaEspera.countDown(); colgado.await(); null }
        })
        val replay = async(Dispatchers.IO) { r.reproducirPendientes() }
        laColaEspera.await()

        val retiro = async(Dispatchers.IO) { r.addPayOut(5_000, "Proveedor", localId = "loc-1") }
        val resultado = withTimeoutOrNull(5_000) { retiro.await() }
        colgado.countDown()
        retiro.await(); replay.await()

        assertEquals("esperó a la cola", true, (resultado as? ResultadoDelRetiro.Hecho)?.confirmado)
        assertEquals("el retiro salió dos veces", 1, synchronized(enElCable) { enElCable.count(::pagoAlRetiro) })
    }

    @Test fun `con la red lenta, dentro del tope, sigue confirmado y con quien autorizo`() = runBlocking {
        val r = repo(servidor { Thread.sleep(400); 201 to retiroDelServidor("""{"id":"sv-9","name":"Daniel"}""") }).apply { topeDelRetiroMs = 4_000 }

        val hecho = r.addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1") as ResultadoDelRetiro.Hecho

        assertEquals(true to "Daniel", hecho.confirmado to hecho.autorizadoPor)
        assertTrue(cola().isEmpty())
    }

    /** El SERVIDOR lo registró y su respuesta se perdió: el reenvío recibe el 200 del original y queda uno. */
    @Test fun `si se pierde la respuesta el reenvio recibe el retiro original y queda uno`() = runBlocking {
        var envios = 0
        val r = repo(servidor { if (++envios == 1) null else 200 to retiroDelServidor() })
        assertEquals(false, (r.addPayOut(5_000, "Proveedor", localId = "loc-1") as ResultadoDelRetiro.Hecho).confirmado)

        r.reproducirPendientes()

        assertEquals(listOf("srv-ev-1"), retiros().map { it.id })
        assertTrue(cola().isEmpty())
    }

    /** Pasado el tope ya se dijo «registrado»: un «no» que llega después no lo borra en silencio, sale el aviso de Caja y deja de restar. */
    @Test fun `un no que llega despues del tope aparta el retiro, avisa en Caja y quita su papel`() = runBlocking {
        val colgado = CountDownLatch(1)
        val r = repo(servidor { colgado.await(); 403 to """{"message":"La autorización ya no es válida."}""" }).apply { topeDelRetiroMs = 300 }
        val retiro = async(Dispatchers.IO) { r.addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante()) }
        val resultado = withTimeoutOrNull(5_000) { retiro.await() }
        colgado.countDown()
        retiro.await()
        assertEquals("no contestó en el tope", false, (resultado as? ResultadoDelRetiro.Hecho)?.confirmado)

        r.reproducirPendientes()

        assertEquals("PAY_OUT_NO_REGISTRADO", dao.events.getValue("loc-1").type)
        assertEquals(listOf("La autorización ya no es válida."), r.operacionesRechazadas().map { it.motivo })
        assertTrue("quedó el papel de un retiro rechazado", store.pendientes(VENUE_ID).isEmpty())
    }

    /** El cierre firma la diferencia: si se adelanta al retiro, el SERVIDOR anota un faltante falso. */
    @Test fun `el cierre no se adelanta a un retiro que sigue viajando, y al soltarlo la cola sigue`() = runBlocking {
        val enElPost = CountDownLatch(1)
        val contestar = CountDownLatch(1)
        val r = repo(servidor { req ->
            when {
                pagoAlRetiro(req) -> { enElPost.countDown(); contestar.await(); 201 to retiroDelServidor() }
                cierre(req) -> 200 to """{"success":true,"data":{}}"""
                else -> null
            }
        })
        var avisos = 0
        r.alSoltarUnaEntrada = { avisos++ }
        val retiro = async(Dispatchers.IO) { r.addPayOut(5_000, "Proveedor", localId = "loc-1") }
        enElPost.await()

        val cerrar = async(Dispatchers.IO) { r.closeSession("srv-1", 45_000, null) }
        withTimeoutOrNull(1_000) { cerrar.await() }
        assertTrue("el cierre se adelantó", synchronized(enElCable) { enElCable.none(::cierre) })
        contestar.countDown()
        retiro.await(); cerrar.await()
        assertEquals("la cola detenida no se despertó", 1, avisos)

        r.reproducirPendientes()
        assertEquals(listOf("pay-out", "close"), synchronized(enElCable) { enElCable.filter { pagoAlRetiro(it) || cierre(it) } }.map { it.url.pathSegments.last() })
    }

    /** Su corte local ya lo contó: borrarlo dejaría el corte sin explicación. Se trata como un «no» de la cola. */
    @Test fun `un retiro rechazado cuando su caja ya se cerro en el aparato se queda como no registrado`() = runBlocking {
        val enElPost = CountDownLatch(1)
        val contestar = CountDownLatch(1)
        val r = repo(servidor { req -> if (pagoAlRetiro(req)) { enElPost.countDown(); contestar.await(); 403 to """{"message":"no"}""" } else null })
        val retiro = async(Dispatchers.IO) { r.addPayOut(5_000, "Proveedor", localId = "loc-1", comprobante = comprobante()) }
        enElPost.await()
        val cerrar = async(Dispatchers.IO) { r.closeSession("srv-1", 45_000, null) }
        withTimeoutOrNull(1_000) { cerrar.await() }
        contestar.countDown()

        assertEquals(ResultadoDelRetiro.Rechazado("no"), retiro.await())
        cerrar.await()
        assertEquals("PAY_OUT_NO_REGISTRADO", dao.events["loc-1"]?.type)
        assertEquals(listOf("no"), r.operacionesRechazadas().map { it.motivo })
        assertTrue("quedó el papel de un retiro rechazado", store.pendientes(VENUE_ID).isEmpty())
    }

    /** «En vuelo» vive en memoria: si la app muere con el envío en curso, la corrida siguiente lo sube. */
    @Test fun `si la app muere con el retiro viajando, la corrida siguiente lo sube con la misma llave`() = runBlocking {
        val enElPost = CountDownLatch(1)
        val colgado = CountDownLatch(1)
        val laQueMuere = repo(servidor { enElPost.countDown(); colgado.await(); null })
        val retiro = async(Dispatchers.IO) { laQueMuere.addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1") }
        enElPost.await()

        repo(servidor { 200 to retiroDelServidor() }).reproducirPendientes()

        assertEquals(listOf("loc-1", "loc-1"), synchronized(enElCable) { enElCable.filter(::pagoAlRetiro) }.map(::localIdDe))
        assertEquals(listOf("srv-ev-1"), retiros().map { it.id })
        assertTrue(cola().isEmpty())
        colgado.countDown()
        retiro.await()
        Unit
    }

    /** Como la entrada: ligarse a la caja de otro aparato mientras se guarda dejaba la fila en una caja y su envío en otra. */
    @Test fun `la mudanza de la caja espera a que el retiro quede completo`() = runBlocking {
        val enLaFila = CountDownLatch(1)
        val seguir = CountDownLatch(1)
        val lenta = object : FakeCashDrawerDao() {
            override suspend fun insertEvent(event: CashDrawerEventEntity) {
                if (event.type == "PAY_OUT") { enLaFila.countDown(); seguir.await() }
                super.insertEvent(event)
            }
        }.apply { insertSession(sesionLocal("prov-1", openedAt = haceMinutos(60))) }
        val r = repoCon(lenta, servidor { if (it.url.encodedPath.endsWith("/current")) 200 to sesionJson("srv-otro", aperturaDelServer) else null })

        val retiro = async(Dispatchers.IO) { r.addPayOut(5_000, "Proveedor", localId = "loc-1") }
        enLaFila.await()
        val mudanza = async(Dispatchers.IO) { r.syncCurrentSession() }
        Thread.sleep(300)
        val seMudoAntes = "prov-1" !in lenta.sessions
        seguir.countDown()
        retiro.await(); mudanza.await()

        assertFalse("se mudó con el retiro a medias", seMudoAntes)
        val fila = lenta.events.values.single { it.type == "PAY_OUT" }
        assertTrue("el retiro quedó en una caja que ya no existe: ${fila.sessionId}", fila.sessionId in lenta.sessions)
        assertEquals("la fila y su envío en cajas distintas", fila.sessionId, cola().single { it.kind == "PAY_OUT" }.sessionId)
    }

    /** H9: el rechazo deja PRIMERO su marca durable; si después no se puede quitar el papel, sigue `Rechazado` y la cola lo dice. */
    @Test fun `si quitar el comprobante falla al deshacer un rechazo, sigue Rechazado y la cola lo marca`() = runBlocking {
        val roto = mockk<ComprobantesDeRetiroPorImprimir> {
            coEvery { anotar(any()) } just Runs
            coEvery { quitar(any(), any()) } throws IOException("disco lleno")
        }
        val r = repo(servidor { 403 to """{"message":"Ese código no autoriza este retiro"}""" }, comprobantes = roto)

        val resultado = r.addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertEquals(ResultadoDelRetiro.Rechazado("Ese código no autoriza este retiro"), resultado)
        assertNotNull("sin la marca del rechazo: ${cola()}", cola().single().rechazadaEn)
        assertEquals(setOf("loc-1"), r.retirosRechazados(VENUE_ID))
    }

    /** H11: tras un 2xx, un error al limpiar la cola no cambia el resultado: el retiro ya está registrado. */
    @Test fun `si quitar la operacion falla tras el 2xx, sigue Hecho y confirmado`() = runBlocking {
        val r = repo(servidor { fallarAlEscribirLaCola = true; 201 to retiroDelServidor("""{"id":"sv-9","name":"Daniel"}""") })
            .addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1")

        val hecho = r as? ResultadoDelRetiro.Hecho ?: throw AssertionError("esperaba Hecho: $r")
        assertTrue(hecho.confirmado)
        assertEquals("srv-ev-1", hecho.evento.id)
        assertEquals("Daniel", hecho.autorizadoPor)
    }

    /** H11: con la misma llave el servidor devuelve el retiro que YA tiene; el aparato se queda con lo que el servidor registró. */
    @Test fun `si el servidor devuelve otro importe para la misma llave, la fila guarda el del servidor`() = runBlocking {
        val yaRegistrado = """{"success":true,"data":${eventoJson("srv-ev-1", "PAY_OUT", "80.00", note = "Bajada", localId = "loc-1")},"authorizedBy":null}"""

        val r = repo(servidor { 200 to yaRegistrado }).addPayOut(5_000, "Proveedor", localId = "loc-1")

        val fila = retiros().single()
        assertEquals("srv-ev-1", fila.id)
        assertEquals(8_000, fila.amountCents)
        assertEquals("Bajada", fila.note)
        assertEquals(fila, (r as ResultadoDelRetiro.Hecho).evento)
    }

    @Test fun `el replay tambien adopta lo que registro el servidor`() = runBlocking {
        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1")
        val yaRegistrado = """{"success":true,"data":${eventoJson("srv-ev-1", "PAY_OUT", "80.00", note = "Bajada", localId = "loc-1")},"authorizedBy":null}"""

        repo(servidor { 200 to yaRegistrado }).reproducirPendientes()

        assertEquals(listOf(Triple("srv-ev-1", 8_000, "Bajada")), retiros().map { Triple(it.id, it.amountCents, it.note) })
    }

    /**
     * Re-revisión (Importante 1): el papel que se quedó porque la impresora falló (H10) no sobrevive a un rechazo del REPLAY. El replay
     * marca el rechazo y quita el papel (mismo orden que H9); «Ya lo vi» también lo quita.
     */
    @Test fun `un rechazo del replay quita el comprobante pendiente, y Ya lo vi tambien`() = runBlocking {
        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())
        assertEquals("el papel sigue pendiente (no se pudo imprimir)", listOf("loc-1"), store.pendientes(VENUE_ID).map { it.localId })

        val r = repo(servidor { 403 to """{"message":"La autorización ya no es válida."}""" })
        r.reproducirPendientes()

        assertNotNull("el rechazo se marca", cola().single().rechazadaEn)
        assertTrue("quedó el papel de un retiro rechazado", store.pendientes(VENUE_ID).isEmpty())

        // Un papel que sobrevivió (otra versión, o un fallo al quitarlo) tampoco sobrevive a «Ya lo vi».
        store.anotar(comprobante())
        r.descartarRechazada(r.operacionesRechazadas().single().localKey)
        assertTrue(cola().isEmpty())
        assertTrue("«Ya lo vi» dejó el papel", store.pendientes(VENUE_ID).isEmpty())
    }

    // MARK: - Lo que el servidor rechaza al volver la red deja de contar (hz:da5edf63:D1)

    private val sinPermiso = 403 to """{"error":"Forbidden","message":"No tienes permiso","required":"payments:create"}"""
    private fun esperado() = runBlocking { repo(servidor { null }).computeExpectedAmount("srv-1", FONDO_CENTS) }
    private fun tipos() = dao.events.values.filter { it.sessionId == "srv-1" }.map { it.type to it.amountCents }

    @Test fun `una entrada rechazada por el replay deja de sumar y su renglon se queda como no registrada`() = runBlocking {
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        assertEquals("sin red sí cuenta", FONDO_CENTS + PAY_IN_CENTS, esperado())

        val r = repo(servidor { sinPermiso })
        r.reproducirPendientes()
        assertEquals("sigue sumando lo que el servidor rechazó", FONDO_CENTS, esperado())
        assertEquals(listOf("PAY_IN_NO_REGISTRADA" to PAY_IN_CENTS), tipos())

        r.descartarRechazada(r.operacionesRechazadas().single().localKey)
        assertEquals("«Ya lo vi» la volvió a sumar", FONDO_CENTS, esperado())
        assertEquals(listOf("PAY_IN_NO_REGISTRADA" to PAY_IN_CENTS), tipos())
    }

    @Test fun `un retiro rechazado por el replay deja de restar y su renglon se queda como no registrado`() = runBlocking {
        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1")
        assertEquals("sin red sí cuenta", FONDO_CENTS - 5_000, esperado())

        val r = repo(servidor { sinPermiso })
        r.reproducirPendientes()
        r.descartarRechazada(r.operacionesRechazadas().single().localKey)

        assertEquals(FONDO_CENTS, esperado())
        assertEquals(listOf("PAY_OUT_NO_REGISTRADO" to 5_000), tipos())
    }

    /** Sin la marca en el disco la operación sigue viva y va a subir: su renglón sigue contando. */
    @Test fun `si la marca del rechazo no se guarda, el movimiento sigue contando`() = runBlocking {
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")

        repo(servidor { fallarAlEscribirLaCola = true; sinPermiso }).reproducirPendientes()
        fallarAlEscribirLaCola = false

        assertNull(cola().single().rechazadaEn)
        assertEquals(FONDO_CENTS + PAY_IN_CENTS, esperado())
    }

    /** La app murió entre la marca y el renglón, o el rechazo es de antes de actualizar: al entrar a Caja, o con «Ya lo vi», se aparta. */
    @Test fun `un rechazo que ya estaba marcado con su renglon sumando se aparta al entrar a Caja y con Ya lo vi`() = runBlocking {
        suspend fun comoAntes() = dao.events.values.toList().forEach { dao.insertEvent(it.copy(type = "PAY_IN")) }
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        val r = repo(servidor { sinPermiso })
        r.reproducirPendientes()

        comoAntes()
        r.reponerEntradasEncoladas()
        assertEquals("al entrar a Caja", FONDO_CENTS, esperado())

        comoAntes()
        r.descartarRechazada(r.operacionesRechazadas().single().localKey)
        assertEquals("con «Ya lo vi»", FONDO_CENTS, esperado())
    }

    /** Si Room no deja apartar el renglón, la tarjeta se queda: quitarla dejaría el movimiento contando para siempre y sin aviso. */
    @Test fun `si el renglon no se puede apartar, Ya lo vi deja el aviso`() = runBlocking {
        var roto = false
        val sinDisco = object : FakeCashDrawerDao() {
            override suspend fun insertEvent(event: CashDrawerEventEntity) { if (roto) throw IOException("disco lleno"); super.insertEvent(event) }
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) }
        repoCon(sinDisco, servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        roto = true
        val r = repoCon(sinDisco, servidor { sinPermiso })
        r.reproducirPendientes()
        r.descartarRechazada(r.operacionesRechazadas().single().localKey)
        assertEquals(1, r.operacionesRechazadas().size)

        roto = false
        r.descartarRechazada(r.operacionesRechazadas().single().localKey)
        assertTrue(r.operacionesRechazadas().isEmpty())
        assertEquals(FONDO_CENTS, r.computeExpectedAmount("srv-1", FONDO_CENTS))
    }

    /** La marca avisa a la pantalla antes de que cambie el renglón: si lee en medio, sólo un aviso DESPUÉS del renglón la saca de la cifra vieja. */
    @Test fun `la pantalla se entera tambien despues de que el renglon dejo de contar`() = runBlocking {
        lateinit var r: CashDrawerRepository
        var avisosAlApartar = -1
        val conAviso = object : FakeCashDrawerDao() {
            override suspend fun insertEvent(event: CashDrawerEventEntity) {
                super.insertEvent(event)
                if (event.type == "PAY_IN_NO_REGISTRADA") avisosAlApartar = r.cambiosDelCajon.value
            }
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) }
        repoCon(conAviso, servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")

        r = repoCon(conAviso, servidor { sinPermiso })
        r.reponerEntradasEncoladas()
        r.reproducirPendientes()

        assertTrue("no se apartó", avisosAlApartar >= 0)
        assertTrue("nadie avisó después de apartar el renglón", r.cambiosDelCajon.value > avisosAlApartar)
    }

    /** El servidor SÍ la tenía (se perdió la respuesta y el reenvío dio 403): su renglón reemplaza al del aparato y vuelve a contar una vez. */
    @Test fun `si el servidor si tenia la entrada rechazada, al sincronizar vuelve a contar una sola vez`() = runBlocking {
        repo(servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        val id = cola().single().localId!!
        repo(servidor { sinPermiso }).reproducirPendientes()

        val caja = sesionJson("srv-1", eventoJson("srv-in", "PAY_IN", "100.00", localId = id))
        repo(servidor { if (it.url.encodedPath.endsWith("/cash-drawer/current")) 200 to caja else null }).syncFromApi()

        assertEquals(listOf("PAY_IN" to PAY_IN_CENTS), tipos())
        assertEquals(FONDO_CENTS + PAY_IN_CENTS, esperado())
        assertTrue("sigue diciendo «no cuenta» de una entrada que sí cuenta: ${cola()}", cola().isEmpty())
    }

    /** Codex r2 #1: si la fusión con el SERVIDOR no termina, la marca se queda: sin ella el renglón gris no tendría explicación. */
    @Test fun `si la caja del servidor no se alcanza a guardar, el rechazo no se pierde`() = runBlocking {
        val sinDisco = object : FakeCashDrawerDao() {
            override suspend fun insertEvent(event: CashDrawerEventEntity) { if (event.id == "srv-in") throw IOException("se cerró la app"); super.insertEvent(event) }
        }.apply { insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60))) }
        repoCon(sinDisco, servidor { null }).addPayIn(PAY_IN_CENTS, "Cambio")
        val id = cola().single().localId!!
        repoCon(sinDisco, servidor { sinPermiso }).reproducirPendientes()

        val caja = sesionJson("srv-1", eventoJson("srv-in", "PAY_IN", "100.00", localId = id))
        repoCon(sinDisco, servidor { if (it.url.encodedPath.endsWith("/cash-drawer/current")) 200 to caja else null }).syncFromApi()

        assertNotNull("se perdió la marca sin que la entrada volviera a contar", cola().single().rechazadaEn)
    }

    private fun conRechazoDe(llave: String) = storage.setPendingDrawerOpsJson(
        VENUE_ID, """[{"kind":"PAY_IN","sessionId":"srv-1","amountCents":$PAY_IN_CENTS,"localId":"$llave","at":3,"rechazadaEn":4,"motivoDelRechazo":"no"}]""",
    )
    private fun historialCon(eventos: String, llegoDespues: String = "[]") = servidor {
        val ruta = it.url.encodedPath
        when {
            ruta.endsWith("/cash-drawer/current") -> 200 to """{"success":true,"data":null}"""
            ruta.endsWith("/cash-drawer/history") -> 200 to """{"success":true,"sessions":[{"id":"srv-1","venueId":"$VENUE_ID","status":"CLOSED",
                "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(60))}","startingAmount":5000.00,
                "closedByStaffId":"staff-2","closedByName":"Otro","closedAt":"${isoDe(haceMinutos(1))}","actualAmount":5000.00,"overShort":0,
                "events":[$eventos],"llegoDespues":$llegoDespues,"llegoDespuesSiguiente":null,"totalLlegoDespues":0,"diferenciaConLoQueLlego":0}]}"""
            else -> null
        }
    }

    /** Codex r2 #2: la caja cerrada ya estaba aquí con los mismos movimientos; aun así, lo que el SERVIDOR tiene deja de estar rechazado. */
    @Test fun `un rechazo que el historial ya trae confirmado se va aunque la caja no haya cambiado`() = runBlocking {
        dao.insertSession(sesionLocal("srv-1", openedAt = haceMinutos(60)).copy(status = "CLOSED"))
        dao.insertEvent(eventoLocal("srv-in", "srv-1", "PAY_IN", PAY_IN_CENTS))
        conRechazoDe("loc-in")

        repo(historialCon(eventoJson("srv-in", "PAY_IN", "100.00", localId = "loc-in"))).syncFromApi()

        assertTrue("el aviso sigue: ${cola()}", cola().isEmpty())
    }

    /** Codex r2 #2: la caja la cerró otro aparato y el SERVIDOR recibió la entrada tarde: sale en «Llegó después», no en la tarjeta de rechazos. */
    @Test fun `un rechazo que esta en Llego despues se va, y otro que el servidor no tiene se queda`() = runBlocking {
        val tarde = """[{"tipo":"PAY_IN","monto":100,"hora":"${isoDe(haceMinutos(5))}","horaDeRegistro":"${isoDe(haceMinutos(1))}","llave":"loc-in","aparato":null}]"""
        conRechazoDe("loc-in")
        repo(historialCon(eventoJson("srv-cierre", "CLOSE", "5000.00"), tarde)).syncFromApi()
        assertTrue("el aviso sigue: ${cola()}", cola().isEmpty())

        conRechazoDe("loc-otra")
        repo(historialCon(eventoJson("srv-cierre", "CLOSE", "5000.00"), tarde)).syncFromApi()
        assertEquals("se borró uno que el servidor no tiene", listOf("loc-otra"), cola().map { it.localId })
    }

    /** Codex r2 #4: «Reimprimir» saca el mismo papel que se imprimió, también si el retiro pasó por «no registrado». */
    @Test fun `el retiro que el servidor si tenia conserva su papel impreso`() = runBlocking {
        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())
        store.marcarImpreso(comprobante())
        repo(servidor { sinPermiso }).reproducirPendientes()
        assertEquals(listOf("PAY_OUT_NO_REGISTRADO" to 5_000), tipos())

        val caja = sesionJson("srv-1", eventoJson("srv-ev-1", "PAY_OUT", "50.00", localId = "loc-1"))
        repo(servidor { if (it.url.encodedPath.endsWith("/cash-drawer/current")) 200 to caja else null }).syncFromApi()

        assertNotNull("el papel ya no se encuentra con el id del servidor", store.buscar(VENUE_ID, "srv-ev-1"))
    }

    /** Codex r1 #2: el corte que el SERVIDOR ya firmó (lo cerró otro aparato) no se vuelve a sacar, aunque aquí siga un cierre en la cola. */
    @Test fun `la diferencia de un corte que ya firmo el servidor no se toca al apartar un rechazo`() = runBlocking {
        val sinRed = repo(servidor { null })
        sinRed.addPayIn(PAY_IN_CENTS, "Cambio")
        sinRed.closeSession("srv-1", FONDO_CENTS + PAY_IN_CENTS, null)
        val firmada = """{"success":true,"sessions":[{"id":"srv-1","venueId":"$VENUE_ID","deviceName":"Otra caja","status":"CLOSED",
            "openedByStaffId":"staff-1","openedByName":"Ana Ruiz","openedAt":"${isoDe(haceMinutos(60))}","startingAmount":5000.00,
            "closedByStaffId":"staff-2","closedByName":"Otro","closedAt":"${isoDe(haceMinutos(1))}",
            "actualAmount":4990.00,"overShort":-10.00,"closingNote":null,
            "events":[$aperturaDelServer,${eventoJson("srv-cierre", "CLOSE", "4990.00")}]}]}"""
        repo(servidor {
            val ruta = it.url.encodedPath
            when { ruta.endsWith("/cash-drawer/history") -> 200 to firmada; ruta.endsWith("/cash-drawer/current") -> 200 to """{"success":true,"data":null}"""; else -> null }
        }).syncFromApi()
        assertEquals("el historial no trajo el corte del servidor", -1_000, dao.getSession("srv-1")!!.overShortCents)
        assertTrue("el cierre local ya no está en la cola: la prueba no prueba nada", cola().any { it.kind == "CLOSE" })

        repo(servidor { if (it.url.encodedPath.endsWith("/pay-in")) sinPermiso else null }).reproducirPendientes()

        assertNotNull(cola().single { it.kind == "PAY_IN" }.rechazadaEn)
        assertEquals("cambió un corte ya firmado", -1_000, dao.getSession("srv-1")!!.overShortCents)
    }

    /** Codex r3 #1: se cerró aquí sin red y su cierre espera a «Ya lo vi». La diferencia con lo rechazado ya no vale: el Historial no la dice hasta que el SERVIDOR la firme. */
    @Test fun `una caja cerrada sin red no dice la diferencia que contaba con la entrada rechazada`() = runBlocking {
        val sinRed = repo(servidor { null })
        sinRed.addPayIn(PAY_IN_CENTS, "Cambio")
        sinRed.closeSession("srv-1", FONDO_CENTS + PAY_IN_CENTS - 1_000, null)
        assertEquals(-1_000, dao.getSession("srv-1")!!.overShortCents)

        repo(servidor { if (it.url.encodedPath.endsWith("/pay-in")) sinPermiso else null }).reproducirPendientes()

        assertEquals("el Historial dice una diferencia que ya no es", null, dao.getSession("srv-1")!!.overShortCents)
    }

    /** H6: la sucursal y su URL se fijan al empezar. Si a media operación cambia la sucursal, el retiro sigue siendo de la de antes. */
    @Test fun `el POST y la cola son de la sucursal donde empezo el retiro aunque cambie a mitad`() = runBlocking {
        var sucursal = VENUE_ID
        val colas = mutableMapOf<String, String?>()
        val st = mockk<SecureStorage>(relaxed = true).also { s ->
            every { s.venueId } answers { sucursal }
            every { s.userId } returns "staff-1"
            every { s.userFirstName } returns "Ana"
            every { s.userLastName } returns "Ruiz"
            every { s.pendingDrawerOpsJson(any()) } answers { colas[firstArg()] }
            every { s.setPendingDrawerOpsJson(any(), any()) } answers { colas[firstArg()] = secondArg() }
        }
        // La persona cambia de sucursal mientras el retiro se guarda (el primer punto en que addPayOut suspende).
        val cambiaDeSucursal = mockk<ComprobantesDeRetiroPorImprimir> {
            coEvery { anotar(any()) } answers { sucursal = "venue-2" }
            coEvery { quitar(any(), any()) } just Runs
        }
        val r = CashDrawerRepository(
            dao, st, servidor { 201 to retiroDelServidor() }, sinCobrosEnCola(), conectividadDePrueba(), database = null, comprobantes = cambiaDeSucursal,
        ).addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1", comprobante = comprobante())

        assertTrue("esperaba Hecho confirmado: $r", (r as? ResultadoDelRetiro.Hecho)?.confirmado == true)
        val post = enElCable.single(::pagoAlRetiro).url.encodedPath
        assertTrue("el POST salió a otra sucursal: $post", post.contains("/venues/$VENUE_ID/"))
        assertTrue("quedó en la cola de la sucursal de origen: ${colas[VENUE_ID]}", colas[VENUE_ID].isNullOrEmpty() || colas[VENUE_ID] == "[]")
        assertNull("tocó la cola de la otra sucursal", colas["venue-2"])
        assertEquals(VENUE_ID, retiros().single().venueId)
    }

    // MARK: - Lo que cuentan las guardas

    @Test fun `movimientosSinSubir cuenta lo encolado y no lo rechazado`() = runBlocking {
        repo(servidor { null }).addPayOut(5_000, "Proveedor", localId = "loc-1", autorizacion = "tok-1")
        assertEquals(1, repo(servidor { null }).movimientosSinSubir(VENUE_ID))

        repo(servidor { 403 to """{"message":"no"}""" }).reproducirPendientes() // el replay lo marca, no lo borra
        assertNotNull(cola().single().rechazadaEn)
        assertEquals(0, repo(servidor { null }).movimientosSinSubir(VENUE_ID))
        assertEquals(0, repo(servidor { null }).movimientosSinSubir("otro-negocio"))
    }

    /**
     * Fallo de revisión #3: lo que está detrás de una apertura RECHAZADA no lo puede mandar la cola (se ve en Caja con «Reintentar»);
     * contarlo bloquearía cerrar sesión para siempre. Detrás de una apertura sólo pendiente, sí cuenta.
     */
    @Test fun `movimientosSinSubir no cuenta lo que espera a una apertura rechazada`() {
        val cola = """[
            {"kind":"OPEN","sessionId":"s-1","amountCents":50000,"localId":"ev-open-1","at":1,"rechazadaEn":2,"motivoDelRechazo":"no"},
            {"kind":"PAY_OUT","sessionId":"s-1","amountCents":5000,"localId":"loc-1","at":3},
            {"kind":"OPEN","sessionId":"s-2","amountCents":50000,"localId":"ev-open-2","at":4},
            {"kind":"PAY_OUT","sessionId":"s-2","amountCents":5000,"localId":"loc-2","at":5}]"""
        storage.setPendingDrawerOpsJson(VENUE_ID, cola)

        assertEquals("la apertura pendiente y su retiro", 2, repo(servidor { null }).movimientosSinSubir(VENUE_ID))
    }

    // MARK: - «N por sincronizar» (hz:8024bc1c:D40)

    /**
     * D40 (ensayo general, 12-nov): sin internet, la cajera registra un ingreso, un retiro y el cierre, y la banda «N por sincronizar»
     * seguía en 13: el cajón nunca entraba en la cuenta. [CashDrawerRepository.movimientosPorSubir] cuenta lo mismo que las guardas
     * ([CashDrawerRepository.movimientosSinSubir]) y sube y baja con cada escritura de la cola.
     */
    @Test fun `P1 movimientosPorSubir sube con el ingreso, el retiro y el cierre sin red y baja al subir`() = runBlocking {
        var conRed = false
        val r = repo(servidor { req ->
            if (!conRed) null
            else when {
                req.url.encodedPath.endsWith("/pay-in") -> 200 to """{"success":true,"data":${eventoJson("srv-in", "PAY_IN", "100.00")}}"""
                req.url.encodedPath.endsWith("/pay-out") -> 200 to retiroDelServidor()
                req.url.encodedPath.endsWith("/close") -> 200 to sesionJson("srv-1")
                else -> 200 to """{"success":true,"data":{}}"""
            }
        })
        assertEquals(0, r.movimientosPorSubir.value)

        r.addPayIn(PAY_IN_CENTS, "Cambio")
        assertEquals("el ingreso", 1, r.movimientosPorSubir.value)
        r.addPayOut(5_000, "Proveedor", localId = "loc-1")
        assertEquals("el ingreso y el retiro", 2, r.movimientosPorSubir.value)
        r.closeSession(r.getOpenSession()!!.id, FONDO_CENTS, null)
        assertEquals("el ingreso, el retiro y el cierre", 3, r.movimientosPorSubir.value)
        assertEquals("lo mismo que cuentan las guardas", r.movimientosSinSubir(VENUE_ID), r.movimientosPorSubir.value)

        conRed = true
        r.reproducirPendientes()
        assertEquals("todo subió: ${cola()}", 0, r.movimientosSinSubir(VENUE_ID))
        assertEquals("y la banda lo dice", 0, r.movimientosPorSubir.value)
    }

    /** Al arrancar la app o cambiar de sesión, lo que ya estaba en la cola de ESA sucursal se cuenta; lo rechazado no. */
    @Test fun `P1 recontar cuenta la cola guardada de la sucursal de la sesion, sin lo rechazado`() {
        storage.setPendingDrawerOpsJson(VENUE_ID, """[
            {"kind":"PAY_IN","sessionId":"srv-1","amountCents":10000,"localId":"in-1","at":1},
            {"kind":"PAY_OUT","sessionId":"srv-1","amountCents":5000,"localId":"loc-1","at":2,"rechazadaEn":3,"motivoDelRechazo":"no"},
            {"kind":"CLOSE","sessionId":"srv-1","amountCents":500000,"at":4}]""")
        val r = repo(servidor { null })

        r.recontarMovimientosPorSubir()

        assertEquals("el ingreso y el cierre", 2, r.movimientosPorSubir.value)
    }

    /** Codex D40 r1 #2: una cola que no se puede leer no es una cola vacía: la banda se queda con el número que tenía. */
    @Test fun `P1 si la cola no se puede leer, la banda no se va a cero`() {
        storage.setPendingDrawerOpsJson(VENUE_ID, """[{"kind":"PAY_IN","sessionId":"srv-1","amountCents":10000,"localId":"in-1","at":1}]""")
        val r = repo(servidor { null })
        r.recontarMovimientosPorSubir()
        assertEquals(1, r.movimientosPorSubir.value)

        storage.setPendingDrawerOpsJson(VENUE_ID, "{ esto no es una cola")
        r.recontarMovimientosPorSubir()

        assertEquals(1, r.movimientosPorSubir.value)
    }

    // MARK: - El log de depuración (Codex r3 #11)

    @Test fun `el log de depuracion tapa X-Permission-Override`() {
        val lineas = mutableListOf<String>()
        val cliente = OkHttpClient.Builder()
            .addInterceptor(registroDeRed(depuracion = true) { lineas += it })
            .addInterceptor { cadena ->
                Response.Builder().request(cadena.request()).protocol(Protocol.HTTP_1_1).code(201).message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            }
            .build()
        cliente.newCall(
            Request.Builder().url("https://api.test/pay-out")
                .header(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER, "tok-secreto")
                .header("Authorization", "Bearer sesion-secreta")
                .post("{}".toRequestBody("application/json".toMediaType())).build(),
        ).execute().close()

        assertTrue("no se registró nada", lineas.any { it.startsWith(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) })
        assertFalse(lineas.joinToString("\n"), lineas.any { "tok-secreto" in it || "sesion-secreta" in it })
    }

    // MARK: - El PIN pide la autorización atada a ESE retiro

    @Test fun `con llave el cuerpo la lleva, sin llave no`() = runBlocking {
        val sesion = mockk<SecureStorage>(relaxed = true) { every { selloYAccess() } returns (1L to "sesion") }
        val pin = PermissionOverrideRepository(
            sesion,
            servidor { 201 to """{"success":true,"data":{"token":"tok-1","authorizedBy":{"id":"sv-9","name":"Daniel"}}}""" },
        )
        fun cuerpo(r: Request) = Json.parseToJsonElement(okio.Buffer().also { r.body!!.writeTo(it) }.readUtf8()).jsonObject

        assertEquals(OverrideResult.Granted("tok-1", "Daniel", "sv-9"), pin.requestToken(VENUE_ID, "1234", "cash-drawer:pay-out", operationKey = "pay-out:loc-1:5000"))
        assertEquals("pay-out:loc-1:5000", cuerpo(enElCable.last())["operationKey"]?.jsonPrimitive?.content)

        pin.requestToken(VENUE_ID, "1234", "payments:refund")
        assertFalse(cuerpo(enElCable.last()).containsKey("operationKey"))
    }

    @Test fun `Granted trae authorizedById`() = runBlocking {
        val sesion = mockk<SecureStorage>(relaxed = true) { every { selloYAccess() } returns (1L to "sesion") }
        val pin = PermissionOverrideRepository(
            sesion,
            servidor { 201 to """{"success":true,"data":{"token":"tok-1","authorizedBy":{"id":"sv-9","name":"Daniel"}}}""" },
        )
        val r = pin.requestToken(VENUE_ID, "1234", "payments:refund") as OverrideResult.Granted
        assertEquals("sv-9", r.authorizedById)
        assertEquals("Daniel", r.authorizedByName)
    }

    @Test fun `con paraStaffVenueId lo manda, sin él el cuerpo es el de hoy - autorización de gerente`() = runBlocking {
        val sesion = mockk<SecureStorage>(relaxed = true) { every { selloYAccess() } returns (1L to "sesion") }
        val pin = PermissionOverrideRepository(
            sesion,
            servidor { 201 to """{"success":true,"data":{"token":"tok-1","authorizedBy":{"id":"sv-9","name":"Daniel"}}}""" },
        )
        fun crudo(r: Request) = okio.Buffer().also { r.body!!.writeTo(it) }.readUtf8()

        pin.requestToken(VENUE_ID, "1234", "cash-drawer:pay-out", "pay-out:loc-1:5000", HuellaDelPin("csv0000000000000000000001", "crv0000000000000000000001"))
        assertEquals(
            """{"pin":"1234","permission":"cash-drawer:pay-out","operationKey":"pay-out:loc-1:5000","paraStaffVenueId":"csv0000000000000000000001","huellaRevision":"crv0000000000000000000001"}""",
            crudo(enElCable.last()),
        )
        pin.requestToken(VENUE_ID, "1234", "payments:refund", huella = HuellaDelPin("csv0000000000000000000001", "crv0000000000000000000001"))
        assertEquals(
            """{"pin":"1234","permission":"payments:refund","paraStaffVenueId":"csv0000000000000000000001","huellaRevision":"crv0000000000000000000001"}""",
            crudo(enElCable.last()),
        )
        pin.requestToken(VENUE_ID, "1234", "payments:refund")
        assertEquals("""{"pin":"1234","permission":"payments:refund"}""", crudo(enElCable.last()))
        pin.requestToken(VENUE_ID, "1234", "cash-drawer:pay-out", "pay-out:loc-1:5000")
        assertEquals("""{"pin":"1234","permission":"cash-drawer:pay-out","operationKey":"pay-out:loc-1:5000"}""", crudo(enElCable.last()))
    }

    @Test fun `un 422 HUELLA_PIN_VIEJO trae su code y su mensaje - autorización de gerente`() = runBlocking {
        val sesion = mockk<SecureStorage>(relaxed = true) { every { selloYAccess() } returns (1L to "sesion") }
        val pin = PermissionOverrideRepository(
            sesion,
            servidor { 422 to """{"success":false,"code":"HUELLA_PIN_VIEJO","message":"No pude usar tu huella: escribe tu PIN"}""" },
        )
        val r = pin.requestToken(VENUE_ID, "1234", "payments:refund", huella = HuellaDelPin("csv0000000000000000000001", "crv0000000000000000000001"))
        assertEquals(OverrideResult.Failed("No pude usar tu huella: escribe tu PIN", "HUELLA_PIN_VIEJO"), r)
    }

    @Test fun `un 401, 403 y 429 dejan el resultado de hoy y sin code - autorización de gerente`() = runBlocking {
        val sesion = mockk<SecureStorage>(relaxed = true) { every { selloYAccess() } returns (1L to "sesion") }
        var respuesta = 401 to """{"code":"OVERRIDE_INVALID_PIN","message":"x"}"""
        val pin = PermissionOverrideRepository(sesion, servidor { respuesta })
        assertEquals(OverrideResult.WrongPin, pin.requestToken(VENUE_ID, "1234", "payments:refund"))
        respuesta = 401 to """{"message":"Token has expired"}"""
        assertEquals(OverrideResult.Failed("Tu sesión expiró. Vuelve a entrar."), pin.requestToken(VENUE_ID, "1234", "payments:refund"))
        respuesta = 403 to """{"code":"OVERRIDE_INSUFFICIENT","message":"x"}"""
        assertEquals(OverrideResult.Insufficient, pin.requestToken(VENUE_ID, "1234", "payments:refund"))
        respuesta = 429 to "{}"
        assertEquals(OverrideResult.TooManyAttempts, pin.requestToken(VENUE_ID, "1234", "payments:refund"))
        // Un 422 sin code no cambia: el texto de siempre, sin code.
        respuesta = 422 to """{"message":"otra cosa"}"""
        assertEquals(null, (pin.requestToken(VENUE_ID, "1234", "payments:refund") as OverrideResult.Failed).code)
    }
}
