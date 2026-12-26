package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.AperturaNoGuardada
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CODIGO_CAJA_YA_ABIERTA
import com.avoqado.pos.cashdrawer.data.CODIGO_CIERRE_EN_PROCESO
import com.avoqado.pos.cashdrawer.data.DesenlaceDeLaApertura
import com.avoqado.pos.cashdrawer.data.DestinoDeLaOperacion
import com.avoqado.pos.cashdrawer.data.MOTIVO_CAJA_NO_REGISTRADA
import com.avoqado.pos.cashdrawer.data.NO_SE_GUARDO_LA_APERTURA
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.cashdrawer.data.clasificarApertura
import com.avoqado.pos.cashdrawer.data.clasificarRespuestaDelServer
import com.avoqado.pos.cashdrawer.data.codigoDeNegocio
import com.avoqado.pos.cashdrawer.data.colaTrasAdoptarLaCaja
import com.avoqado.pos.cashdrawer.data.leerCajaCreada
import com.avoqado.pos.cashdrawer.data.textoDeAdopcion
import com.avoqado.pos.core.data.local.SecureStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 🔴 LA APERTURA DE LA CAJA ES DURABLE — Task 8b (4-sep-2026), ronda de arreglo 1.
 *
 * El defecto medido: abrir la caja disparaba UN POST y nada más. Sin red, o si el proceso moría
 * entre el toque y la respuesta, el aparato se quedaba con su caja local y el SERVIDOR sin
 * ninguna — así que los cobros de ese día nacían con `shiftId = null` y quedaban fuera de todo
 * turno. Es justo lo que este proyecto existe para arreglar.
 *
 * Cuatro reglas, y cada una tiene su prueba aquí:
 *  1. la intención de abrir se guarda ANTES de tocar la red (encolar en el `catch` es tarde: el
 *     `catch` no corre si el proceso ya murió);
 *  2. al reproducir, la APERTURA sale antes que cualquier movimiento o cierre de esa caja, y una
 *     apertura que no llegó es BARRERA — nada posterior de esa caja se manda;
 *  3. un 409 `CASH_SHIFT_ALREADY_OPEN` no es un rechazo: se pregunta por `/current` y se ADOPTA
 *     la caja del servidor;
 *  4. `SHIFT_CLOSE_IN_PROGRESS` es transitorio: se reintenta y la intención NO desaparece.
 *
 * ⚠️ La prueba que ya se llamaba «apertura encolada sin red» (en la suite de la promoción) NO
 * cubre esto: empieza cuando el POST ya llegó al servicio.
 */
class CashDrawerAperturaDurableTest {

    // MARK: - Andamio

    /** Un `SecureStorage` que de verdad recuerda la cola entre llamadas. */
    private fun almacenConCola(colaInicial: String? = null) = mockk<SecureStorage>(relaxed = true).also { st ->
        var cola: String? = colaInicial
        every { st.venueId } returns VENUE_ID
        every { st.userId } returns "staff-1"
        every { st.userFirstName } returns "Ana"
        every { st.userLastName } returns "Ruiz"
        every { st.pendingDrawerOpsJson(any()) } answers { cola }
        every { st.setPendingDrawerOpsJson(any(), any()) } answers { cola = secondArg() }
        var avisos: String? = null
        every { st.drawerAdoptionNoticesJson(any()) } answers { avisos }
        every { st.setDrawerAdoptionNoticesJson(any(), any()) } answers { avisos = secondArg() }
    }

    private fun cola(st: SecureStorage): List<PendingDrawerOp> =
        st.pendingDrawerOpsJson(VENUE_ID)
            ?.let { Json { ignoreUnknownKeys = true }.decodeFromString(ListSerializer(PendingDrawerOp.serializer()), it) }
            ?: emptyList()

