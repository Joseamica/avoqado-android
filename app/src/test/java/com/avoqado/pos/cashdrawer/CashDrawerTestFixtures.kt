package com.avoqado.pos.cashdrawer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.cashdrawer.data.CajaDelAparatoStore
import com.avoqado.pos.cashdrawer.data.CashDrawerDao
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.cashdrawer.data.CobroSinReproducir
import com.avoqado.pos.cashdrawer.data.PendingCashSales
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PaymentSyncStatus
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.SyncIntentPayload
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import com.avoqado.pos.transactions.data.CORRELACION
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import java.io.IOException

/**
 * Andamio compartido por las pruebas del cajón: el DAO falso con la semántica
 * hostil de SQLite, el HTTP ruteado por path, y los payloads con la forma real de
 * `formatSession`/`formatEvent` del server.
 *
 * Vive aparte porque lo usan dos suites: la de la promoción de la SESIÓN
 * ([CashDrawerSessionPromotionTest]) y la de la fusión por LLAVE de los EVENTOS
 * ([CashDrawerEventKeyMergeTest]).
 */

/**
 * 🔴 Espera lo que el ViewModel dejó corriendo ANTES de que la prueba suelte `Dispatchers.Main`. Se llama
 * desde un `@After`, que corre antes de que `MainDispatcherRule` restaure `Main`.
 *
 * El `init` de Caja sincroniza con el servidor en `viewModelScope`. Si la prueba termina con un GET en
 * vuelo, la respuesta regresa a un `Main` que ya no existe y truena en OTRA prueba, la siguiente con
 * `runTest` (5-oct: «P1 el historial…» falló 1 de 855; sola pasaba 7/7).
 */
internal fun ViewModel.esperarSuTrabajo() = runBlocking {
    withTimeout(10_000) {
        val trabajo = viewModelScope.coroutineContext.job
        while (trabajo.children.any { it.isActive }) trabajo.children.forEach { it.join() }
    }
}

// MARK: - Números del caso real (2026-08-16)

internal const val VENUE_ID = "venue-1"
internal const val FONDO_CENTS = 500_000 // $5,000.00

/** Abrir la caja sin pedir su papel (hz:308c6202:D1): lo de siempre. */
internal val SIN_PAPEL = com.avoqado.pos.cashdrawer.data.PedidoDelPapel(imprimir = false, conteo = null)
internal const val VENTA_CENTS = 28_000 // $280.00
internal const val REEMBOLSO_CENTS = 15_000 // $150.00
internal const val PAY_IN_CENTS = 10_000 // $100.00

/**
 * 🔴 El reloj de los payloads es RELATIVO al del test, nunca una fecha fija.
 *
 * Desde que la reconciliación acota los eventos que se mudan a la ventana de la
 * caja del server (`createdAt >= openedAt`), una fecha fija en el JSON haría que el
 * resultado dependiera de la HORA a la que corre la suite: a las 09:00 la sesión
 * local nacida "ahora" caería antes de una caja fija de las 17:00 y a las 20:00
 * después. Un test que cambia de color con el reloj de pared no prueba nada.
 */
internal fun haceMinutos(minutos: Long): Long = System.currentTimeMillis() - minutos * 60_000L

internal fun isoDe(millis: Long): String = java.time.Instant.ofEpochMilli(millis).toString()

// MARK: - DAO falso (semántica de Room/SQLite, a propósito hostil)

/**
 * Réplica en memoria del DAO real. Dos detalles NO son cosméticos:
 *
 * 1. `getOpenSession` devuelve la fila abierta más RECIENTE por `openedAt`, con el
 *    `id` como desempate — el mismo `ORDER BY` que ya tiene la consulta de Room.
 * 2. `insertSession/insertEvent` son `INSERT OR REPLACE`: SQLite BORRA la fila
 *    vieja y mete una nueva, o sea que reemplazar **manda la fila al final**.
 *
 * Así, un test que pase aquí no puede estar apoyándose en que Room "casualmente"
 * devuelva la fila buena.
 */
internal open class FakeCashDrawerDao : CashDrawerDao {
    val sessions = LinkedHashMap<String, CashDrawerSessionEntity>()
    val events = LinkedHashMap<String, CashDrawerEventEntity>()

