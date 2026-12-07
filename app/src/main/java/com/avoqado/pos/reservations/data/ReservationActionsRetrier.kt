package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.kiosk.data.KioskCheckInApi
import com.avoqado.pos.kiosk.data.KioskPhone
import com.avoqado.pos.kiosk.data.KioskTap
import com.avoqado.pos.reservations.data.model.CancelReservationRequest
import com.avoqado.pos.reservations.data.model.CreateReservationRequest
import com.avoqado.pos.reservations.data.model.RescheduleRequest
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.reservations.domain.ReservationAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ReservationActionsRetrier @Inject constructor(
    private val pendingDao: PendingReservationActionDao,
    private val api: ReservationApi,
    private val connectivity: ConnectivityMonitor,
    private val reservationRepository: ReservationRepository,
    private val kioskApi: KioskCheckInApi,
    private val secureStorage: SecureStorage,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var job: Job? = null

    /**
     * 🔴 Un solo mensajero (Modo Autoservicio 0.e, Codex r2 R1-7): el toque del kiosco, la vuelta de la red y la lista
     * del kiosco llaman a [drain]; con el candado una misma fila nunca va dos veces a la vez.
     */
    private val mutex = Mutex()

    /** Hora de pared del aparato (sólo para el tope de 72 h). Las pruebas la cambian; no va en el constructor (Dagger/Guice). */
    internal var ahora: () -> Long = System::currentTimeMillis
    /** Reloj que no salta (para las esperas de cada fila). Las pruebas lo cambian. */
    internal var monotono: () -> Long = { System.nanoTime() / 1_000_000 }
    // Misma constante que la cuarentena: si se separan, una acción agotada
    // dejaría de listarse o se listaría antes de tiempo.
    private val maxAttempts = ReservationRepository.MAX_ATTEMPTS

    /**
     * Codex r6, A (coordinadora, 7-dic) · Fila → (respuestas pasajeras seguidas, no antes de [monotono]). Lo pasajero (5xx, 429…)
     * no gasta intentos: espera 30 s, 1, 2 y 5 min ([ESPERAS_MS]), como el retroceso de los webhooks de Stripe. Esa respuesta
     * apaga la bandera del SERVIDOR y el ping la prende ~10 s después aunque la ruta siga fallando: la vuelta de la red se la
     * salta y la despierta su propio despertador ([programarDespertador]). Sólo en memoria: al abrir la app se intenta.
     */
    private val espera = mutableMapOf<Long, Pair<Int, Long>>()

    /** El buzón de [start]: lo usan la red y el despertador de las filas que esperan. */
    @Volatile private var buzon: Channel<Unit>? = null
    private var despertadorDeFilas: Job? = null

    /** ¿La última vuelta dejó algo porque no hubo red o el SERVIDOR no contestó? Lo lee [subirAntesDeSalir]. */
    @Volatile private var quedoSinRed = false
    private var alcance: CoroutineScope? = null

    /** La vuelta que lanzó «Cerrar sesión» o «Cambiar sucursal»: sigue aunque la pantalla ya no la espere (r5 #11). */
    @Volatile private var vueltaDeSalida: Deferred<Boolean>? = null

    init {
        // Codex r5 #10: una acción con red sobre una reserva que tiene algo guardado sin red sube primero eso, en orden. Va por
        // aquí y no por Hilt: el repositorio no puede pedir al reintentador (él ya depende del repositorio).
        reservationRepository.subirPendientesDe = { id -> subirDe(id) }
    }

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        alcance = scope
        // hz:ea4f509b:D6 (founder, 7-dic; tarjeta hz:nube0000:naad377e) · Como la cola de mesas: se manda al abrir la app, al
        // volver la red y al volver el SERVIDOR (lo apaga la petición que falla y lo prende el ping de salud). Antes sólo se
        // oía al WiFi: con el WiFi arriba y el SERVIDOR de vuelta nada despertaba la cola. Sin reloj general: sólo el
        // despertador de las filas que el SERVIDOR contestó mal (Codex r6, A). `collect`, no `collectLatest`: una caída a media vuelta
        // no corta una petición en camino (cortarla podía dejar un alta hecha en el SERVIDOR sin enterarse, y repetirla).
        // Codex r5 #5: el aviso va a un buzón de uno (no se pierde si llega a media vuelta, y dos avisos hacen una sola vuelta
        // más). Antes, una caída y vuelta del SERVIDOR mientras la cola subía no despertaba otra vuelta.
        job = scope.launch {
            val despertador = Channel<Unit>(Channel.CONFLATED).also { buzon = it }
            launch {
                combine(connectivity.isConnected, connectivity.isServerReachable) { red, servidor -> red && servidor }
                    .collect { if (it) despertador.trySend(Unit) }
            }
            for (aviso in despertador) drain(porLaRed = true)
        }
    }

    /**
     * hz:ea4f509b:D6 (founder, 7-dic: «Subir primero y luego salir») · «Cerrar sesión» y «Cambiar sucursal» mandan la cola antes
     * de contar. La vuelta corre en el alcance de la app: si se acaba [plazoMs] se deja de esperar ([Salida.SUBIENDO]), pero una
     * petición en camino no se corta.
     */
    suspend fun subirAntesDeSalir(plazoMs: Long = PLAZO_AL_SALIR_MS): Salida {
        // Codex r5 #11: otro «Cerrar sesión» o «Reintentar» mientras sigue la vuelta espera ESA, no forma otra detrás del candado.
        val vuelta = vueltaDeSalida?.takeIf { it.isActive }
            ?: (alcance ?: CoroutineScope(currentCoroutineContext())).async { drain(); quedoSinRed }.also { vueltaDeSalida = it }
        val sinRed = withTimeoutOrNull(plazoMs) { vuelta.await() } ?: return Salida.SUBIENDO
        return if (sinRed) Salida.SIN_RED else Salida.TERMINO
    }

    /**
     * Codex r6, B · Con cambios del personal por subir, sólo entra quien los hizo («Cambiar usuario» y el candado, con el texto de
     * las ventas): saldrían con la sesión de quien entra. Lo que está en revisión no cuenta (D28). Mientras siga la vuelta de la
     * salida (r5 #11) cuenta al menos 1: una llegada del kiosco en camino también sale con esa sesión.
     */
    suspend fun frenoDelRelevo(): Int {
        val pendientes = ReservationRepository.pendientesDelPersonal(pendingDao.all())
        return if (vueltaDeSalida?.isActive == true) pendientes.coerceAtLeast(1) else pendientes
    }

    /**
     * Codex r5 #10 y r6 #5 · Lo guardado de una reserva antes de una acción con red. La vuelta corre en el alcance de la app y
     * se espera a lo más [PLAZO_AL_SALIR_MS]: si otra vuelta trae el candado, el botón no se queda ocupado (el repositorio dice
     * «Primero tiene que subir…») y la subida sigue sola, sin cortar una petición en camino.
     */
    private suspend fun subirDe(reserva: String) {
        val vuelta = (alcance ?: CoroutineScope(currentCoroutineContext())).async { drain(reserva = reserva) }
        withTimeoutOrNull(PLAZO_AL_SALIR_MS) { vuelta.await() }
    }

    /** Cómo acabó [subirAntesDeSalir]. Lo que quede después de [TERMINO] lo rechazó o no lo aceptó todavía el SERVIDOR. */
    enum class Salida { TERMINO, SIN_RED, SUBIENDO }

    /**
     * Manda lo pendiente, en orden. Con [only] sólo las filas de esa acción (el kiosco vacía las suyas sin tocar las del
     * personal). Devuelve el desenlace de las llegadas del kiosco que mandó en esta vuelta, por `rowId`.
     *
     * [porLaRed]: la despertó la red, el SERVIDOR de vuelta o el despertador de las filas, no una persona. Ahí una fila que el
     * SERVIDOR contestó mal y todavía espera ([espera]) se salta; «Reintentar», un toque del kiosco o abrir la app no.
     *
     * [reserva]: sólo lo de esa reserva (Codex r5 #10: lo que tiene que subir antes de una acción con red sobre ella).
     */
    suspend fun drain(only: String? = null, porLaRed: Boolean = false, reserva: String? = null): Map<Long, KioskTap.Outcome> = mutex.withLock {
        val pending = pendingDao.all().filter { (only == null || it.action == only) && (reserva == null || it.reservationId == reserva) }
        val kiosk = mutableMapOf<Long, KioskTap.Outcome>()
        // Codex r5 #12: `kioskParado` corta las llegadas que siguen en esta vuelta; `kioskSinRed` dice si fue por la red. Un
        // 429 o un 5xx también cortan, pero al salir no se dicen «Sin conexión» (r6 #3: tampoco un 5xx al renovar la sesión).
        var kioskParado = false
        var kioskSinRed = false
        val reciente = { id: Long -> porLaRed && espera[id]?.let { it.second > monotono() } == true }
        var sinRed = false
        var anySuccess = false
        // hz:ea4f509b:D6 (Codex r2 #5): una acción que se queda pendiente frena las siguientes de SU reserva en esta vuelta (si
        // no, la llegada entraba antes que la nota guardada antes y el SERVIDOR rechazaba la nota). Las demás reservas siguen.
        val frenadas = mutableSetOf<String>()
        for (entry in pending) {
            // D4: un aviso de la franja, no un envío (ya nace en cuarentena; esto sólo evita el log de «agotó intentos»).
            if (entry.action == KioskTap.CORRECTION) continue
            if (entry.attemptCount >= maxAttempts) {
                // Agotó los reintentos: se DEJA en la tabla, no se borra.
                //
                // Antes se borraba aquí y la acción del mesero desaparecía sin que
                // nadie se enterara — la mesa quedaba sin confirmar, o un cliente
                // sin cancelar, y no había dónde mirarlo. Conservarla es lo que
                // permite listarla en la cuarentena, igual que los cobros
                // rechazados: visible hasta que un gerente la resuelva a mano.
                android.util.Log.e(
                    "📅",
                    "Acción de reserva EN CUARENTENA tras $maxAttempts intentos: " +
                        "${entry.action} sobre ${entry.reservationId} — nunca llegó al server",
                )
                continue
            }
            // 🔴 Asistencia verificada: un teléfono tecleado sin red. ANTES de `valueOf` por lo mismo que la lista.
            if (entry.action == KioskPhone.ACTION) {
                val saved = KioskPhone.parse(entry.payloadJson)
                if (saved == null) {
                    pendingDao.incrementAttempt(entry.rowId, "Llegada sin datos guardados")
                    continue
                }
                if (saved.venueId != secureStorage.venueId) continue
                // Codex r6 #2: también respeta la espera tras una mala respuesta del SERVIDOR.
                if (kioskParado || reciente(entry.rowId)) continue
                val result = kioskApi.checkIn(saved.phone, saved.venueId, saved.occurredAt, saved.opId)
                val outcome = KioskPhone.outcome(result)
                when (outcome) {
                    KioskTap.Outcome.Sent -> {
                        withContext(NonCancellable) { pendingDao.delete(entry.rowId) }
                        espera.remove(entry.rowId)
                        anySuccess = true
                    }
                    // 🔴 Codex r3 #4: sin red, 5xx, 408 o 429 son pasajeros y NO gastan intento: la llegada se le prometió a la
                    // alumna («se registra sola»). Lo que la acota es el SERVIDOR: pasadas 72 h contesta 422 y va a cuarentena
                    // (r6: si el SERVIDOR sigue contestando mal, la acota el mismo tope de 72 h aquí). Se corta la vuelta (las
                    // demás esperan a la siguiente), como sin red.
                    KioskTap.Outcome.Kept -> {
                        val error = result.exceptionOrNull()
                        if (error == null || esSinRed(error)) {
                            kioskSinRed = true
                        } else if (masDe72h(entry, saved.occurredAt)) {
                            pendingDao.quarantine(entry.rowId, maxAttempts, KIOSK_TOO_OLD)
                            kiosk[entry.rowId] = KioskTap.Outcome.Refused(KIOSK_TOO_OLD)
                            continue
                        } else {
                            anotarEspera(entry.rowId)
                        }
                        kioskParado = true
                    }
                    // El servidor dijo que no (no hay reserva de ese teléfono en esa hora, más de 72 h): a la cuarentena,
                    // con su texto, a la vista del gerente.
                    is KioskTap.Outcome.Refused -> pendingDao.quarantine(entry.rowId, maxAttempts, outcome.message)
                }
                kiosk[entry.rowId] = outcome
                continue
            }
            // 🔴 ANTES de `valueOf`: una acción desconocida se BORRA ahí abajo, y una llegada no se puede perder.
            if (entry.action == KioskTap.ACTION) {
                val saved = KioskTap.parse(entry.payloadJson)
                if (saved == null) {
                    pendingDao.incrementAttempt(entry.rowId, "Llegada sin datos guardados")
                    continue
                }
                // De otra sucursal: se queda, sin gastar intento, para cuando vuelva esa sucursal.
                if (saved.venueId != secureStorage.venueId) continue
                // ponytail: tras un corte de red las demás llegadas esperan a la siguiente vuelta — una espera de red por
                // vuelta y no una por fila (con WiFi sin datos cada intento tarda hasta el tope de 10 s).
                if (kioskParado || reciente(entry.rowId)) continue
                val result = kioskApi.checkInReservation(saved.venueId, entry.reservationId, saved.closesAt, saved.msBeforeClose)
                val outcome = KioskTap.outcome(result.map { })
                when (outcome) {
                    KioskTap.Outcome.Sent -> {
                        // Ya está registrada: una cuarentena vieja de esta reserva (p. ej. 5xx agotados) quedó resuelta, y
                        // dejarla le quitaría el ✓ a una llegada que el servidor SÍ aceptó (Codex, código r3). Los dos
                        // borrados van juntos y sin cancelar: un toque de la de atrás no puede cortar entre uno y otro (r4).
                        withContext(NonCancellable) {
                            // D4: el aviso de la corrección va ANTES de borrar la fila. Si el proceso muere entre los dos, la
                            // fila se repite, el servidor devuelve la misma corrección y el aviso no se duplica (por su id).
                            result.getOrNull()?.let { avisarCorreccion(entry.reservationId, saved, it) }
                            pendingDao.delete(entry.rowId)
                            pendingDao.deleteQuarantined(KioskTap.ACTION, entry.reservationId, maxAttempts)
                        }
                        espera.remove(entry.rowId)
                        anySuccess = true
                    }
                    // Sin red o con una mala respuesta del SERVIDOR (5xx, 429…) no gasta intento (Codex r6, A): la fila espera y
                    // corta las llegadas de esta vuelta (r6 #2).
                    KioskTap.Outcome.Kept -> {
                        val error = result.exceptionOrNull()
                        if (masDe72h(entry, saved.closesAt)) {
                            // Tope de edad, el mismo del SERVIDOR (`KIOSK_MAX_OFFLINE_MS`): sólo cuando ESTA fila tampoco
                            // entró. Un «no» del servidor decide solo (él también tiene sus 72 h). Una fila así no cuenta
                            // como «sin red»: las de atrás sí se intentan.
                            pendingDao.quarantine(entry.rowId, maxAttempts, KIOSK_TOO_OLD)
                            kiosk[entry.rowId] = KioskTap.Outcome.Refused(KIOSK_TOO_OLD)
                            continue
                        }
                        kioskParado = true
                        if (error == null || esSinRed(error)) kioskSinRed = true else anotarEspera(entry.rowId)
                    }
                    is KioskTap.Outcome.Refused -> pendingDao.quarantine(entry.rowId, maxAttempts, outcome.message)
                }
                kiosk[entry.rowId] = outcome
                continue
            }
            val action = runCatching { ReservationAction.valueOf(entry.action) }.getOrNull()
            if (action == null) {
                pendingDao.delete(entry.rowId)
                continue
            }
            if (entry.reservationId in frenadas) continue
            if (reciente(entry.rowId)) {
                frenar(frenadas, entry)
                continue
            }
            // 🔴 TODO reintento va marcado como de fondo: lo dispara la vuelta de la
            // conexión, no un dedo. Un 403 aquí ya tiene su sitio —la cuarentena, que
            // guarda el motivo y la enseña— y sacarlo además como modal lo pintaba
            // encima de la pantalla en la que estuviera el mesero, una vez por acción
            // pendiente. Es el mismo defecto que el replay del outbox ya resolvió.
            // hz:ea4f509b:D6 (Codex r3 #1): una fila que ya no se puede leer (un alta de una versión vieja sin `duration`)
            // tronaba aquí antes de gastar intento: nunca salía, no se veía en revisión y frenaba lo de atrás. Va a revisión.
            val result: Result<Unit> = try { when (action) {
                ReservationAction.CONFIRM -> api.confirm(entry.reservationId, background = true).map { Unit }
                ReservationAction.CHECK_IN -> api.checkIn(entry.reservationId, background = true).map { Unit }
                ReservationAction.COMPLETE -> api.complete(entry.reservationId, background = true).map { Unit }
                ReservationAction.NO_SHOW -> api.noShow(entry.reservationId, background = true).map { Unit }
                ReservationAction.CANCEL -> {
                    val req = entry.payloadJson
                        ?.let { json.decodeFromString(CancelReservationRequest.serializer(), it) }
                        ?: CancelReservationRequest()
                    api.cancel(entry.reservationId, req, background = true)
                }
                ReservationAction.RESCHEDULE -> {
                    val req = json.decodeFromString(
                        RescheduleRequest.serializer(),
                        entry.payloadJson ?: error("Missing reschedule payload for ${entry.rowId}"),
                    )
                    api.reschedule(entry.reservationId, req, background = true).map { Unit }
                }
                ReservationAction.CREATE -> {
                    val req = json.decodeFromString(
                        CreateReservationRequest.serializer(),
                        entry.payloadJson ?: error("Missing create payload for ${entry.rowId}"),
                    )
                    api.create(req, background = true).map { Unit }
                }
                // hz:ea4f509b:D6 (founder, 7-dic): crear y editar ya no se guardan sin red, pero lo que una versión anterior dejó
                // en la cola sí sale, como siempre.
                ReservationAction.UPDATE -> {
                    val req = json.decodeFromString(
                        UpdateReservationRequest.serializer(),
                        entry.payloadJson ?: error("Missing update payload for ${entry.rowId}"),
                    )
                    api.update(entry.reservationId, req, background = true).map { Unit }
                }
            } } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) { // SerializationException y MissingFieldException
                pendingDao.quarantine(entry.rowId, maxAttempts, NO_SE_PUDO_LEER)
                continue
            } catch (e: IllegalStateException) { // `error("Missing … payload")`
                pendingDao.quarantine(entry.rowId, maxAttempts, NO_SE_PUDO_LEER)
                continue
            }
            val error = result.exceptionOrNull()
            when {
                // Codex r6 #6: el SERVIDOR dice que ya estaba así («No se puede cambiar de CONFIRMED a CONFIRMED»): ya quedó hecho.
                error == null || yaEstabaEnEseEstado(error) -> {
                    pendingDao.delete(entry.rowId)
                    espera.remove(entry.rowId)
                    anySuccess = true
                }
                // Codex r5 #7: un alta no lleva llave en el SERVIDOR. Si pudo haber llegado (corte a media petición, o un 502/504
                // del intermediario), repetirla podía crear otro folio sin que nadie tocara nada: a revisión, para mirar el
                // calendario. Lo que nunca salió (sin nombre, sin conectar, el certificado) sí espera a la siguiente vuelta.
                // r6 #8: un error que no es de red ni del SERVIDOR (un 2xx que no se pudo leer) también: el alta sí entró.
                action == ReservationAction.CREATE &&
                    ((error is IOException && !nuncaSalio(error)) || contestoElIntermediario(error) ||
                        (error !is IOException && error !is ReservationApiException)) ->
                    pendingDao.quarantine(entry.rowId, maxAttempts, ALTA_SIN_CONFIRMAR)
                // hz:ea4f509b:D6 · Sin red o corte a media petición (también `SesionSinRenovar`): la red vuelve sola, no
                // gasta intento. Antes cinco vueltas sin internet mandaban a revisión algo que el SERVIDOR nunca vio.
                esSinRed(error) -> {
                    sinRed = true
                    frenar(frenadas, entry)
                }
                // Un «no» de negocio (400, 403, 404, 409, 422…) no se arregla reintentando: a «Operaciones por revisar» AL
                // PRIMER intento, con su texto, como las llegadas del kiosco (`KioskTap.Outcome.Refused`). Antes gastaba los
                // cinco intentos y la gerente se enteraba vueltas después de haber salido de la pantalla.
                esRechazoDefinitivo(error) -> pendingDao.quarantine(entry.rowId, maxAttempts, error.message)
                // 5xx, 408, 429, 401 o una respuesta ilegible: pasajeros (Codex r6, A). No gastan intento: esperan su turno
                // y frenan lo de atrás de su reserva. Si lleva más de 24 h sin entrar, a revisión con su motivo, para que nada
                // quede en silencio (Codex r3 #3: la que va a revisión ya no frena lo de atrás).
                else -> if (ahora() - entry.createdAt > TOPE_PASAJERO_MS) {
                    pendingDao.quarantine(entry.rowId, maxAttempts, pasajeroMasDe24h(error.message))
                } else {
                    anotarEspera(entry.rowId)
                    frenar(frenadas, entry)
                }
            }
        }
        val vivas = pendingDao.all().filter { it.attemptCount < maxAttempts }.mapTo(HashSet()) { it.rowId }
        espera.keys.retainAll(vivas)
        programarDespertador()
        // Coalesce into a single change signal per drain — mirrors iOS's
        // ReservationActionsRetrier (post once per drain with >=1 success; an
        // all-failure drain posts nothing) so stale screens refresh exactly once.
        if (anySuccess) reservationRepository.notifyChanged()
        // Una vuelta sólo del kiosco (o de una reserva) no borra lo que quedó del resto.
        quedoSinRed = sinRed || kioskSinRed || ((only != null || reserva != null) && quedoSinRed)
        kiosk
    }

    /**
     * D4 · el SERVIDOR corrigió solo el «No asistió» de esta llegada y dejó algo pendiente: entra a la franja como aviso
     * con «Marcar resuelta». Una corrección limpia no deja aviso (la campanita y el correo ya avisan al gerente). Un aviso
     * por corrección: la misma `correction.id` (respuesta perdida y repetida) no crea otro.
     */
    private suspend fun avisarCorreccion(reservationId: String, saved: KioskTap.Saved, c: KioskTap.Correction) {
        if (c.pending.isEmpty()) return
        val yaEsta = pendingDao.all().any { it.action == KioskTap.CORRECTION && KioskTap.parseCorrection(it.payloadJson)?.id == c.id }
        if (yaEsta) return
        pendingDao.insert(
            PendingReservationActionEntity(
                reservationId = reservationId,
                action = KioskTap.CORRECTION,
                payloadJson = KioskTap.correctionPayload(c.copy(name = saved.name, tappedAt = saved.tappedAt(), venueId = saved.venueId)),
                attemptCount = maxAttempts,
            ),
        )
    }

    /**
     * 🔴 Nunca manda a cuarentena una llegada que el SERVIDOR aceptaría (Codex código r2 #2). Pide las DOS edades contra la
     * hora del aparato AHORA: desde el cierre que vio la persona (hora del SERVIDOR) y desde `createdAt` (hora del aparato
     * al guardarla). Un reloj atrasado al guardar y luego corregido falla la primera; uno adelantado todo el tiempo, la
     * segunda.
     *
     * ponytail: queda un caso — el reloj estaba bien al guardar y luego salta más de 72 h hacia ADELANTE, y ese envío falla
     * por transporte: va a cuarentena antes de tiempo (visible, el gerente la registra a mano). Si pesa, medir «ahora» con
     * la hora del SERVIDOR (el encabezado `Date` de la última respuesta) en vez del reloj del aparato.
     */
    private fun masDe72h(entry: PendingReservationActionEntity, closesAt: String): Boolean {
        val cierre = runCatching { java.time.Instant.parse(closesAt).toEpochMilli() }.getOrNull() ?: return false
        val ahora = ahora()
        return ahora - cierre > KIOSK_MAX_AGE_MS && ahora - entry.createdAt > KIOSK_MAX_AGE_MS
    }

    /**
     * Un 4xx del SERVIDOR que no cambia por esperar. 408 (se agotó el tiempo) y 429 (vas muy rápido) son 4xx por número y
     * pasajeros por significado, igual que en [KioskTap.outcome]. 401 tampoco: es la sesión, no la reserva (con otra
     * sesión la misma acción entra), y mandarlo a revisión haría que la gerente rehiciera algo que no fue rechazado. Un
     * `VERSION_CONFLICT` tampoco (otro aparato escribió a la vez; el SERVIDOR lo trata como pasajero en su cola). La regla no
     * mira el código del negocio: `CREDIT_PACK_PARTY_SIZE_LOCKED`, `DEPOSIT_PENDING_EDIT_LOCKED` o el que venga caen igual.
     */
    private fun esRechazoDefinitivo(error: Throwable): Boolean =
        // Codex r5 #8: sólo si lo contestó el SERVIDOR (`propia`); la página HTML de un intermediario no decide sobre la reserva.
        error is ReservationApiException && error.propia && error.status in 400..499 && error.status !in PASAJEROS_4XX &&
            error.code !in CODIGOS_PASAJEROS && MENSAJES_PASAJEROS.none { error.message?.contains(it) == true }

    /** Codex r6, A · La fila espera 30 s, 1, 2 y 5 min (y se queda en 5) desde esta respuesta pasajera. */
    private fun anotarEspera(rowId: Long) {
        val fallos = (espera[rowId]?.first ?: 0) + 1
        espera[rowId] = fallos to monotono() + ESPERAS_MS[minOf(fallos, ESPERAS_MS.size) - 1]
    }

    /**
     * Codex r6 #1 · Un solo despertador, a la hora de la fila que antes vuelve a tocar: manda al buzón de la red, que hace una
     * vuelta como la de la red (se salta lo que todavía espera). Sin él, una fila que la red se saltó no volvía a salir nunca.
     */
    private fun programarDespertador() {
        despertadorDeFilas?.cancel()
        val ahora = monotono()
        val siguiente = espera.values.map { it.second }.filter { it > ahora }.minOrNull() ?: return
        val buzon = buzon ?: return
        despertadorDeFilas = alcance?.launch { delay(siguiente - ahora); buzon.trySend(Unit) }
    }

    /** Las altas comparten el id local `PENDING_NEW` y son reservas distintas: una no frena a otra. */
    private fun frenar(frenadas: MutableSet<String>, entry: PendingReservationActionEntity) {
        if (entry.reservationId != ReservationRepository.PENDING_NEW) frenadas += entry.reservationId
    }

    /**
     * Sin red o un corte: espera a la red. Una sesión que no se renovó porque el SERVIDOR tropezó (`servidor:5xx`) es una mala
     * respuesta del SERVIDOR, como cualquier 5xx: espera su turno y tiene el tope de 24 h (Codex r1 #6).
     */
    private fun esSinRed(error: Throwable): Boolean =
        error is IOException && !(error is SesionSinRenovar && error.motivo.startsWith("servidor:"))

    companion object {
        /** hz:ea4f509b:D6 (Codex r3 #1): el motivo en revisión de una fila guardada que ya no se puede leer. */
        const val NO_SE_PUDO_LEER = "No se pudo leer este cambio guardado en el aparato. Revisa la reserva y vuelve a hacerlo si hace falta."
        /** Codex r5 #7: el motivo en revisión de un alta vieja que pudo haber llegado al SERVIDOR sin que se supiera. */
        const val ALTA_SIN_CONFIRMAR =
            "Sin confirmar: se cortó la conexión mientras se creaba esta reserva. Revisa el calendario: si no aparece, créala otra vez."
        /** Cuánto espera «Cerrar sesión» o «Cambiar sucursal» a que suba lo de reservas antes de contar. */
        const val PLAZO_AL_SALIR_MS = 8_000L
        /**
         * Codex r6, A: lo que espera una fila tras cada mala respuesta seguida del SERVIDOR (y se queda en la última). La primera
         * es más que la vuelta que provoca el propio error (ping cada 10 s + 5 s de plazo).
         */
        val ESPERAS_MS = listOf(30_000L, 60_000L, 120_000L, 300_000L)
        /** Codex r6, A: pasado esto desde que se guardó, una mala respuesta más la manda a revisión (como el tope de Square). */
        const val TOPE_PASAJERO_MS = 24 * 60 * 60_000L
        fun pasajeroMasDe24h(motivo: String?): String =
            "Lleva más de 24 horas sin poder subirse" + (motivo?.takeIf { it.isNotBlank() }?.let { ": el servidor contestó «$it»" } ?: "") +
                ". Revisa la reserva y vuelve a hacerlo si hace falta."
        private val PASAJEROS_4XX = setOf(401, 408, 429)
        private val CODIGOS_PASAJEROS = setOf("VERSION_CONFLICT")
        // Dos escrituras a la vez sobre la misma reserva, que el SERVIDOR manda SIN código (Codex r1 #1): el 409 de
        // `withSerializableRetry` cuando agota sus reintentos y el 400 del CAS de la edición. Esperar sí los arregla.
        // ponytail: se reconocen por su texto; si el SERVIDOR les pone código, cambia a CODIGOS_PASAJEROS. Si el texto
        // cambia, caen a revisión con su mensaje (lo visible, nunca lo perdido).
        // Codex r2 #3: la llegada que choca con un cambio de clase a la vez trae el mismo código que una reserva cancelada
        // (RESERVATION_NOT_CHECKINABLE); sólo su texto dice que es una carrera.
        private val MENSAJES_PASAJEROS = listOf(
            "Conflicto de concurrencia persistente",
            "ya fue modificada por otro proceso",
            "cambio mientras se registraba la llegada",
        )
        private const val KIOSK_MAX_AGE_MS = 72 * 60 * 60_000L
        private const val KIOSK_TOO_OLD = "La llegada lleva más de 72 horas sin poder enviarse."
    }
}