    private fun respuesta(code: Int, body: String, url: String) = Response.Builder()
        .request(Request.Builder().url(url).build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code in 200..299) "OK" else "Error")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    /**
     * Cliente que sabe contestar con CÓDIGOS, no sólo 200. Es lo único que permite ejercitar el
     * 409 y su `code` de negocio, que es donde está toda la decisión nueva.
     */
    private fun clienteConCodigos(
        vararg rutas: Pair<String, Pair<Int, String>>,
        capturadas: MutableList<LlamadaCapturada>? = null,
        alLlamar: (Request) -> Unit = {},
    ): OkHttpClient {
        val porRuta = rutas.toMap()
        return mockk {
            every { newCall(any()) } answers {
                val request = firstArg<Request>()
                val path = request.url.encodedPath
                capturadas?.add(
                    LlamadaCapturada(
                        path = path,
                        body = request.body?.let { c -> okio.Buffer().also { c.writeTo(it) }.readUtf8() } ?: "",
                    ),
                )
                alLlamar(request)
                val configurada = porRuta.entries.firstOrNull { path.endsWith(it.key) }?.value
                val call = llamadaFalsa()
                if (configurada == null) {
                    every { call.execute() } throws IOException("sin red: $path")
                } else {
                    every { call.execute() } returns respuesta(configurada.first, configurada.second, request.url.toString())
                }
                call
            }
        }
    }

    private fun repo(st: SecureStorage, client: OkHttpClient, dao: FakeCashDrawerDao = FakeCashDrawerDao()) =
        CashDrawerRepository(
            dao = dao,
            secureStorage = st,
            client = client,
            pendingCashSales = sinCobrosEnCola(),
            conectividad = conectividadDePrueba(),
        )

    private fun errorJson(code: String, message: String) = """{"message":"$message","code":"$code"}"""

    // MARK: - 1. La intención se guarda ANTES de tocar la red

    /**
     * 🔴 EL PROCESO MUERE JUSTO ANTES DEL POST y la apertura sobrevive.
     *
     * Se simula con un `Error` (no una `Exception`): ningún `catch (e: Exception)` del repositorio
     * lo atrapa, así que es indistinguible de que el proceso se hubiera ido en esa línea. Si la
     * cola se escribiera en el `catch`, aquí quedaría vacía — que es exactamente el defecto.
     */
    @Test
    fun `la apertura queda en la cola aunque el proceso muera antes del POST`() = runTest {
        val st = almacenConCola()
        val repo = repo(st, clienteConCodigos(alLlamar = { throw ProcesoMuerto() }))

        runCatching { repo.openSession(200_000) } // $2,000 de fondo

        val pendientes = cola(st)
        assertEquals("la apertura no sobrevivió a la muerte del proceso: $pendientes", 1, pendientes.size)
        assertEquals("OPEN", pendientes[0].kind)
        assertEquals(200_000, pendientes[0].amountCents)
    }

    /** Sin red, la caja se abre igual EN LOCAL y su apertura queda encolada. */
    @Test
    fun `abrir sin red deja la caja abierta en local y su apertura en la cola`() = runTest {
        val st = almacenConCola()
        val dao = FakeCashDrawerDao()
        val repo = repo(st, clienteConCodigos(), dao)

        val sesion = repo.openSession(200_000)

        assertEquals("OPEN", sesion.status)
        assertEquals(1, dao.sessions.size)
        val pendientes = cola(st)
        assertEquals(1, pendientes.size)
        assertEquals("OPEN", pendientes[0].kind)
        assertEquals("la apertura tiene que nombrar a la caja local", sesion.id, pendientes[0].sessionId)
    }

    /** Y con red la apertura NO se queda en la cola: el servidor ya la tiene. */
    @Test
    fun `abrir con red no deja apertura pendiente`() = runTest {
        val st = almacenConCola()
        val repo = repo(st, clienteConCodigos("/cash-drawer/open" to (201 to sesionJson("srv-1"))))

        repo.openSession(200_000)

        assertTrue("la apertura confirmada siguió en la cola: ${cola(st)}", cola(st).none { it.kind == "OPEN" })
    }

    /**
     * 🔴 Y una cola que NO RECUERDA la apertura ya no abre la caja (cambia a propósito, hz:de3ca3e4:D1, Codex r2 #7 del plan).
     * Antes se intentaba igual con un POST de más; si tampoco había red quedaba una caja local que el servidor nunca iba a
     * conocer y sus cobros salían sin turno. Ahora la cajera ve «No se pudo guardar la apertura. Intenta de nuevo.», no hay
     * fila local y no sale nada a la red. `OpenSessionFailStopTest` cubre el `commit()` en false; aquí, la relectura vacía.
     */
    @Test
    fun `con la cola que no recuerda la apertura no se abre la caja y lo dice`() = runTest {
        val st = mockk<SecureStorage>(relaxed = true).also {
            every { it.venueId } returns VENUE_ID
            every { it.userId } returns "staff-1"
            every { it.pendingDrawerOpsJson(any()) } returns null // nunca recuerda nada
        }
        val dao = FakeCashDrawerDao()
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(st, clienteConCodigos("/cash-drawer/open" to (201 to sesionJson("srv-1")), capturadas = llamadas), dao)

        val error = runCatching { repo.openSession(200_000) }.exceptionOrNull()

        assertTrue("debía decir que no se guardó, fue: $error", error is AperturaNoGuardada)
        assertEquals(NO_SE_GUARDO_LA_APERTURA, error?.message)
        assertTrue("la apertura salió a la red sin estar en la cola: $llamadas", llamadas.none { it.path.endsWith("/open") })
        assertNull("quedó una caja local sin su apertura en la cola", dao.getOpenSession(VENUE_ID, null))
    }

    // MARK: - 2. El orden del replay, y la apertura como barrera

    /**
     * Dentro de UNA caja el orden es el de siempre — apertura → movimiento → cierre — porque ése
     * es el orden en que ocurrieron: la apertura se encola al crear la caja.
     *
     * hz:nube0000:na293737 (17-nov-2026): antes esta prueba guardaba la cola AL REVÉS (cierre, retiro, apertura) y esperaba que
     * el replay la ordenara por `at`. La app no puede escribir eso: `encolar` sólo agrega al final. Lo que sí pasa es que la HORA
     * diga otra cosa (el reloj del aparato se movió), y el orden tiene que seguir siendo el de los hechos.
     */
    @Test
    fun `al reproducir, la apertura va antes que el retiro y que el cierre`() = runTest {
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 200_000, "loc-open", at = 3),
                retiro("prov-1", 5_000, "loc-a", at = 2),
                cierre("prov-1", 25_000, at = 1),
            ),
        )
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (201 to sesionJson("prov-1")),
                "/cash-drawer/pay-out" to (201 to eventoJson("srv-e1", "PAY_OUT", "50.00", localId = "loc-a")),
                "/cash-drawer/close" to (200 to sesionJson("prov-1")),
                capturadas = llamadas,
            ),
        )

        repo.reproducirPendientes()

        val orden = llamadas.map { it.path.substringAfterLast('/') }.filter { it in setOf("open", "pay-out", "close") }
        assertEquals("el orden del replay no es apertura → movimiento → cierre: $orden", listOf("open", "pay-out", "close"), orden)
    }

    /**
     * 🔴 UNA APERTURA QUE NO LLEGÓ ES BARRERA. Sin ella el servidor no conoce la caja: mandar el
     * retiro o el cierre encima no puede producir más que un número que miente.
     */
    @Test
    fun `una apertura sin confirmar bloquea el retiro y el cierre de esa caja`() = runTest {
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 200_000, "loc-open", at = 1),
                retiro("prov-1", 5_000, "loc-a", at = 2),
                cierre("prov-1", 25_000, at = 3),
            ),
        )
        val llamadas = mutableListOf<LlamadaCapturada>()
        // Nada configurado ⇒ el POST de apertura revienta como "sin red".
        val repo = repo(st, clienteConCodigos(capturadas = llamadas))

        repo.reproducirPendientes()

        assertTrue("se intentó la apertura, como debe ser", llamadas.any { it.path.endsWith("/open") })
        assertFalse("el retiro se mandó sin que el server conociera la caja: $llamadas", llamadas.any { it.path.endsWith("/pay-out") })
        assertFalse("el cierre se mandó sin que el server conociera la caja: $llamadas", llamadas.any { it.path.endsWith("/close") })
        assertEquals("nada se perdió de la cola", 3, cola(st).size)
    }

    /**
     * 🔴 EL DEFECTO C1, EN SU FORMA EXACTA: el cierre de la caja A no aterriza y la apertura de la
     * caja B NO puede adelantarse.
     *
     * Con el orden anterior —por TIPO y global— el `OPEN(B)` salía SIEMPRE primero. El servidor,
     * que sólo admite un turno abierto por negocio, LIGA la apertura a la caja A que sigue abierta
     * y contesta 2xx con ELLA; el cliente lo leía como «mi apertura se confirmó», borraba `OPEN(B)`
     * de la cola y mandaba los movimientos de B contra A. Resultado: el arqueo de A firmado con
     * dinero de B, y la caja B sin existir jamás en el servidor — sus cobros nacen con
     * `shiftId = null`, que es el defecto que este proyecto existe para cerrar.
     */
    @Test
    fun `un cierre que no aterriza detiene la apertura de la caja siguiente`() = runTest {
        val st = almacenConCola(
            colaCon(
                apertura("srv-A", 100_000, "loc-open-a", at = 1),
                retiro("srv-A", 5_000, "loc-a", at = 2),
                cierre("srv-A", 95_000, at = 3),
                apertura("prov-B", 200_000, "loc-open-b", at = 4),
                ingreso("prov-B", 3_000, "loc-b", at = 5),
            ),
        )
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (201 to sesionJson("srv-A")),
                "/cash-drawer/pay-out" to (201 to eventoJson("srv-e1", "PAY_OUT", "50.00", localId = "loc-a")),
                // El cierre NO se configura: revienta como "sin red".
                "/cash-drawer/pay-in" to (201 to eventoJson("srv-e2", "PAY_IN", "30.00", localId = "loc-b")),
                capturadas = llamadas,
            ),
        )

        repo.reproducirPendientes()

        val rutas = llamadas.map { it.path.substringAfterLast('/') }
        assertEquals(
            "la corrida tenía que detenerse en el cierre que no aterrizó: $rutas",
            listOf("open", "pay-out", "close"),
            rutas,
        )
        assertTrue(
            "la apertura de la caja B se mandó ANTES del cierre de la A: es C1 — $llamadas",
            llamadas.none { it.body.contains("\"startingAmount\":2000") },
        )
        assertTrue(
            "la apertura de B tiene que seguir viva en la cola: ${cola(st)}",
            cola(st).any { it.kind == "OPEN" && it.sessionId == "prov-B" },
        )
    }

    /** Con todo confirmándose, el orden es el CRONOLÓGICO exacto, sin importar el tipo. */
    @Test
    fun `con todo confirmado el orden es el cronologico exacto`() = runTest {
        val st = almacenConCola(
            colaCon(
                apertura("srv-A", 100_000, "loc-open-a", at = 1),
                retiro("srv-A", 5_000, "loc-a", at = 2),
                cierre("srv-A", 95_000, at = 3),
                apertura("prov-B", 200_000, "loc-open-b", at = 4),
                ingreso("prov-B", 3_000, "loc-b", at = 5),
            ),
        )
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (201 to sesionJson("srv-A")),
                "/cash-drawer/pay-out" to (201 to eventoJson("srv-e1", "PAY_OUT", "50.00", localId = "loc-a")),
                "/cash-drawer/close" to (200 to sesionJson("srv-A")),
                "/cash-drawer/pay-in" to (201 to eventoJson("srv-e2", "PAY_IN", "30.00", localId = "loc-b")),
                capturadas = llamadas,
            ),
        )

        repo.reproducirPendientes()

        assertEquals(
            "el orden del replay no es el cronológico: ${llamadas.map { it.path }}",
            listOf("open", "pay-out", "close", "open", "pay-in"),
            // W1: el 200 sin su corte pide /history al terminar la corrida; es una lectura, no una operación de la cola.
            llamadas.map { it.path.substringAfterLast('/') }.filterNot { it == "history" },
        )
    }

    /**
     * Cuando la apertura SÍ llega, la caja adopta el id del servidor y **la cola se muda con
     * ella**: el retiro que sigue viaja con el id que el servidor conoce, no con el provisional.
     */
    @Test
    fun `al confirmar la apertura, lo que sigue en la cola viaja con el id del servidor`() = runTest {
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 200_000, "loc-open", at = 1),
                retiro("prov-1", 5_000, "loc-a", at = 2),
            ),
        )
        val dao = FakeCashDrawerDao()
        // La caja provisional existe en Room, como después de abrir sin red.
        dao.sessions["prov-1"] = sesionLocal("prov-1")
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (201 to sesionJson("srv-1")),
                "/cash-drawer/pay-out" to (201 to eventoJson("srv-e1", "PAY_OUT", "50.00", localId = "loc-a")),
                capturadas = llamadas,
            ),
            dao,
        )

        repo.reproducirPendientes()

        val retiro = llamadas.first { it.path.endsWith("/pay-out") }
        assertTrue(
            "el retiro viajó con el id provisional: el server contestaría 404 para siempre — ${retiro.body}",
            retiro.body.contains("\"sessionId\":\"srv-1\""),
        )
        assertTrue("la cola debió quedar vacía: ${cola(st)}", cola(st).isEmpty())
    }

    // MARK: - 3. El contrato REAL de `POST /open` — la tabla, fila por fila

    /**
     * 🔴 EL CAMINO QUE DE VERDAD VA A CORRER CONTRA `develop`, y que la versión anterior no
     * probaba: **201 con `cajaCreada: false`**. El servidor no rebota cuando ya hay un turno
     * abierto: LIGA y devuelve la caja que ya estaba. Leerlo como «abriste» era el hallazgo C1.
     */
    @Test
    fun `un 201 con cajaCreada false ADOPTA la caja del servidor y lo dice`() = runTest {
        val st = almacenConCola(colaCon(apertura("prov-1", 200_000, "loc-open", at = 1)))
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1")
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (
                    201 to sesionJson("srv-1", cajaCreada = false, startingAmount = 500.00, openedByName = "Hector Díaz")
                    ),
            ),
            dao,
        )

        repo.reproducirPendientes()

        assertEquals("Room debió quedar con UNA caja, la del servidor: ${dao.sessions.keys}", 1, dao.sessions.size)
        assertEquals("srv-1", dao.sessions.keys.first())
        assertTrue("la apertura ya está en el servidor: sale de la cola", cola(st).none { it.kind == "OPEN" })
        val avisos = repo.cajasAdoptadas()
        assertEquals("adoptar la caja de otro NUNCA es silencioso: $avisos", 1, avisos.size)
        assertEquals("Hector Díaz", avisos[0].openedByName)
        assertEquals("el fondo del servidor", 50_000, avisos[0].fondoServidorCents)
        assertEquals("el fondo que tecleó el cajero", 200_000, avisos[0].fondoLocalCents)
        assertTrue("un ligado NO es un rechazo que avisar en rojo", repo.operacionesRechazadas().isEmpty())
    }

    /**
     * Y lo que sigue en la cola viaja con el id ADOPTADO, no con el provisional.
     *
     * 🔴 La caja ligada es LA MÍA —el `POST` aterrizó y su respuesta se perdió (F2)—, y por eso el
     * cuerpo trae el eco de MI llave (`loc-open`). Es la condición que hace correcta la mudanza:
     * cuando la caja ligada es la de OTRO APARATO, lo de esta caja NO viaja con su id (ver la
     * sección 9), porque el servidor se lo restaría al arqueo ajeno.
     */
    @Test
    fun `tras adoptar por cajaCreada false, el ingreso viaja con el id del servidor`() = runTest {
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 200_000, "loc-open", at = 1),
                ingreso("prov-1", 3_000, "loc-b", at = 2),
            ),
        )
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1")
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (201 to sesionJson("srv-1", cajaCreada = false, localId = "loc-open")),
                "/cash-drawer/pay-in" to (201 to eventoJson("srv-e2", "PAY_IN", "30.00", localId = "loc-b")),
                capturadas = llamadas,
            ),
            dao,
        )

        repo.reproducirPendientes()

        val ingreso = llamadas.first { it.path.endsWith("/pay-in") }
        assertTrue("el ingreso viajó con el id provisional: ${ingreso.body}", ingreso.body.contains("\"sessionId\":\"srv-1\""))
        assertTrue("la cola debió quedar vacía: ${cola(st)}", cola(st).isEmpty())
    }

    /**
     * 🔴 Un 201 con `cajaCreada: true` —o SIN el campo, que es lo que contesta producción hoy— NO
     * saca aviso: es una apertura normal. Confundir «ausente» con `false` le sacaría al cajero un
     * aviso de «adopté la caja de otro» cada mañana contra `main`.
     */
    @Test
    fun `un 201 con cajaCreada true o sin el campo no saca aviso`() = runTest {
        listOf(true, null).forEach { bandera ->
            val st = almacenConCola(colaCon(apertura("prov-1", 200_000, "loc-open", at = 1)))
            val repo = repo(st, clienteConCodigos("/cash-drawer/open" to (201 to sesionJson("srv-1", cajaCreada = bandera))))

            repo.reproducirPendientes()

            assertTrue("cajaCreada=$bandera no puede sacar aviso: ${repo.cajasAdoptadas()}", repo.cajasAdoptadas().isEmpty())
            assertTrue("la apertura debió confirmarse: ${cola(st)}", cola(st).none { it.kind == "OPEN" })
        }
    }

    /** El 409 CON código de `develop` (la carrera de dos aperturas): se pregunta y se adopta. */
    @Test
    fun `un 409 CASH_SHIFT_ALREADY_OPEN adopta la caja del servidor`() = runTest {
        val st = almacenConCola(colaCon(apertura("prov-1", 200_000, "loc-open", at = 1)))
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1")
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno de caja abierto en este negocio.")),
                "/cash-drawer/current" to (200 to sesionJson("srv-1")),
                capturadas = llamadas,
            ),
            dao,
        )

        repo.reproducirPendientes()

        assertTrue("no se preguntó por la caja del servidor: $llamadas", llamadas.any { it.path.endsWith("/current") })
        assertEquals("Room debió quedar con UNA caja, la del servidor: ${dao.sessions.keys}", 1, dao.sessions.size)
        assertEquals("srv-1", dao.sessions.keys.first())
        assertTrue("la apertura debió salir de la cola: ${cola(st)}", cola(st).none { it.kind == "OPEN" })
        assertTrue("un 409 que se adopta NO es un rechazo que avisar", repo.operacionesRechazadas().isEmpty())
        assertEquals("adoptar por /current tampoco es silencioso", 1, repo.cajasAdoptadas().size)
    }

    /**
     * 🔴 EL 409 DE PRODUCCIÓN, QUE NO TRAE `code` (hallazgo C2). `main` contesta
     * `ConflictError('Ya existe una caja abierta…')` sin código, y el manejador sólo incluye `code`
     * si existe: la versión anterior lo clasificaba RECHAZADA y bloqueaba la caja de por vida.
     */
    @Test
    fun `un 409 SIN codigo tambien pregunta y adopta, nunca rechaza`() = runTest {
        val st = almacenConCola(colaCon(apertura("prov-1", 200_000, "loc-open", at = 1)))
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1")
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to """{"message":"Ya existe una caja abierta. Cierra la caja actual antes de abrir una nueva."}"""),
                "/cash-drawer/current" to (200 to sesionJson("srv-1")),
                capturadas = llamadas,
            ),
            dao,
        )

        repo.reproducirPendientes()

        assertTrue("un 409 sin código tiene que preguntar por /current: $llamadas", llamadas.any { it.path.endsWith("/current") })
        assertTrue("y NUNCA marcarse como rechazo: ${repo.operacionesRechazadas()}", repo.operacionesRechazadas().isEmpty())
        assertEquals("srv-1", dao.sessions.keys.first())
    }

    /**
     * 🔴 REINTENTAR, no rechazo (hallazgo I3). «Ya hay un turno abierto» seguido de un `/current`
     * vacío es casi siempre una carrera benigna —otro aparato cerró entre mi 409 y mi GET— y
     * marcarla congelaba la caja para siempre, con el dinero ya dentro del cajón.
     */
    @Test
    fun `un 409 con un current vacio se REINTENTA, no se marca`() = runTest {
        val st = almacenConCola(colaCon(apertura("prov-1", 200_000, "loc-open", at = 1)))
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno de caja abierto en este negocio.")),
                "/cash-drawer/current" to (200 to """{"success":true,"data":null}"""),
            ),
        )

        repo.reproducirPendientes()

        assertTrue("una carrera benigna no puede congelar la caja: ${repo.operacionesRechazadas()}", repo.operacionesRechazadas().isEmpty())
        assertEquals("la apertura no puede desaparecer de la cola", 1, cola(st).size)
        assertEquals("OPEN", cola(st)[0].kind)
    }

    /** Si no se pudo preguntar (`/current` sin red), se REINTENTA: no se inventa un rechazo. */
    @Test
    fun `un 409 con el current sin red se reintenta`() = runTest {
        val st = almacenConCola(colaCon(apertura("prov-1", 200_000, "loc-open", at = 1)))
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno de caja abierto en este negocio.")),
            ),
        )

        repo.reproducirPendientes()

        assertTrue("no se pudo saber nada: marcarlo como rechazo sería mentir", repo.operacionesRechazadas().isEmpty())
        assertEquals("la apertura sigue viva", 1, cola(st).size)
    }

    /**
     * Full-testing en la SAMSUNG (15-dic): el primer envío de una entrada se cortó en la red, la cola la reenvió y el SERVIDOR
     * contestó «Permission 'payments:create' required». La tarjeta «Un movimiento no se registró» lo decía en inglés.
     */
    @Test
    fun `la entrada rechazada en la cola dice su motivo en español`() = runTest {
        val st = almacenConCola(colaCon(apertura("srv-A", 100_000, "loc-open", at = 1), ingreso("srv-A", 10_000, "loc-in", at = 2)))
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (201 to sesionJson("srv-A")),
                "/cash-drawer/pay-in" to (403 to """{"error":"Forbidden","message":"Permission 'payments:create' required","required":"payments:create"}"""),
            ),
        )

        repo.reproducirPendientes()

        val avisos = repo.operacionesRechazadas()
        assertEquals("el cajero tiene que enterarse: $avisos", 1, avisos.size)
        assertEquals(
            "No tienes permiso para hacer esto. Pídele a un administrador que te active «cobrar».",
            avisos[0].motivo,
        )
    }

    /**
     * 🔴 UN RECHAZO DEFINITIVO (403) NO BORRA LA APERTURA (hallazgo I4): la caja existe en el
     * aparato, su cierre queda bloqueado, y la única salida es reintentarla. «Ya lo vi» —que sobre
     * un movimiento cierra el asunto— aquí la borraba y dejaba la caja en un limbo sin salida.
     */
    @Test
    fun `una apertura rechazada se marca, sobrevive a Ya lo vi y se puede reintentar`() = runTest {
        val st = almacenConCola(colaCon(apertura("prov-1", 200_000, "loc-open", at = 1)))
        val repo = repo(
            st,
            clienteConCodigos("/cash-drawer/open" to (403 to """{"message":"No tienes permiso para abrir la caja."}""")),
        )

        repo.reproducirPendientes()

        val avisos = repo.operacionesRechazadas()
        assertEquals("el cajero tiene que enterarse: $avisos", 1, avisos.size)
        assertEquals("OPEN", avisos[0].kind)
        assertEquals("el motivo sale del servidor", "No tienes permiso para abrir la caja.", avisos[0].motivo)

        repo.descartarRechazada(avisos[0].localKey)
        assertEquals("«Ya lo vi» NO puede borrar una apertura: dejaría la caja sin salida", 1, cola(st).size)

        repo.reintentarApertura(avisos[0].localKey)
        assertTrue("reintentar tiene que quitarle la marca", repo.operacionesRechazadas().isEmpty())
        assertEquals("y dejarla viva en la cola", 1, cola(st).size)
    }

    // MARK: - 4. `SHIFT_CLOSE_IN_PROGRESS` es transitorio

    /**
     * 🔴 El servidor está cerrando el turno anterior — dura milisegundos. Con la lista de rechazos
     * por código HTTP a secas (409 ∈ RECHAZOS_DEFINITIVOS) esto se marcaba como rechazo y la
     * intención de abrir desaparecía: el segundo defecto que esta tarea arregla.
     */
    @Test
    fun `SHIFT_CLOSE_IN_PROGRESS se reintenta y la apertura sigue en la cola`() = runTest {
        val st = almacenConCola(colaCon(apertura("prov-1", 200_000, "loc-open", at = 1)))
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CIERRE_EN_PROCESO, "El cierre de turno ya está en proceso.")),
            ),
        )

        repo.reproducirPendientes()

        assertTrue("un transitorio NO es un rechazo: ${repo.operacionesRechazadas()}", repo.operacionesRechazadas().isEmpty())
        val pendientes = cola(st)
        assertEquals("la intención de abrir se perdió", 1, pendientes.size)
        assertEquals("OPEN", pendientes[0].kind)
    }

    // MARK: - La función pura

    /**
     * 🔴 LA TABLA DEL CONTRATO REAL, FILA POR FILA. Medida en las dos ramas del servidor el
     * 4-sep-2026: `develop` liga y manda `cajaCreada`; `main` (producción hoy) rebota con un 409
     * SIN código. La versión anterior de esta tarea se construyó sobre lo contrario.
     */
    @Test
    fun `el clasificador de la apertura sigue el contrato real del servidor`() {
        // develop, caja nueva
        assertEquals(DesenlaceDeLaApertura.CREADA, clasificarApertura(201, null, true))
        // main (producción hoy): el campo no viene, y ese 201 sólo puede ser una caja nueva
        assertEquals("campo ausente NO es false", DesenlaceDeLaApertura.CREADA, clasificarApertura(201, null, null))
        // develop, ya había una caja: LIGA y devuelve la que estaba
        assertEquals(DesenlaceDeLaApertura.LIGADA, clasificarApertura(201, null, false))
        // develop, carrera de dos aperturas
        assertEquals(DesenlaceDeLaApertura.PREGUNTAR_POR_LA_SUYA, clasificarApertura(409, CODIGO_CAJA_YA_ABIERTA, null))
        // 🔴 main: 409 SIN código. Esto es lo que rompía C2.
        assertEquals(DesenlaceDeLaApertura.PREGUNTAR_POR_LA_SUYA, clasificarApertura(409, null, null))
        // y un 409 con un código que no conocemos tampoco es un rechazo
        assertEquals(DesenlaceDeLaApertura.PREGUNTAR_POR_LA_SUYA, clasificarApertura(409, "OTRA_COSA", null))
        // el cierre de turno en curso dura milisegundos
        assertEquals(DesenlaceDeLaApertura.REINTENTAR, clasificarApertura(409, CODIGO_CIERRE_EN_PROCESO, null))
        // rechazos definitivos
        assertEquals(DesenlaceDeLaApertura.RECHAZADA, clasificarApertura(400))
        assertEquals(DesenlaceDeLaApertura.RECHAZADA, clasificarApertura(403))
        assertEquals(DesenlaceDeLaApertura.RECHAZADA, clasificarApertura(422))
        // transitorios
        assertEquals("sin red", DesenlaceDeLaApertura.REINTENTAR, clasificarApertura(0))
        assertEquals(DesenlaceDeLaApertura.REINTENTAR, clasificarApertura(401))
        assertEquals(DesenlaceDeLaApertura.REINTENTAR, clasificarApertura(404))
        assertEquals(DesenlaceDeLaApertura.REINTENTAR, clasificarApertura(408))
        assertEquals(DesenlaceDeLaApertura.REINTENTAR, clasificarApertura(429))
        assertEquals(DesenlaceDeLaApertura.REINTENTAR, clasificarApertura(503))
    }

    /** `cajaCreada` se lee de la LLAVE del cuerpo, y ausente ≠ `false`. */
    @Test
    fun `cajaCreada se lee de la llave y ausente no es false`() {
        assertEquals(true, leerCajaCreada("""{"success":true,"data":{"id":"s1","cajaCreada":true}}"""))
        assertEquals(false, leerCajaCreada("""{"success":true,"data":{"id":"s1","cajaCreada":false}}"""))
        assertEquals(null, leerCajaCreada("""{"success":true,"data":{"id":"s1"}}"""))
        assertEquals("el texto no es una llave", null, leerCajaCreada("""{"message":"cajaCreada false en prosa"}"""))
        assertEquals(null, leerCajaCreada(""))
        assertEquals(null, leerCajaCreada("<html>502 Bad Gateway</html>"))
    }

    /** El aviso de adopción DICE los dos fondos cuando no coinciden, y se acorta cuando sí. */
    @Test
    fun `el texto de la adopcion distingue fondos distintos de fondos iguales`() {
        val distinto = textoDeAdopcion("Hector Díaz", "07:38", fondoServidorCents = 50_000, fondoLocalCents = 200_000)
        assertTrue("tiene que nombrar a quien la abrió: $distinto", distinto.contains("Hector Díaz"))
        assertTrue("y la hora: $distinto", distinto.contains("07:38"))
        assertTrue("el fondo del servidor: $distinto", distinto.contains("$500.00"))
        assertTrue("el fondo que tecleó el cajero: $distinto", distinto.contains("$2,000.00"))
        assertTrue("y que NO se registró: $distinto", distinto.contains("no se registró"))

        val igual = textoDeAdopcion("Hector Díaz", "07:38", fondoServidorCents = 200_000, fondoLocalCents = 200_000)
        assertEquals("Se adoptó la caja abierta por Hector Díaz.", igual)
    }

    /** Los movimientos NO cambian: para ellos un 409 sigue siendo un rechazo definitivo. */
    @Test
    fun `la clasificacion de los movimientos no cambia`() {
        assertEquals(DestinoDeLaOperacion.CONFIRMADA, clasificarRespuestaDelServer("PAY_OUT", 201))
        assertEquals(
            "un cierre en proceso es transitorio para cualquier operación",
            DestinoDeLaOperacion.REINTENTAR,
            clasificarRespuestaDelServer("PAY_OUT", 409, CODIGO_CIERRE_EN_PROCESO),
        )
        assertEquals(
            "«ya hay un turno abierto» sobre un retiro no adopta nada",
            DestinoDeLaOperacion.RECHAZADA,
            clasificarRespuestaDelServer("PAY_OUT", 409, CODIGO_CAJA_YA_ABIERTA),
        )
        assertEquals(DestinoDeLaOperacion.REINTENTAR, clasificarRespuestaDelServer("PAY_OUT", 0))
        assertEquals(DestinoDeLaOperacion.REINTENTAR, clasificarRespuestaDelServer("PAY_OUT", 503))
        assertEquals(DestinoDeLaOperacion.REINTENTAR, clasificarRespuestaDelServer("PAY_OUT", 429))
        assertEquals(DestinoDeLaOperacion.REINTENTAR, clasificarRespuestaDelServer("PAY_OUT", 404))
        assertEquals("un cierre 404 se confirma, como en develop", DestinoDeLaOperacion.CONFIRMADA, clasificarRespuestaDelServer("CLOSE", 404))
        assertEquals(DestinoDeLaOperacion.RECHAZADA, clasificarRespuestaDelServer("PAY_OUT", 400))
    }

    /** El código sale de la LLAVE `code`, nunca del texto del mensaje. */
    @Test
    fun `el codigo de negocio se lee de la llave, no del mensaje`() {
        assertEquals(CODIGO_CAJA_YA_ABIERTA, codigoDeNegocio(errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno")))
        assertEquals(null, codigoDeNegocio("""{"message":"habla de CASH_SHIFT_ALREADY_OPEN en prosa"}"""))
        assertEquals(null, codigoDeNegocio(""))
        assertEquals(null, codigoDeNegocio("<html>502 Bad Gateway</html>"))
        assertEquals(null, codigoDeNegocio("""{"message":"x","code":""}"""))
    }

    // MARK: - 5. Compatibilidad con una cola ya guardada en un aparato de la calle

    /**
     * 🔴 Una cola escrita por la versión ANTERIOR sólo trae CLOSE/PAY_IN/PAY_OUT. Tiene que leerse
     * igual: `OPEN` es un valor más de `kind`, no un campo nuevo. Si esto reventara, un aparato en
     * la calle perdería su cierre encolado al actualizar.
     */
    @Test
    fun `una cola vieja sin aperturas se lee sin reventar`() = runTest {
        val st = almacenConCola(colaCon(retiro("srv-1", 5_000, "loc-a", at = 1), cierre("srv-1", 25_000, at = 2)))
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/pay-out" to (201 to eventoJson("srv-e1", "PAY_OUT", "50.00", localId = "loc-a")),
                "/cash-drawer/close" to (200 to sesionJson("srv-1")),
                capturadas = llamadas,
            ),
        )

        repo.reproducirPendientes()

        assertEquals(
            "una cola sin aperturas se reproduce como siempre: retiro y luego cierre",
            listOf("pay-out", "close"),
            // W1: el 200 sin su corte pide /history al terminar la corrida; es una lectura, no una operación de la cola.
            llamadas.map { it.path.substringAfterLast('/') }.filterNot { it == "history" },
        )
        assertTrue("todo se confirmó: ${cola(st)}", cola(st).isEmpty())
    }

    /** Y un `kind` desconocido de una versión FUTURA tampoco puede tumbar la cola. */
    @Test
    fun `una cola con un kind desconocido no revienta`() = runTest {
        val st = almacenConCola(
            colaCon(
                """{"kind":"ALGO_NUEVO","sessionId":"srv-1","amountCents":100,"at":1}""",
                cierre("srv-1", 25_000, at = 2),
            ),
        )
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(st, clienteConCodigos("/cash-drawer/close" to (200 to sesionJson("srv-1")), capturadas = llamadas))

        repo.reproducirPendientes()

        assertTrue("un tipo desconocido no puede tumbar la corrida", llamadas.isNotEmpty() || cola(st).isNotEmpty())
    }

    /**
     * 🔴 UN `kind` DESCONOCIDO **CON `localId`** NUNCA SE MANDA COMO RETIRO (hallazgo M3).
     *
     * El `else` del enrutador caía en `pay-out`: una versión futura que introdujera un tipo nuevo
     * y luego se degradara publicaría esa operación —el fondo de una apertura, por ejemplo— como
     * dinero SALIENDO del cajón. La prueba anterior no lo veía porque su fila iba sin `localId`,
     * así que salía por un corte anterior y nunca llegaba a la red.
     */
    @Test
    fun `un kind desconocido con localId no se manda como retiro`() = runTest {
        val st = almacenConCola(
            colaCon("""{"kind":"ALGO_NUEVO","sessionId":"srv-1","amountCents":200000,"localId":"loc-x","at":1}"""),
        )
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/pay-out" to (201 to eventoJson("srv-e1", "PAY_OUT", "2000.00", localId = "loc-x")),
                "/cash-drawer/pay-in" to (201 to eventoJson("srv-e1", "PAY_IN", "2000.00", localId = "loc-x")),
                capturadas = llamadas,
            ),
        )

        repo.reproducirPendientes()

        assertTrue("se publicó un tipo desconocido como movimiento de dinero: $llamadas", llamadas.isEmpty())
        val avisos = repo.operacionesRechazadas()
        assertEquals("y tiene que VERSE, no desaparecer: $avisos", 1, avisos.size)
        assertTrue("el motivo tiene que nombrar el tipo: ${avisos[0].motivo}", avisos[0].motivo.contains("ALGO_NUEVO"))
    }

    /**
     * 🔴 M1: la entrada se localiza por su `localId`, no por `(kind, sessionId)`.
     *
     * Adoptar la caja del servidor le CAMBIA el `sessionId` a la fila guardada. Con la identidad
     * vieja, una confirmación posterior no casaba con la fila y el movimiento se quedaba en la cola
     * para siempre; y un rechazo nunca llegaba a registrarse.
     */
    @Test
    fun `tras adoptar, la confirmacion localiza la entrada por su localId`() = runTest {
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 200_000, "loc-open", at = 1),
                retiro("prov-1", 5_000, "loc-a", at = 2),
            ),
        )
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1")
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (201 to sesionJson("srv-1")),
                "/cash-drawer/pay-out" to (201 to eventoJson("srv-e1", "PAY_OUT", "50.00", localId = "loc-a")),
            ),
            dao,
        )

        repo.reproducirPendientes()

        assertTrue("nada pudo quedarse en la cola: ${cola(st)}", cola(st).isEmpty())
    }

    /**
     * 🔴 I2: ADOPTAR UNA CAJA QUE ESTE APARATO YA CERRÓ NO PUEDE CREAR UNA SEGUNDA CAJA ABIERTA.
     *
     * Abrir sin red por la mañana y cerrar sin red por la noche —el escenario del ICP— dejaba la
     * caja del servidor entrando a Room OPEN y vacía junto a la local cerrada: la caja FANTASMA.
     * Y el conteo del cajero se perdía de la pantalla.
     */
    @Test
    fun `adoptar sobre una caja ya cerrada en local no deja una caja fantasma`() = runTest {
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 200_000, "loc-open", at = 1),
                cierre("prov-1", 195_000, at = 2),
            ),
        )
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1").copy(
            status = "CLOSED",
            closedAt = System.currentTimeMillis(),
            actualAmountCents = 195_000,
        )
        val repo = repo(
            st,
            // El servidor devuelve MI caja, todavía ABIERTA (no sabe del cierre). El eco de la llave
            // (`loc-open`) es lo que dice que es la mía: sin él, aplicarle mi conteo firmaría el
            // arqueo de la caja de OTRO aparato, que es justo lo que la sección 9 impide.
            clienteConCodigos("/cash-drawer/open" to (201 to sesionJson("srv-1", cajaCreada = false, localId = "loc-open"))),
            dao,
        )

        repo.reproducirPendientes()

        val abiertas = dao.sessions.values.filter { it.status == "OPEN" }
        assertTrue("quedó una caja fantasma abierta: ${dao.sessions.values.map { it.id to it.status }}", abiertas.isEmpty())
        assertEquals("y el conteo del cajero tiene que sobrevivir", 195_000, dao.sessions.values.first { it.id == "srv-1" }.actualAmountCents)
        assertTrue(
            "el cierre encolado tiene que quedar nombrando a la caja del servidor: ${cola(st)}",
            cola(st).any { it.kind == "CLOSE" && it.sessionId == "srv-1" },
        )
    }


    // MARK: - 9. La caja AJENA no se lleva mi dinero (adopción por 409, 5-sep-2026)

    /**
     * 🔴 EL DEFECTO DE DINERO: adoptar la caja de OTRO APARATO mudaba a ella el retiro que este
     * cajero hizo ANTES de que esa caja existiera, y el servidor —que sólo comprueba el venue— se
     * lo restaba al esperado de esa caja: un FALTANTE FABRICADO del tamaño exacto del retiro.
     *
     * El caso, medido sobre el código publicado (Android 2.18.0 / iOS 1.10): la tablet abre sin red
     * a las 10:22, hace un retiro de $50 a las 10:30, y a las 12:00 otro aparato abre la caja del
     * negocio. Al reconectar, el `POST /open` de la tablet recibe 409, `/current` devuelve la caja
     * AJENA, y la excepción de la ventana (F3) se decidía con el ID LOCAL —«¿es la caja cuya
     * apertura estoy reproduciendo?»— en vez de con la IDENTIDAD —«¿es MI caja?»—. Con `desde = 0`
     * todo se mudaba, incluida la cola.
     *
     * La identidad la contesta la LLAVE del eco (N1): el evento OPEN de la caja del servidor trae
     * la `localId` con la que se guardó, y aquí es la de OTRO aparato.
     */
    @Test
    fun `P1 al adoptar la caja de otro aparato por 409 el retiro previo NO se muda ni se manda con su id`() = runTest {
        val abrio = haceMinutos(120) // 10:22, sin red
        val saco = haceMinutos(110) // 10:30, el retiro de $50, sin red
        val ajena = haceMinutos(60) // 12:00, otro aparato abre la caja del negocio
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 50_000, "ev-open", at = abrio),
                retiro("prov-1", 5_000, "ev-retiro", at = saco),
            ),
        )
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1").copy(openedAt = abrio, startingAmountCents = 50_000)
        dao.events["ev-open"] = eventoLocal("ev-open", "prov-1", "OPEN", 50_000, createdAt = abrio)
        dao.events["ev-retiro"] = eventoLocal("ev-retiro", "prov-1", "PAY_OUT", 5_000, note = "vale", createdAt = saco)

        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno de caja abierto en este negocio.")),
                "/cash-drawer/current" to (
                    200 to sesionJson(
                        "srv-ajena",
                        eventoJson("srv-open", "OPEN", "300.00", localId = "llave-de-la-otra-tablet", createdAt = ajena),
                        openedAt = ajena,
                        startingAmount = 300.00,
                    )
                    ),
                capturadas = llamadas,
            ),
            dao,
        )

        repo.reproducirPendientes()

        assertEquals("el retiro no puede colgar de la caja de otro aparato", "prov-1", dao.events["ev-retiro"]?.sessionId)
        assertTrue(
            "el retiro se mandó con el sessionId ajeno: ${llamadas.map { it.path }}",
            llamadas.none { it.path.endsWith("/pay-out") },
        )
        assertTrue(
            "la cola no puede nombrar la caja ajena: ${cola(st)}",
            cola(st).filter { it.kind == "PAY_OUT" }.all { it.sessionId == "prov-1" },
        )
        assertEquals("la provisional con dinero propio se conserva CERRADA", "CLOSED", dao.sessions["prov-1"]?.status)
        assertEquals("la cajera la lee en el Historial: ni códigos ni inglés", "El negocio ya tenía otra caja abierta", dao.sessions["prov-1"]?.closingNote)
        assertTrue("el retiro sigue colgado de su caja", dao.getSessionEvents("prov-1").any { it.id == "ev-retiro" })
        assertEquals(
            "el esperado de la caja ajena no puede llevar mi retiro",
            30_000,
            repo.computeExpectedAmount("srv-ajena", 30_000),
        )
        assertTrue("la apertura que recibió el 409 se descarta: ya hay caja", cola(st).none { it.kind == "OPEN" })
        assertEquals("adoptar la caja de OTRO nunca es silencioso", 1, repo.cajasAdoptadas().size)
    }

    /**
     * 🔴 Y el movimiento que se quedó sin caja se DICE: su caja nunca existió en el servidor, así
     * que nunca se va a poder mandar. Dejarlo en la cola lo haría dar vueltas contra un 404 eterno
     * —deteniendo la corrida entera en cada pasada—; borrarlo sería un descarte en silencio.
     */
    @Test
    fun `P1 el movimiento que se quedo sin caja se marca para que el cajero lo vea antes de cerrar`() = runTest {
        val abrio = haceMinutos(120)
        val saco = haceMinutos(110)
        val ajena = haceMinutos(60)
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 50_000, "ev-open", at = abrio),
                retiro("prov-1", 5_000, "ev-retiro", at = saco),
            ),
        )
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1").copy(openedAt = abrio, startingAmountCents = 50_000)
        dao.events["ev-open"] = eventoLocal("ev-open", "prov-1", "OPEN", 50_000, createdAt = abrio)
        dao.events["ev-retiro"] = eventoLocal("ev-retiro", "prov-1", "PAY_OUT", 5_000, createdAt = saco)

        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno de caja abierto en este negocio.")),
                "/cash-drawer/current" to (
                    200 to sesionJson(
                        "srv-ajena",
                        eventoJson("srv-open", "OPEN", "300.00", localId = "llave-de-la-otra-tablet", createdAt = ajena),
                        openedAt = ajena,
                        startingAmount = 300.00,
                    )
                    ),
            ),
            dao,
        )

        repo.reproducirPendientes()

        val avisadas = repo.operacionesRechazadas()
        assertEquals("el retiro huérfano tiene que ser visible: $avisadas", 1, avisadas.size)
        assertEquals("PAY_OUT", avisadas.first().kind)
        assertEquals(5_000, avisadas.first().amountCents)
        assertTrue("el motivo tiene que explicar que su caja no quedó registrada: ${avisadas.first().motivo}", avisadas.first().motivo.isNotBlank())
    }

    /**
     * 🔴 F3 SIGUE VERDE, que es la otra mitad: cuando el 409 devuelve MI PROPIA caja —el `POST`
     * aterrizó y su respuesta se perdió—, la llave del eco coincide y TODO se muda sin ventana,
     * incluida la venta hecha sin red antes de que el servidor registrara la apertura.
     */
    @Test
    fun `F3 si la caja del 409 es la MIA todo se muda sin ventana y no hay adopcion que avisar`() = runTest {
        val abrio = haceMinutos(120)
        val vendio = haceMinutos(110)
        val registrada = haceMinutos(60) // el servidor la estampó con la hora del replay
        val st = almacenConCola(colaCon(apertura("prov-1", 50_000, "ev-open", at = abrio)))
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1").copy(openedAt = abrio, startingAmountCents = 50_000)
        dao.events["ev-open"] = eventoLocal("ev-open", "prov-1", "OPEN", 50_000, createdAt = abrio)
        dao.events["venta-80"] = eventoLocal("venta-80", "prov-1", "CASH_SALE", 8_000, orderId = "o-1", createdAt = vendio)

        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno de caja abierto en este negocio.")),
                "/cash-drawer/current" to (
                    200 to sesionJson(
                        "srv-1",
                        eventoJson("srv-open", "OPEN", "500.00", localId = "ev-open", createdAt = registrada),
                        openedAt = registrada,
                        startingAmount = 500.00,
                    )
                    ),
            ),
            dao,
        )

        repo.reproducirPendientes()

        assertEquals("la venta hecha sin red tiene que contar en la caja del servidor", "srv-1", dao.events["venta-80"]?.sessionId)
        assertEquals("el esperado del cajero tiene que incluir la venta", 58_000, repo.computeExpectedAmount("srv-1", 50_000))
        assertTrue("mi propia caja no es una adopción: no se avisa", repo.cajasAdoptadas().isEmpty())
        assertTrue("y no hay nada que marcar", repo.operacionesRechazadas().isEmpty())
    }

    /**
     * 🔴 EL CIERRE NUNCA VIAJA A LA CAJA DE OTRO. Cerrar sin red y que el servidor ligue la apertura
     * a la caja de otro aparato firmaría SU arqueo con MI conteo — el defecto C1 por la puerta de al
     * lado. La caja del negocio se queda ABIERTA (lo está: la abrió alguien más) y mi cierre local
     * se conserva con su conteo, marcado para que el cajero lo vea.
     */
    @Test
    fun `P1 el cierre hecho sin red no firma el arqueo de la caja de otro aparato`() = runTest {
        val abrio = haceMinutos(180)
        val cerro = haceMinutos(30)
        val ajena = haceMinutos(60)
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 50_000, "ev-open", at = abrio),
                cierre("prov-1", 45_000, at = cerro),
            ),
        )
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1").copy(openedAt = abrio, startingAmountCents = 50_000)
        dao.events["ev-open"] = eventoLocal("ev-open", "prov-1", "OPEN", 50_000, createdAt = abrio)

        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno de caja abierto en este negocio.")),
                "/cash-drawer/current" to (
                    200 to sesionJson(
                        "srv-ajena",
                        eventoJson("srv-open", "OPEN", "300.00", localId = "llave-de-la-otra-tablet", createdAt = ajena),
                        openedAt = ajena,
                        startingAmount = 300.00,
                    )
                    ),
                "/cash-drawer/close" to (200 to """{"success":true}"""),
                capturadas = llamadas,
            ),
            dao,
        )

        repo.reproducirPendientes()

        assertTrue("mi conteo no puede cerrar la caja de otro: ${llamadas.map { it.path }}", llamadas.none { it.path.endsWith("/close") })
        assertEquals("la caja del negocio sigue abierta: la abrió otro aparato", "OPEN", dao.sessions["srv-ajena"]?.status)
        assertTrue(
            "el cierre huérfano tiene que ser visible antes de cerrar",
            repo.operacionesRechazadas().any { it.kind == "CLOSE" && it.sessionId == "prov-1" },
        )
    }

    // MARK: - 10. La regla PURA de la cola tras adoptar

    /** Caja MÍA (`ventana = null`): se muda TODO, como siempre. */
    @Test
    fun `la caja propia muda la cola entera`() {
        val cola = listOf(
            PendingDrawerOp("OPEN", "prov-1", 50_000, null, "a", 10),
            PendingDrawerOp("PAY_OUT", "prov-1", 5_000, null, "b", 20),
            PendingDrawerOp("CLOSE", "prov-1", 45_000, null, null, 30),
            PendingDrawerOp("PAY_IN", "otra", 1_000, null, "c", 40),
        )

        val nueva = colaTrasAdoptarLaCaja(cola, "prov-1", "srv-1", ventana = null, ahora = 99, cierreViaja = true)

        assertEquals(listOf("srv-1", "srv-1", "srv-1", "otra"), nueva.map { it.sessionId })
        assertTrue("nada se marca cuando la caja es mía", nueva.none { it.rechazadaEn != null })
    }

    /** Codex llave r4 #1: sin el alias de ESA caja, el cierre se queda con la caja que se contó; lo demás se muda como siempre. */
    @Test
    fun `r5 el cierre no viaja a otra caja sin su alias`() {
        val cola = listOf(
            PendingDrawerOp("PAY_OUT", "caja-A", 5_000, null, "b", 20),
            PendingDrawerOp("CLOSE", "caja-A", 45_000, null, "llave-A", 30),
        )

        val nueva = colaTrasAdoptarLaCaja(cola, "caja-A", "caja-B", ventana = null, ahora = 99)

        assertEquals(listOf("caja-B", "caja-A"), nueva.map { it.sessionId })
        assertTrue(nueva.none { it.rechazadaEn != null })
    }

    /**
     * Caja AJENA: viaja lo que ocurrió DENTRO de su ventana; la apertura se queda (quien la
     * reprodujo la descarta), el cierre nunca viaja, y lo que se queda atrás se MARCA.
     */
    @Test
    fun `la caja ajena solo se lleva lo que ocurrio dentro de su ventana`() {
        val cola = listOf(
            PendingDrawerOp("OPEN", "prov-1", 50_000, null, "a", 10),
            PendingDrawerOp("PAY_OUT", "prov-1", 5_000, null, "b", 20), // antes de la ventana
            PendingDrawerOp("PAY_IN", "prov-1", 2_000, null, "c", 70), // dentro de la ventana
            PendingDrawerOp("CLOSE", "prov-1", 45_000, null, null, 80), // dentro, pero es un CIERRE
            PendingDrawerOp("PAY_IN", "otra", 1_000, null, "d", 90),
        )

        val nueva = colaTrasAdoptarLaCaja(cola, "prov-1", "srv-1", ventana = 50, ahora = 99)
        val porLlave = nueva.associateBy { it.localId ?: it.kind }

        assertEquals("la apertura se queda: ya hay caja", "prov-1", porLlave["a"]?.sessionId)
        assertEquals("el retiro anterior a la caja ajena NO viaja", "prov-1", porLlave["b"]?.sessionId)
        assertEquals("lo que pasó con la caja ajena abierta sí es suyo", "srv-1", porLlave["c"]?.sessionId)
        assertEquals("un cierre nunca firma el arqueo de otro", "prov-1", porLlave["CLOSE"]?.sessionId)
        assertEquals("otra caja no se toca", "otra", porLlave["d"]?.sessionId)
        assertEquals("el retiro que se quedó se MARCA", 99L, porLlave["b"]?.rechazadaEn)
        assertEquals(MOTIVO_CAJA_NO_REGISTRADA, porLlave["b"]?.motivoDelRechazo)
        assertEquals("y el cierre también", 99L, porLlave["CLOSE"]?.rechazadaEn)
        assertNull("la apertura no se marca: su banner diría «Reintentar» sobre algo que no puede funcionar", porLlave["a"]?.rechazadaEn)
        assertNull("lo que sí viaja no se marca", porLlave["c"]?.rechazadaEn)
    }

    /** Un rechazo que ya estaba NO se pisa: perderlo resucitaría un movimiento que el servidor negó. */
    @Test
    fun `una entrada ya rechazada conserva su motivo`() {
        val cola = listOf(PendingDrawerOp("PAY_OUT", "prov-1", 5_000, null, "b", 20, rechazadaEn = 5, motivoDelRechazo = "Monto inválido"))

        val nueva = colaTrasAdoptarLaCaja(cola, "prov-1", "srv-1", ventana = 50, ahora = 99)

        assertEquals(5L, nueva[0].rechazadaEn)
        assertEquals("Monto inválido", nueva[0].motivoDelRechazo)
    }

    // MARK: - 11. Lo que se registró en una caja se queda con ella (hz:fa9f0001:D1, 15-dic-2026)

    /** La sesión B que abrió OTRO POS (con su llave), tal como la contesta `/current`. */
    private fun cajaBDelOtroPos(abrioB: Long) = sesionJson(
        "srv-B",
        eventoJson("srv-open-B", "OPEN", "300.00", localId = "llave-del-otro-pos", createdAt = abrioB),
        openedAt = abrioB,
        startingAmount = 300.00,
    )

    /** Los alias se guardan en el disco de la prueba (el almacén de base no los recuerda). */
    private fun conMarcas(st: SecureStorage): SecureStorage = st.also {
        var alias: String? = null
        every { it.drawerSessionAliasesJson(any()) } answers { alias }
        every { it.setDrawerSessionAliasesJson(any(), any()) } answers { alias = secondArg() }
    }

    /** La caja A (del SERVIDOR) con una entrada de $100 hecha antes de que existiera B y otra de $20 hecha con B ya abierta. */
    private fun cajaAConDosEntradas(entrada: Long, despues: Long): Pair<SecureStorage, FakeCashDrawerDao> {
        val st = conMarcas(
            almacenConCola(
                colaCon(
                    ingreso("srv-A", 10_000, "ev-entrada", at = entrada),
                    ingreso("srv-A", 2_000, "ev-despues", at = despues),
                ),
            ),
        )
        val dao = FakeCashDrawerDao()
        dao.sessions["srv-A"] = sesionLocal("srv-A").copy(openedAt = haceMinutos(120))
        dao.events["ev-entrada"] = eventoLocal("ev-entrada", "srv-A", "PAY_IN", 10_000, createdAt = entrada)
        dao.events["ev-despues"] = eventoLocal("ev-despues", "srv-A", "PAY_IN", 2_000, createdAt = despues)
        return st to dao
    }

    /** El cuerpo con que subió [llave] por `/pay-in`, o falla la prueba. */
    private fun envioDe(llamadas: List<LlamadaCapturada>, llave: String): String =
        llamadas.lastOrNull { it.path.endsWith("/pay-in") && it.body.contains(llave) }?.body
            ?: throw AssertionError("$llave no se reenvió: ${llamadas.map { it.path }}")

    /**
     * 🔴 EL DEFECTO: la CAJERA confirma en la caja A una entrada de $100 y luego otra de $20; los envíos fallan (internet malo).
     * OTRO POS cierra A y abre B, y la tablet consulta su caja y adopta B ANTES de reenviar. La cola se mudaba a B y el SERVIDOR
     * sumaba las entradas al «Efectivo esperado» de B (faltante falso en B; sobrante sin explicar en A).
     *
     * «La caja la dice la tablet, nunca su reloj» (founder, 8-dic): lo que se registró en A sube con A, las dos, y el SERVIDOR lo
     * pone en el corte de A como «Llegó después del corte», igual que si el envío no hubiera fallado. B sólo lleva lo de después.
     */
    @Test
    fun `D1 lo que se registro en A se queda con A aunque la tablet adopte B`() = runTest {
        val entrada = haceMinutos(50) // la entrada de $100, cuyo envío falló
        val abrioB = haceMinutos(30) // otro POS cerró A y abrió B
        val (st, dao) = cajaAConDosEntradas(entrada, despues = haceMinutos(10))
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/current" to (200 to cajaBDelOtroPos(abrioB)),
                "/cash-drawer/pay-in" to (200 to """{"success":true,"data":${eventoJson("srv-entrada", "PAY_IN", "100.00", localId = "ev-entrada", createdAt = entrada)}}"""),
                capturadas = llamadas,
            ),
            dao,
        )

        // La tablet consulta su caja ANTES de reenviar (el envío de las entradas había fallado).
        repo.syncCurrentSession()

        val porLlave = cola(st).associateBy { it.localId }
        for (llave in listOf("ev-entrada", "ev-despues")) {
            assertEquals("$llave se registró en A y sube con A: ${cola(st)}", "srv-A", porLlave[llave]?.sessionId)
            assertNull("y no se marca: A existe en el servidor y la recibe como «Llegó después»", porLlave[llave]?.rechazadaEn)
            assertEquals("la fila de la pantalla dice lo mismo que la cola", "srv-A", dao.events[llave]?.sessionId)
        }
        assertEquals("el esperado de B no lleva lo que se registró en A", 30_000, repo.computeExpectedAmount("srv-B", 30_000))
        assertEquals("A queda cerrada en el aparato: la de ahora es B", "CLOSED", dao.sessions["srv-A"]?.status)
        assertEquals("srv-B", dao.sessions.values.single { it.status == "OPEN" }.id)

        // Y al reenviar, las dos suben con A.
        repo.reproducirPendientes()
        for (llave in listOf("ev-entrada", "ev-despues")) {
            val cuerpo = envioDe(llamadas, llave)
            assertTrue("$llave subió con otra caja: $cuerpo", cuerpo.contains("\"srv-A\"") && !cuerpo.contains("\"srv-B\""))
        }
    }

    /** Lo que la CAJERA registra DESPUÉS de que la tablet adoptó B ya es de B. */
    @Test
    fun `D1 lo que se registra despues de adoptar B va a B`() = runTest {
        val (st, dao) = cajaAConDosEntradas(haceMinutos(50), despues = haceMinutos(40))
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/current" to (200 to cajaBDelOtroPos(haceMinutos(30))),
                "/cash-drawer/pay-in" to (503 to """{"success":false}"""),
            ),
            dao,
        )
        repo.syncCurrentSession()

        val nueva = repo.addPayIn(2_000, "cambio")

        assertEquals("srv-B", nueva.sessionId)
        assertEquals("srv-B", cola(st).single { it.localId == nueva.id }.sessionId)
        assertEquals(30_000 + 2_000, repo.computeExpectedAmount("srv-B", 30_000))
    }

    /**
     * El recorrido normal (Codex r1 #5): la sincronización reenvía PRIMERO; si ese envío falla (503) y `/current` sí contesta, la
     * tablet adopta B con las entradas todavía en la cola. Al volver el servidor, las dos suben con A.
     */
    @Test
    fun `D1 en la sincronizacion normal el reenvio que falla y la adopcion de B dejan las entradas con A`() = runTest {
        val entrada = haceMinutos(50)
        val abrioB = haceMinutos(30)
        val (st, dao) = cajaAConDosEntradas(entrada, despues = haceMinutos(10))
        val llamadas = mutableListOf<LlamadaCapturada>()
        val conElEnvioCaido = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/current" to (200 to cajaBDelOtroPos(abrioB)),
                "/cash-drawer/pay-in" to (503 to """{"success":false}"""),
                capturadas = llamadas,
            ),
            dao,
        )

        conElEnvioCaido.syncFromApi()

        assertTrue("el reenvío tenía que intentarse primero: ${llamadas.map { it.path }}", llamadas.first().path.endsWith("/pay-in"))
        assertTrue("y después se adopta B: ${llamadas.map { it.path }}", llamadas.any { it.path.endsWith("/cash-drawer/current") })
        assertTrue(cola(st).filter { it.kind == "PAY_IN" }.all { it.sessionId == "srv-A" && it.rechazadaEn == null })

        llamadas.clear()
        val conElServidorDeVuelta = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/pay-in" to (200 to """{"success":true,"data":${eventoJson("srv-entrada", "PAY_IN", "100.00", localId = "ev-entrada", createdAt = entrada)}}"""),
                capturadas = llamadas,
            ),
            dao,
        )
        conElServidorDeVuelta.reproducirPendientes()

        for (llave in listOf("ev-entrada", "ev-despues")) {
            val cuerpo = envioDe(llamadas, llave)
            assertTrue("$llave subió con otra caja: $cuerpo", cuerpo.contains("\"srv-A\"") && !cuerpo.contains("\"srv-B\""))
        }
    }

    /**
     * Una provisional que el SERVIDOR no conoce (un UUID sin alias ni apertura en la cola: lo deja una versión vieja que abría sin
     * llave) puede ser la MISMA caja que contesta `/current`. Codex r1 #2: marcarla dejaba sin subir dinero de una caja que sí está
     * abierta. Por eso esa caja sigue como antes del arreglo: su cola se muda entera.
     */
    @Test
    fun `D1 una caja que el servidor no conoce se muda entera como antes`() = runTest {
        val prov = "1b4e28ba-2fa1-11d2-883f-0016d3cca427" // provisional: un UUID sin alias
        val entrada = haceMinutos(50)
        val abrioB = haceMinutos(30)
        val st = almacenConCola(colaCon(retiro(prov, 5_000, "ev-retiro", at = entrada)))
        val dao = FakeCashDrawerDao()
        dao.sessions[prov] = sesionLocal(prov).copy(openedAt = haceMinutos(120))
        dao.events["ev-retiro"] = eventoLocal("ev-retiro", prov, "PAY_OUT", 5_000, createdAt = entrada)
        val repo = repo(st, clienteConCodigos("/cash-drawer/current" to (200 to cajaBDelOtroPos(abrioB))), dao)

        repo.syncCurrentSession()

        val op = cola(st).single { it.localId == "ev-retiro" }
        assertEquals("sube con la caja del servidor, como antes: ${cola(st)}", "srv-B", op.sessionId)
        assertNull("y no se marca", op.rechazadaEn)
    }

    /**
     * Codex r2: un retiro que una versión anterior guardó con DOS horas (la fila antes de que existiera B; la cola, unos ms después,
     * ya con B abierta) y que sigue en la cola al actualizar. Con una A que el SERVIDOR conoce no se muda nada: fila y envío con A.
     */
    @Test
    fun `D1 un retiro viejo con dos horas se queda con la caja de su fila`() = runTest {
        val abrioB = haceMinutos(30)
        val st = almacenConCola(colaCon(retiro("srv-A", 5_000, "ev-legado", at = abrioB + 5)))
        val dao = FakeCashDrawerDao()
        dao.sessions["srv-A"] = sesionLocal("srv-A").copy(openedAt = haceMinutos(120))
        dao.events["ev-legado"] = eventoLocal("ev-legado", "srv-A", "PAY_OUT", 5_000, createdAt = abrioB - 5)
        val repo = repo(st, clienteConCodigos("/cash-drawer/current" to (200 to cajaBDelOtroPos(abrioB))), dao)

        repo.syncCurrentSession()

        assertEquals("la fila se quedó en A", "srv-A", dao.events["ev-legado"]?.sessionId)
        val op = cola(st).single { it.localId == "ev-legado" }
        assertEquals("y su envío también: ${cola(st)}", "srv-A", op.sessionId)
        assertNull(op.rechazadaEn)
        assertEquals("el esperado de B no lleva el retiro", 30_000, repo.computeExpectedAmount("srv-B", 30_000))
    }

    /**
     * Codex r3 #1: el mismo retiro viejo de dos horas en el camino del 409 (la caja de este aparato nunca existió en el SERVIDOR y
     * se liga la de otro). La primera mudanza de la cola decidía con la hora del envío (después de abrir la otra) y la fila con la
     * suya (antes): el envío salía con la caja ajena. Ahora la cola sigue a la hora de su fila: se queda y se marca, como su fila.
     */
    @Test
    fun `D1 por 409 el retiro viejo de dos horas sigue a su fila y no sale con la caja ajena`() = runTest {
        val abrio = haceMinutos(120)
        val ajena = haceMinutos(60)
        val st = almacenConCola(
            colaCon(
                apertura("prov-1", 50_000, "ev-open", at = abrio),
                retiro("prov-1", 5_000, "ev-legado", at = ajena + 5),
            ),
        )
        val dao = FakeCashDrawerDao()
        dao.sessions["prov-1"] = sesionLocal("prov-1").copy(openedAt = abrio, startingAmountCents = 50_000)
        dao.events["ev-open"] = eventoLocal("ev-open", "prov-1", "OPEN", 50_000, createdAt = abrio)
        dao.events["ev-legado"] = eventoLocal("ev-legado", "prov-1", "PAY_OUT", 5_000, createdAt = ajena - 5)
        val llamadas = mutableListOf<LlamadaCapturada>()
        val repo = repo(
            st,
            clienteConCodigos(
                "/cash-drawer/open" to (409 to errorJson(CODIGO_CAJA_YA_ABIERTA, "Ya hay un turno de caja abierto en este negocio.")),
                "/cash-drawer/current" to (
                    200 to sesionJson(
                        "srv-ajena",
                        eventoJson("srv-open", "OPEN", "300.00", localId = "llave-de-la-otra-tablet", createdAt = ajena),
                        openedAt = ajena,
                        startingAmount = 300.00,
                    )
                    ),
                capturadas = llamadas,
            ),
            dao,
        )

        repo.reproducirPendientes()

        assertEquals("prov-1", dao.events["ev-legado"]?.sessionId)
        val op = cola(st).single { it.localId == "ev-legado" }
        assertEquals("el envío sigue a su fila: ${cola(st)}", "prov-1", op.sessionId)
        assertEquals(MOTIVO_CAJA_NO_REGISTRADA, op.motivoDelRechazo)
        assertTrue("no se mandó con la caja ajena: ${llamadas.map { it.path }}", llamadas.none { it.path.endsWith("/pay-out") })
        assertEquals(30_000, repo.computeExpectedAmount("srv-ajena", 30_000))
    }

    /**
     * Codex r4 #2: una A sin nada suyo en el aparato (sólo su apertura) no se queda como tarjeta del Historial con la hora de B y
     * «Sin conteo»: se va, como antes del arreglo, y su corte firmado lo trae el historial.
     */
    @Test
    fun `D1 una A sin nada suyo se va al adoptar B y no deja un corte que no es el firmado`() = runTest {
        val st = conMarcas(almacenConCola())
        val dao = FakeCashDrawerDao()
        dao.sessions["srv-A"] = sesionLocal("srv-A").copy(openedAt = haceMinutos(120))
        dao.events["srv-open-A"] = eventoLocal("srv-open-A", "srv-A", "OPEN", 200_000, createdAt = haceMinutos(120))
        val repo = repo(st, clienteConCodigos("/cash-drawer/current" to (200 to cajaBDelOtroPos(haceMinutos(30)))), dao)

        repo.syncCurrentSession()

        assertNull("la copia de A se fue: ${dao.sessions.keys}", dao.sessions["srv-A"])
        assertTrue(repo.cajasCerradas().isEmpty())
        assertEquals("srv-B", dao.sessions.values.single { it.status == "OPEN" }.id)
    }

    /**
     * Codex r4 #3: la app murió después de guardar el alias de su apertura (UUID → A) y antes de confirmarla en el aparato; luego OTRO
     * POS cerró A y abrió B. La provisional sin nada suyo no se queda como una segunda tarjeta del mismo corte de A.
     */
    @Test
    fun `D1 una apertura con alias a A sin nada suyo no deja una segunda tarjeta del mismo corte`() = runTest {
        val prov = "6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4c"
        val st = conMarcas(almacenConCola())
        val dao = FakeCashDrawerDao()
        dao.sessions[prov] = sesionLocal(prov).copy(openedAt = haceMinutos(120))
        dao.events["ev-open"] = eventoLocal("ev-open", prov, "OPEN", 200_000, createdAt = haceMinutos(120))
        // El historial ya trajo A, firmada en el otro POS.
        dao.sessions["srv-A"] = sesionLocal("srv-A").copy(openedAt = haceMinutos(120), status = "CLOSED", closedAt = haceMinutos(31))
        val repo = repo(st, clienteConCodigos("/cash-drawer/current" to (200 to cajaBDelOtroPos(haceMinutos(30)))), dao)
        assertTrue(repo.guardarAliasDeCaja(prov, "srv-A"))

        repo.syncCurrentSession()

        assertEquals("una sola tarjeta para el corte de A", listOf("srv-A"), repo.cajasCerradas().map { it.caja.id })
    }

    /** La función pura: con ventana, cada envío decide con la hora de SU fila; sin fila, con la suya. */
    @Test
    fun `D1 la cola sigue a la hora de su fila`() {
        val cola = listOf(
            PendingDrawerOp("PAY_OUT", "A", 5_000, null, "fila-antes", 60), // envío dentro de la ventana; su fila, antes
            PendingDrawerOp("PAY_IN", "A", 2_000, null, "fila-despues", 70),
            PendingDrawerOp("PAY_IN", "A", 1_000, null, "sin-fila", 80),
        )

        val nueva = colaTrasAdoptarLaCaja(
            cola, "A", "B", ventana = 50, ahora = 99, horaDeLaFila = mapOf("fila-antes" to 40L, "fila-despues" to 70L),
        ).associateBy { it.localId }

        assertEquals("A", nueva["fila-antes"]?.sessionId)
        assertEquals("se marca, como su fila: su caja nunca existió", MOTIVO_CAJA_NO_REGISTRADA, nueva["fila-antes"]?.motivoDelRechazo)
        assertEquals("B", nueva["fila-despues"]?.sessionId)
        assertEquals("B", nueva["sin-fila"]?.sessionId)
    }

    // MARK: - Helpers de la cola

    private fun colaCon(vararg filas: String) = "[" + filas.joinToString(",") + "]"

    private fun apertura(sessionId: String, cents: Int, localId: String, at: Long) =
        """{"kind":"OPEN","sessionId":"$sessionId","amountCents":$cents,"localId":"$localId","at":$at}"""

    private fun ingreso(sessionId: String, cents: Int, localId: String, at: Long) =
        """{"kind":"PAY_IN","sessionId":"$sessionId","amountCents":$cents,"localId":"$localId","at":$at}"""

    private fun retiro(sessionId: String, cents: Int, localId: String, at: Long) =
        """{"kind":"PAY_OUT","sessionId":"$sessionId","amountCents":$cents,"localId":"$localId","at":$at}"""

    private fun cierre(sessionId: String, cents: Int, at: Long) =
        """{"kind":"CLOSE","sessionId":"$sessionId","amountCents":$cents,"at":$at}"""

    private fun sesionLocal(id: String) = com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity(
        id = id,
        venueId = VENUE_ID,
        deviceName = "Sunmi D3",
        openedByStaffId = "staff-1",
        openedByName = "Ana Ruiz",
        openedAt = haceMinutos(90),
        startingAmountCents = 200_000,
        status = "OPEN",
    )

    /** No es una `Exception`: ningún `catch` del repositorio la atrapa. Es "el proceso se fue". */
    private class ProcesoMuerto : Error("el proceso murió antes del POST")
}