    override suspend fun getOpenSession(venueId: String, cajaId: String?): CashDrawerSessionEntity? =
        sessions.values
            .filter { it.venueId == venueId && it.cajaId == cajaId && it.status == "OPEN" }
            .sortedWith(compareByDescending<CashDrawerSessionEntity> { it.openedAt }.thenByDescending { it.id })
            .firstOrNull()

    override suspend fun getOpenSessions(venueId: String, cajaId: String?): List<CashDrawerSessionEntity> =
        sessions.values.filter { it.venueId == venueId && it.cajaId == cajaId && it.status == "OPEN" }

    override suspend fun getOpenSessionsDeTodasLasCajas(venueId: String): List<CashDrawerSessionEntity> =
        sessions.values.filter { it.venueId == venueId && it.status == "OPEN" }

    override suspend fun getSession(sessionId: String): CashDrawerSessionEntity? = sessions[sessionId]

    override suspend fun insertSession(session: CashDrawerSessionEntity) {
        sessions.remove(session.id)
        sessions[session.id] = session
    }

    override suspend fun updateSession(session: CashDrawerSessionEntity) {
        if (sessions.containsKey(session.id)) sessions[session.id] = session
    }

    override suspend fun marcarCerradaEnOtroAparato(sessionId: String, ahora: Long, nota: String): Int {
        val s = sessions[sessionId]?.takeIf { it.status == "OPEN" } ?: return 0
        sessions[sessionId] = s.copy(status = "CLOSED", closedAt = s.closedAt ?: ahora, closingNote = s.closingNote ?: nota)
        return 1
    }

    override suspend fun deleteSession(sessionId: String) {
        sessions.remove(sessionId)
    }

    override suspend fun getClosedSessions(venueId: String): List<CashDrawerSessionEntity> =
        sessions.values.filter { it.venueId == venueId && it.status == "CLOSED" }

    override suspend fun idsDeCajasNoAbiertas(venueId: String): List<String> =
        sessions.values.filter { it.venueId == venueId && it.status != "OPEN" }.map { it.id }

    override suspend fun getSessionEvents(sessionId: String): List<CashDrawerEventEntity> =
        events.values.filter { it.sessionId == sessionId }.sortedBy { it.createdAt }

    override suspend fun getEvent(eventId: String): CashDrawerEventEntity? = events[eventId]

    override suspend fun insertEvent(event: CashDrawerEventEntity) {
        events.remove(event.id)
        events[event.id] = event
    }

    override suspend fun insertarEventoSiNoExiste(event: CashDrawerEventEntity): Long {
        if (events.containsKey(event.id)) return -1
        events[event.id] = event
        return events.size.toLong()
    }

    override suspend fun deleteEvent(eventId: String) {
        events.remove(eventId)
    }

    /** Imita el `@Transaction` de Room: si algo falla a la mitad, no queda nada de lo escrito. */
    override suspend fun promoverEvento(localId: String, copiaConIdDelServidor: CashDrawerEventEntity) {
        val antes = LinkedHashMap(events)
        try {
            insertEvent(copiaConIdDelServidor)
            deleteEvent(localId)
        } catch (e: Throwable) {
            events.clear()
            events.putAll(antes)
            throw e
        }
    }

    override suspend fun repointEventsFrom(fromSessionId: String, toSessionId: String, sinceMillis: Long) {
        events.values
            .filter { it.sessionId == fromSessionId && it.createdAt >= sinceMillis }
            .forEach { events[it.id] = it.copy(sessionId = toSessionId) }
    }

    override suspend fun deleteUnconfirmedEvents(
        sessionId: String,
        serverOwnedTypes: List<String>,
        confirmedIds: List<String>,
        protectedIds: List<String>,
    ) {
        events.values
            .filter {
                it.sessionId == sessionId &&
                    it.type in serverOwnedTypes &&
                    it.id !in confirmedIds &&
                    it.id !in protectedIds
            }
            .map { it.id }
            .forEach { events.remove(it) }
    }

    override suspend fun sumEventsByType(sessionId: String, type: String): Int =
        events.values.filter { it.sessionId == sessionId && it.type == type }.sumOf { it.amountCents }
}

// MARK: - HTTP falso, ruteado por path

private fun respuesta(code: Int, body: String, url: String) = Response.Builder()
    .request(Request.Builder().url(url).build())
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message(if (code in 200..299) "OK" else "Error")
    .body(body.toResponseBody("application/json".toMediaType()))
    .build()

/** Lo que el POS puso EN EL CABLE: el path y el cuerpo tal cual salieron. */
internal data class LlamadaCapturada(val path: String, val body: String)

/**
 * Devuelve la respuesta cuyo path COINCIDE con el sufijo pedido. Un path sin
 * respuesta configurada revienta con IOException — o sea, "sin red" para esa
 * llamada, que es justo lo que hace falta para probar el modo isla.
 *
 * `capturadas` guarda el cuerpo de CADA request **antes** de ejecutarla, así que
 * también se ve lo que se mandó en una llamada que después se cae. Es la única
 * forma de probar que la llave de idempotencia viaja: si sólo miráramos el
 * resultado, un cuerpo sin llave se vería idéntico a uno con llave.
 */
internal fun cashDrawerClient(
    vararg rutas: Pair<String, String>,
    capturadas: MutableList<LlamadaCapturada>? = null,
): OkHttpClient {
    val porRuta = rutas.toMap()
    return mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            val path = request.url.encodedPath
            capturadas?.add(
                LlamadaCapturada(
                    path = path,
                    body = request.body?.let { cuerpo ->
                        okio.Buffer().also { cuerpo.writeTo(it) }.readUtf8()
                    } ?: "",
                ),
            )
            val cuerpo = porRuta.entries.firstOrNull { path.endsWith(it.key) }?.value
            val call = llamadaFalsa()
            if (cuerpo == null) {
                every { call.execute() } throws IOException("sin red: $path")
            } else {
                every { call.execute() } returns respuesta(200, cuerpo, request.url.toString())
            }
            call
        }
    }
}

internal fun cashDrawerSecureStorage(): SecureStorage = mockk(relaxed = true) {
    every { venueId } returns VENUE_ID
    every { venueName } returns "Testarudo Cafe"
    every { userId } returns "staff-1"
    every { userFirstName } returns "Ana"
    every { userLastName } returns "Ruiz"
    every { selloDe(any(), any(), any()) } answers { secondArg() } // nadie más conserva su sesión en esta caja
}

/**
 * Como [cashDrawerSecureStorage], pero la cola del cajón SÍ queda guardada (en memoria). La necesita quien llame `addPayOut`: relee
 * la cola y, si su operación no quedó, deshace el retiro (revisión de Task 9 #4), así que con la cola de mentira no habría retiro.
 */
internal fun cashDrawerSecureStorageConCola(): SecureStorage = cashDrawerSecureStorage().also { st ->
    var cola: String? = null
    every { st.pendingDrawerOpsJson(any()) } answers { cola }
    every { st.setPendingDrawerOpsJson(any(), any()) } answers { cola = secondArg() }
}

/**
 * Por defecto NO hay ningún cobro esperando en la cola — que es el estado normal
 * de un local con red. Los tests que prueban la venta encolada lo dicen explícito.
 */
internal fun sinCobrosEnCola(): PendingCashSales = mockk {
    coEvery { sinReproducir(any(), any()) } returns emptyList()
    // Efectivo sin red en el turno correcto: ningún cobro con caja que retenga un cierre ni que proteja un alias.
    coEvery { cajasDeCobrosPorSubir(any()) } returns emptyList()
    coEvery { cajasReferenciadas(any()) } returns emptySet()
    // Rediseño r9: ningún apartado de efectivo cuya venta proteger por su pareja exacta.
    coEvery { paresExactos(any(), any(), any()) } returns emptyMap()
    // vc-r3-final #2: nada cobrado sin caja antes de abrir.
    coEvery { cobrosSinCajaPorSubir(any(), any(), any()) } returns 0
}

/** Un cobro en efectivo que sigue esperando a reproducirse, como lo ve el cajón. */
internal fun cobroDeOrden(orderId: String, totalCents: Int) =
    CobroSinReproducir(orderId = orderId, totalCents = totalCents)

/**
 * El cobro de una venta de MOSTRADOR: se cobró antes de que existiera la orden, así
 * que no tiene con qué nombrarse más que su monto. Es el caso que el pareo por
 * `orderId` dejaba fuera.
 */
internal fun cobroSinOrden(totalCents: Int) =
    CobroSinReproducir(orderId = null, totalCents = totalCents)

internal fun cobrosEnCola(vararg cobros: CobroSinReproducir): PendingCashSales = mockk {
    coEvery { sinReproducir(any(), any()) } returns cobros.toList()
    coEvery { cajasDeCobrosPorSubir(any()) } returns emptyList()
    coEvery { cajasReferenciadas(any()) } returns emptySet()
    coEvery { paresExactos(any(), any(), any()) } returns emptyMap()
    // vc-r3-final #2: nada cobrado sin caja antes de abrir.
    coEvery { cobrosSinCajaPorSubir(any(), any(), any()) } returns 0
}

/**
 * El `PendingCashSales` DE VERDAD, con las dos colas puestas a mano. Lo usan los
 * tests que prueban **qué cobro protege y cuál no** (efectivo vs tarjeta, vivo vs
 * cuarentena, propina): esas decisiones viven dentro del componente, así que
 * mockearlo las saltaría por completo y el test sólo se probaría a sí mismo.
 */
internal fun colaDeCobros(
    cobros: List<PendingPaymentEntity> = emptyList(),
    intents: List<SyncIntentPayload> = emptyList(),
    /** Quién dice si un cobro a medias se resuelve solo; null = la prueba no lo mira. */
    repositorio: com.avoqado.pos.payment.data.CashPaymentRepository? = null,
): PendingCashSales = PendingCashSales(
    intentDao = mockk { coEvery { pendingPayloads(any(), any()) } returns intents },
    pendingPaymentDao = mockk {
        coEvery { forVenue(any()) } returns cobros
        // Agregado 5: la pareja exacta lee sólo los vivos (el SQL acota; aquí, el mismo criterio).
        coEvery { cobrosDeEfectivoVivos(any(), any(), any(), any(), any()) } answers { cobros.tandaDeVivos(arg(0), arg(1), arg(2), arg(3), arg(4)) }
    },
    cobros = repositorio,
)

/**
 * La réplica en Kotlin del SQL de `cobrosDeEfectivoVivos`: una tanda de los vivos de efectivo puro de esas cajas, en orden
 * (`createdAt`, `id`) desde el cursor (el de verdad lo fija `SalidaDelApartadoRoomTest` en WINDOWS).
 */
internal fun List<PendingPaymentEntity>.tandaDeVivos(venue: String, cajas: List<String>, despuesDe: Long, despuesDeId: String, tanda: Int) =
    filter {
        it.venueId == venue && it.cashDrawerSessionId in cajas && it.method == "CASH" && it.tenderTypeId == null &&
            PendingCashSales.todaviaPuedeSubir(it) && (it.createdAt > despuesDe || (it.createdAt == despuesDe && it.id > despuesDeId))
    }.sortedWith(compareBy({ it.createdAt }, { it.id })).take(tanda)

/**
 * Una fila de `pending_payments` con la forma real que le da
 * `CashPaymentRepository.queueCashPayment`: el importe partido en base y propina, y
 * el método guardado por NOMBRE (`"CASH"`, o el del cobro declarado a mano).
 */
internal fun cobroEncolado(
    id: String,
    amountCents: Int,
    tipCents: Int = 0,
    method: String = "CASH",
    orderId: String? = null,
    syncStatus: String = PaymentSyncStatus.PENDING.name,
    createdAt: Long = haceMinutos(5),
) = PendingPaymentEntity(
    id = id,
    venueId = VENUE_ID,
    staffId = "staff-1",
    amountCents = amountCents,
    tipCents = tipCents,
    method = method,
    paymentType = if (orderId != null) "ORDER" else "FAST",
    orderId = orderId,
    syncStatus = syncStatus,
    createdAt = createdAt,
)

/**
 * Un `PAY_CASH` del outbox, con la forma que arma `PaymentFlowViewModel` y con la HORA
 * en que se encoló — que es lo que decide si cae dentro de la ventana de esta caja.
 */
internal fun intentPayCash(
    localOrderId: String,
    amountCents: Int,
    tipCents: Int = 0,
    method: String? = null,
    createdAt: Long = haceMinutos(5),
) = SyncIntentPayload(
    payloadJson = buildString {
        append("""{"localOrderId":"$localOrderId","amountCents":$amountCents,"tipCents":$tipCents""")
        if (method != null) append(""","method":"$method"""")
        append("}")
    },
    createdAt = createdAt,
)

/**
 * El monitor de conectividad de las pruebas.
 *
 * 🔴 Por default dice que NO hay red, y no es pereza: casi todos los clientes falsos de estas
 * suites lanzan `IOException("sin red")`, así que «sin red» es la verdad de esos escenarios. Y es
 * además el valor conservador — sin red no arranca el reloj del tope ni el backoff de la apertura,
 * que es exactamente el comportamiento que tenían estas pruebas antes de la ronda 2. Quien
 * necesite ejercitar el tope pasa `hayRed = true` y lo dice.
 *
 * 🔴 Se dobla `isConnected` —la red del APARATO—, que es lo que el repositorio lee desde la ronda
 * 3 (R2-P2-1). `isFullyConnected` se dobla igual sólo para que un doble relajado no devuelva
 * `false` por accidente a quien todavía la consulte; el veredicto de «el intento contó» ya no sale
 * de aquí sino del desenlace del intento.
 */
/**
 * Una llamada falsa que acepta el tope de las lecturas de la caja (D7, `leerConTope`) y el del retiro (`cancel()`): `timeout()` devuelve un
 * `Timeout` de verdad y lo demás queda tan estricto como un `mockk<Call>()` (lo que no se programa, truena).
 */
internal fun llamadaFalsa(block: Call.() -> Unit = {}): Call =
    mockk<Call>(block = block).also { every { it.timeout() } returns Timeout(); every { it.cancel() } just Runs }

internal fun conectividadDePrueba(hayRed: Boolean = false): ConnectivityMonitor =
    mockk<ConnectivityMonitor>(relaxed = true).also {
        every { it.isConnected } returns MutableStateFlow(hayRed)
        every { it.isFullyConnected } returns hayRed
    }

internal fun cashDrawerRepo(
    dao: CashDrawerDao,
    client: OkHttpClient,
    pendingCashSales: PendingCashSales = sinCobrosEnCola(),
    conectividad: ConnectivityMonitor = conectividadDePrueba(),
    secureStorage: SecureStorage = cashDrawerSecureStorage(),
    cajaDelAparatoStore: CajaDelAparatoStore? = null,
) = CashDrawerRepository(
    dao = dao,
    secureStorage = secureStorage,
    client = client,
    pendingCashSales = pendingCashSales,
    conectividad = conectividad,
    cajaDelAparatoStore = cajaDelAparatoStore,
)

// MARK: - Payloads del server (forma real de `formatSession`/`formatEvent`)

/**
 * Un evento tal como lo devuelve `formatEvent`.
 *
 * @param localId la LLAVE de idempotencia del POS. `null` = el server no la manda
 *   (app/servidor viejo) y el cliente tiene que comportarse exactamente como antes.
 */
internal fun eventoJson(
    id: String,
    type: String,
    amount: String,
    note: String? = null,
    localId: String? = null,
    orderId: String? = null,
    createdAt: Long = haceMinutos(30),
    /** D23: la llave del cobro de una venta que escribió el servidor. `null` = el campo NO viene (servidor de antes de D23). */
    paymentIdempotencyKey: String? = null,
) = """
    {"id":"$id","type":"$type","amount":$amount,
     "note":${note?.let { "\"$it\"" } ?: "null"},
     "staffId":"staff-1","staffName":"Ana Ruiz",
     "orderId":${orderId?.let { "\"$it\"" } ?: "null"},
     "localId":${localId?.let { "\"$it\"" } ?: "null"},
     ${paymentIdempotencyKey?.let { "\"paymentIdempotencyKey\":\"$it\"," } ?: ""}
     "createdAt":"${isoDe(createdAt)}"}
""".trimIndent()

/** El mismo evento pero como lo manda un server VIEJO: sin el campo `localId`. */
internal fun eventoJsonSinLlave(
    id: String,
    type: String,
    amount: String,
    note: String? = null,
    createdAt: Long = haceMinutos(30),
) = """
    {"id":"$id","type":"$type","amount":$amount,
     "note":${note?.let { "\"$it\"" } ?: "null"},
     "staffId":"staff-1","staffName":"Ana Ruiz","orderId":null,
     "createdAt":"${isoDe(createdAt)}"}
""".trimIndent()

internal fun sesionJson(
    id: String,
    vararg eventos: String,
    openedAt: Long = haceMinutos(60),
    /**
     * 🔴 `null` = el campo NO viene, que es lo que contesta producción (`main`) hoy y significa
     * "el servidor creó esta caja". `false` = el servidor LIGÓ esta apertura a una caja que ya
     * estaba abierta (`develop`, Fase 2 del turno de caja del negocio). No son lo mismo.
     */
    cajaCreada: Boolean? = null,
    startingAmount: Double = 5000.00,
    openedByName: String = "Ana Ruiz",
    /**
     * El ECHO de la llave de la apertura (`data.localId`, Task 8b N1): la `localId` con la que quedó
     * guardado el evento OPEN de la caja que el servidor devuelve. `null` = el campo NO viene (servidor
     * anterior a N1, o caja abierta por una app sin llave): el cliente cae a la regla heurística.
     */
    localId: String? = null,
    /** Varias cajas: `cashRegisterId` de la sesión. `null` = el campo NO viene (SERVIDOR viejo o `formatSession` sin él). */
    cashRegisterId: String? = null,
) = """
    {"success":true,"data":{
      "id":"$id","venueId":"venue-1","deviceName":"Sunmi D3","status":"OPEN",
      ${if (cashRegisterId == null) "" else "\"cashRegisterId\":\"$cashRegisterId\","}
      "openedByStaffId":"staff-1","openedByName":"$openedByName",
      "openedAt":"${isoDe(openedAt)}","startingAmount":$startingAmount,
      "closedByStaffId":null,"closedByName":null,"closedAt":null,
      "actualAmount":null,"overShort":null,"closingNote":null,
      ${if (cajaCreada == null) "" else "\"cajaCreada\":$cajaCreada,"}
      ${if (localId == null) "" else "\"localId\":\"$localId\","}
      "events":[${eventos.joinToString(",")}]
    }}
""".trimIndent()

/**
 * La MISMA sesión, pero **sin `openedAt`** — un server viejo, un payload recortado por
 * un proxy, o un campo que se cayó.
 *
 * 🔴 Existe para fijar la degradación: un campo que falta puede quitar la cota, nunca
 * hacer desaparecer dinero. Con `parseTimestamp(null)` devolviendo `now`, esta forma
 * colapsaba la protección entera — ver `CashDrawerRepository.ventanaDeLaCaja`.
 */
internal fun sesionJsonSinApertura(
    id: String,
    vararg eventos: String,
) = """
    {"success":true,"data":{
      "id":"$id","venueId":"venue-1","deviceName":"Sunmi D3","status":"OPEN",
      "openedByStaffId":"staff-1","openedByName":"Ana Ruiz",
      "startingAmount":5000.00,
      "closedByStaffId":null,"closedByName":null,"closedAt":null,
      "actualAmount":null,"overShort":null,"closingNote":null,
      "events":[${eventos.joinToString(",")}]
    }}
""".trimIndent()

internal val aperturaDelServer: String
    get() = eventoJson("srv-ev-open", "OPEN", "5000.00", note = "Caja abierta con \$5000.00", createdAt = haceMinutos(60))

/** Una fila de evento ya existente en Room — el estado "heredado" antes del sync. */
internal fun eventoLocal(
    id: String,
    sessionId: String,
    type: String,
    amountCents: Int,
    note: String? = null,
    orderId: String? = null,
    createdAt: Long = haceMinutos(30),
) = CashDrawerEventEntity(
    id = id,
    sessionId = sessionId,
    venueId = VENUE_ID,
    type = type,
    amountCents = amountCents,
    note = note,
    staffId = "staff-1",
    staffName = "Ana Ruiz",
    orderId = orderId,
    createdAt = createdAt,
)

/** Una fila de sesión ya existente en Room. */
internal fun sesionLocal(
    id: String,
    openedAt: Long,
    startingAmountCents: Int = FONDO_CENTS,
    status: String = "OPEN",
    cajaId: String? = null,
) = CashDrawerSessionEntity(
    id = id,
    venueId = VENUE_ID,
    deviceName = "Sunmi D3",
    openedByStaffId = "staff-1",
    openedByName = "Ana Ruiz",
    openedAt = openedAt,
    startingAmountCents = startingAmountCents,
    status = status,
    cajaId = cajaId,
)

// MARK: - El cierre de la caja (Task 14, hz:de3ca3e4:D1)

/** Cola, avisos y alias guardados en memoria, como el `SecureStorage` real. */
internal class AlmacenDelCierre {
    var cola: String? = null
    var avisos: String? = null
    var alias: String? = null
    var yaCerradas: String? = null
    var porVerificar: String? = null
    var llegoDespues: String? = null
    val st: SecureStorage = mockk<SecureStorage>(relaxed = true).also { st ->
        every { st.venueId } returns VENUE_ID
        every { st.userId } returns "staff-1"
        every { st.userFirstName } returns "Ana"
        every { st.userLastName } returns "Ruiz"
        every { st.selloDe(any(), any(), any()) } answers { secondArg() }
        every { st.pendingDrawerOpsJson(any()) } answers { cola }
        every { st.setPendingDrawerOpsJson(any(), any()) } answers { cola = secondArg() }
        every { st.drawerAdoptionNoticesJson(any()) } answers { avisos }
        every { st.setDrawerAdoptionNoticesJson(any(), any()) } answers { avisos = secondArg() }
        every { st.drawerSessionAliasesJson(any()) } answers { alias }
        every { st.setDrawerSessionAliasesJson(any(), any()) } answers { alias = secondArg() }
        every { st.drawerClosedElsewhereJson(any()) } answers { yaCerradas }
        every { st.setDrawerClosedElsewhereJson(any(), any()) } answers { yaCerradas = secondArg() }
        every { st.drawerCortesPorVerificarJson(any()) } answers { porVerificar }
        every { st.setDrawerCortesPorVerificarJson(any(), any()) } answers { porVerificar = secondArg() }
        every { st.drawerLlegoDespuesJson(any()) } answers { llegoDespues }
        every { st.setDrawerLlegoDespuesJson(any(), any()) } answers { llegoDespues = secondArg() }
    }
    fun laCola(): List<PendingDrawerOp> = cola
        ?.let { Json { ignoreUnknownKeys = true }.decodeFromString(ListSerializer(PendingDrawerOp.serializer()), it) } ?: emptyList()
}

/** Nuestro SERVIDOR devuelve el folio de cada petición; sin él, la caja no cree que contestó él (`soloDeAvoqado`). */
internal fun Response.conEco(peticion: Request): Response =
    newBuilder().apply { peticion.header(CORRELACION)?.let { header(CORRELACION, it) } }.build()

/** Responde por sufijo de path con su código; lo que no está configurado truena como «sin red». Anota todo lo que salió. */
internal fun clienteDelCierre(
    llamadas: MutableList<LlamadaCapturada>,
    rutas: () -> Map<String, Pair<Int, String>>,
): OkHttpClient = mockk {
    every { newCall(any()) } answers {
        val request = firstArg<Request>()
        val path = request.url.encodedPath
        llamadas += LlamadaCapturada(path, request.body?.let { c -> okio.Buffer().also { c.writeTo(it) }.readUtf8() } ?: "")
        // Una ruta con `?query` (una página del historial) gana a la de sólo path.
        val conQuery = request.url.encodedQuery?.let { "$path?$it" } ?: path
        val configurada = (rutas().entries.firstOrNull { conQuery.endsWith(it.key) } ?: rutas().entries.firstOrNull { path.endsWith(it.key) })?.value
        llamadaFalsa().also { call ->
            if (configurada == null) {
                every { call.execute() } throws IOException("sin red: $path")
            } else {
                every { call.execute() } answers {
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(configurada.first)
                        .message(if (configurada.first in 200..299) "OK" else "Error")
                        .body(configurada.second.toResponseBody("application/json".toMediaType())).build()
                }
            }
        }
    }
}
