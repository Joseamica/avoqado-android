package com.avoqado.pos.reservations.data

import com.avoqado.pos.core.data.network.nuncaSalio
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.reservations.data.model.CancelReservationRequest
import com.avoqado.pos.reservations.data.model.CreateReservationRequest
import com.avoqado.pos.reservations.data.model.ProductStaffContract
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationFilters
import com.avoqado.pos.reservations.data.model.ReservationListResponse
import com.avoqado.pos.reservations.data.model.ReservationSettingsContract
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.RescheduleRequest
import com.avoqado.pos.reservations.data.model.UndoCheckInRequest
import com.avoqado.pos.reservations.data.model.UndoNoShowPlan
import com.avoqado.pos.reservations.data.model.UndoNoShowResult
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.presentation.detail.comoLoDejo
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.time.Duration
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

data class ReservationTimeSlot(
    val time: java.time.LocalTime,
    val available: Boolean,
    val reason: String? = null,
    /** Ids de quien está libre a esa hora. `null`: el SERVIDOR no lo dijo. */
    val personalLibre: Set<String>? = null,
) {
    val isFull: Boolean get() = !available && reason == "FULL"
}

@Singleton
class ReservationRepository @Inject constructor(
    private val api: ReservationApi,
    private val pendingDao: PendingReservationActionDao,
    private val connectivity: ConnectivityMonitor,
    /** hz:0e9fdf20:D24. Default, sólo para las pruebas que lo construyen a mano. */
    val enLaCaja: ToquesEnLaCaja = ToquesEnLaCaja(guardado = null) { true },
) {
    private val _lastList = MutableStateFlow<ReservationListResponse?>(null)
    val lastList: StateFlow<ReservationListResponse?> = _lastList.asStateFlow()

    /**
     * Emits after every successful mutation (create, update, runAction). Consumers (calendar /
     * list view models) collect this to refetch their data so the UI stays consistent with
     * server state without each screen polling on resume. `extraBufferCapacity = 1` +
     * `DROP_OLDEST` makes emits lossless from the producer side even when no one is collecting.
     */
    private val _changes = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private val _yaLaMovieron = MutableSharedFlow<Pair<String, YaLaMovieronException>>(extraBufferCapacity = 8)

    /** hz:4088e050:D6: el id y el horario de hoy que trajo el «ya la habían movido»: lo enseñan todas las fichas abiertas de esa reserva. */
    val yaLaMovieron: SharedFlow<Pair<String, YaLaMovieronException>> = _yaLaMovieron.asSharedFlow()

    /** Para quien cambia algo del SERVIDOR por fuera de este repositorio (el «Sí llegó» de la cuarentena). */
    fun notifyChanged() {
        _changes.tryEmit(Unit)
    }

    // MARK: - D6 · A (founder, 7-dic, como Square): las filas que dejó la cola de una versión anterior ya NO se mandan.
    // Todas esperan a una persona en «Operaciones por revisar», con su motivo ([motivoDeRevision]); nada se borra solo.

    val quarantinedCount: Flow<Int> = pendingDao.pendingCount()

    suspend fun quarantinedActions(): List<PendingReservationActionEntity> = pendingDao.all()

    /** El gerente la resolvió a mano (volvió a agendar, llamó al cliente) y la descarta. */
    suspend fun dismissQuarantined(rowId: Long) = pendingDao.delete(rowId)

    suspend fun fetchList(
        filters: ReservationFilters,
        background: Boolean = false,
    ): Result<ReservationListResponse> {
        val r = api.list(filters, background = background)
        r.getOrNull()?.let { _lastList.value = it }
        return r
    }

    suspend fun fetchCalendar(
        dateFrom: String,
        dateTo: String,
        background: Boolean = false,
        rafaga: String? = null,
        todosLosEstados: Boolean = false,
    ): Result<List<Reservation>> =
        api.calendar(dateFrom, dateTo, background = background, rafaga = rafaga, todosLosEstados = todosLosEstados)

    /** [venueId]: la sucursal de un aviso de la franja (null = la de la sesión). */
    /** [background]: sin el aviso de permisos ni el PIN de gerente en un 403 (D13: la consulta de la clase pendiente es opcional). */
    suspend fun fetchOne(id: String, venueId: String? = null, background: Boolean = false): Result<Reservation> =
        api.get(id, venueId, background)

    /**
     * Un repaso que nadie pidió: callado, con su plazo corto, y uno fallido no prende «Sin conexión» en la caja. El plazo va también aquí: el de
     * la petición no cuenta lo que tarda en renovarse la sesión.
     */
    suspend fun releer(id: String): Result<Reservation> =
        withTimeoutOrNull(PLAZO_DE_RELECTURA_MS) { api.releer(id) } ?: Result.failure(java.net.SocketTimeoutException("Sin respuesta en 5 s"))

    /**
     * D6 · B simplificada (coordinadora, 7-dic; dentro de la «A» del founder: sólo con internet, como Square). Sin red no se manda
     * ni se guarda nada ([OfflineRequiredException]). Cada toque lleva su llave, creada ANTES de mandar, y se manda UNA vez con su
     * tope ([PLAZO_DE_ESCRITURA_MS], renovar la sesión incluido). Con una respuesta dudosa: [UnknownOutcomeException] con la
     * reserva releída, sin deducir nada de ella; nada se reenvía solo. Si la persona lo vuelve a tocar, va con la MISMA llave (menos lo que
     * contesta por su dinero, abajo) y el SERVIDOR lo aplica una sola vez. «Ya estaba así» ([AlreadyDoneException]) sólo cuando el SERVIDOR lo dice (`already`).
     */
    suspend fun runAction(
        reservationId: String,
        action: ReservationAction,
        payload: ActionPayload? = null,
    ): Result<Reservation?> {
        if (!connectivity.isOnline()) return Result.failure(OfflineRequiredException(mensajeSinRed(action)))
        val toque = Toque(reservationId, action, payload)
        val deshace = action == ReservationAction.UNDO_CHECK_IN
        // Una llegada sin respuesta guardó su llave. Si ahora se deshace, la SIGUIENTE llegada es otro toque: con aquella llave el SERVIDOR
        // contestaría que ésa ya se deshizo, y habría que tocar dos veces.
        // Vale para las dos llegadas: la de la barra y la de «Todavía no le cobramos».
        if (deshace) llaves.keys.removeIf { it.reservationId == reservationId && it.action == ReservationAction.CHECK_IN }
        val contestaElAnticipo = payload == ActionPayload.ContestaElAnticipo || (payload as? ActionPayload.NoSePresento)?.contestaElAnticipo == true
        val plazo = when (action) {
            ReservationAction.UNDO_CHECK_IN -> PLAZO_CON_GERENTE_MS
            ReservationAction.DEPOSIT_REQUEST, ReservationAction.DEPOSIT_SEND, ReservationAction.DEPOSIT_REMOVE -> PLAZO_DEL_ANTICIPO_MS
            // hz:0e9fdf20:D24: quien no puede cobrar o reembolsar lo hace con el PIN de un gerente.
            ReservationAction.DEPOSIT_RECEIVE, ReservationAction.DEPOSIT_PAY_BACK -> PLAZO_CON_GERENTE_MS + PLAZO_DEL_ANTICIPO_MS
            else -> PLAZO_DE_ESCRITURA_MS
        }
        // hz:0e9fdf20:D4: lo que contesta por su dinero lleva otra llave en cada toque. Con la de antes el SERVIDOR repite lo que contestó
        // entonces, y eso pudo cambiar desde ahí; con otra contesta cómo está hoy, y nunca lo devuelve dos veces. Igual «No se
        // presentó» de quien no puede decidirlo: la repetida no dice si cambió de hora. Menos «Todavía no le cobramos»: esa ruta siempre
        // contesta lo de hoy, y con otra llave diría «ya estaba» y su comanda no saldría.
        // hz:0e9fdf20:D23: también mandar la liga. El SERVIDOR ya no la manda dos veces en el mismo minuto; con la llave de antes, pasado ese
        // minuto repetía «enviada» sin mandarla.
        // hz:db4e970e:D1: y quién la atendió: repetida con la de antes diría «listo» aunque entre medio alguien la hubiera regresado. Repetirla no
        // hace nada dos veces, y no pisa a otra persona: va con a quién enseñaba la ficha.
        val mueve = payload as? ActionPayload.EnLaCaja
        val pregunta = payload as? ActionPayload.ComoQuedoEnLaCaja
        val enLaCaja = mueve?.toque ?: pregunta?.toque
        if (mueve != null && !this.enLaCaja.empezar(mueve.toque)) return Result.failure(AvisoNeutro(NO_SE_PUDO_GUARDAR_AQUI))
        val porSuDinero = payload?.deposit != null || payload is ActionPayload.NoSePresento || (contestaElAnticipo && action != ReservationAction.CHECK_IN) ||
            action == ReservationAction.DEPOSIT_KEEP || action == ReservationAction.DEPOSIT_REFUND || action == ReservationAction.DEPOSIT_SETTLED ||
            action == ReservationAction.DEPOSIT_SEND || action == ReservationAction.CHANGE_STAFF
        val llave = if (enLaCaja != null) enLaCaja.llave to 0L else if (porSuDinero) java.util.UUID.randomUUID().toString() to 0L else llaveDe(toque)
        val r = conLlave(toque.takeUnless { porSuDinero || enLaCaja != null }, action, reservationId, sinSaberSiSeGuardo(action), llave, plazo) { llave ->
            if (pregunta != null) {
                api.comoQuedoEnLaCaja(reservationId, recibio = action == ReservationAction.DEPOSIT_RECEIVE, llave).map { it as Reservation? }
            } else when (action) {
                ReservationAction.CONFIRM -> api.confirm(reservationId, llave).map { it as Reservation? }
                ReservationAction.CHECK_IN -> api.checkIn(reservationId, llave, contestaElAnticipo).map { it as Reservation? }
                ReservationAction.UNDO_CHECK_IN -> (payload as ActionPayload.UndoCheckIn).let {
                    val contexto = "Para deshacer la llegada de ${it.deQuien} y cancelar su cuenta sin cobrar"
                    api.undoCheckIn(reservationId, UndoCheckInRequest(it.expectedCheckedInAt), contexto)
                }
                ReservationAction.COMPLETE -> api.complete(reservationId, llave).map { it as Reservation? }
                ReservationAction.NO_SHOW -> api.noShow(
                    reservationId, llave, contestaElAnticipo, payload?.deposit, (payload as? ActionPayload.NoSePresento)?.expectedStartsAt,
                ).map { it as Reservation? }
                ReservationAction.DEPOSIT_SETTLED -> api.depositSettled(reservationId, llave).map { it as Reservation? }
                ReservationAction.DEPOSIT_REFUND ->
                    if (payload == ActionPayload.DevolverAQuienNoVino) api.noShow(reservationId, llave, deposit = payload.deposit).map { it as Reservation? }
                    else api.depositRefund(reservationId, llave, contestaElAnticipo).map { it as Reservation? }
                ReservationAction.DEPOSIT_KEEP -> api.depositKeep(reservationId, llave).map { it as Reservation? }
                // hz:0e9fdf20:D23: sólo es «listo» si la liga salió. Si no, quedó pedido y falta que alguien se la mande: se dice con la ficha al día.
                ReservationAction.DEPOSIT_REQUEST -> (payload as ActionPayload.PedirAnticipo).let { p ->
                    api.requestDeposit(reservationId, p.amount, p.porWhatsApp, llave).mapCatching {
                        if (it.whatsapp != "SENT") throw AvisoConReserva(if (p.porWhatsApp) PEDIDO_SIN_MANDAR else PEDIDO_COPIA_LA_LIGA, it.reservation)
                        it.reservation
                    }
                }
                ReservationAction.DEPOSIT_SEND -> api.sendDepositLink(reservationId, llave, (payload as ActionPayload.DeEseAnticipo).pedidoEl).mapCatching {
                    if (it.whatsapp != "SENT") throw AvisoConReserva(NO_SE_PUDO_MANDAR, it.reservation)
                    it.reservation
                }
                ReservationAction.DEPOSIT_REMOVE ->
                    api.removeDepositRequest(reservationId, llave, (payload as ActionPayload.DeEseAnticipo).pedidoEl).map { it as Reservation? }
                ReservationAction.DEPOSIT_RECEIVE -> mueve!!.let {
                    api.receiveDeposit(reservationId, it.amount!!, it.toque.enLaCaja, it.pedidoEl, llave).map { r -> r as Reservation? }
                }
                ReservationAction.DEPOSIT_PAY_BACK -> mueve!!.let {
                    val paraElGerente = "Para devolverle ${it.toque.cuanto} ${comoLoDejo(it.toque.paidWith)} a ${it.toque.deQuien}"
                    api.payBackDeposit(reservationId, it.toque.enLaCaja, it.contesta, paraElGerente, llave).map { r -> r as Reservation? }
                }
                ReservationAction.CANCEL -> api.cancel(
                    reservationId,
                    (payload as? ActionPayload.Cancel)?.toRequest() ?: CancelReservationRequest(),
                    llave,
                )
                ReservationAction.RESCHEDULE -> api.reschedule(
                    reservationId,
                    (payload as ActionPayload.Reschedule).toRequest(),
                    llave,
                ).map { it as Reservation? }
                ReservationAction.CHANGE_STAFF -> (payload as ActionPayload.QuienLaAtendio).let { p ->
                    val cambio = UpdateReservationRequest(assignedStaffId = JsonPrimitive(p.staffId), expectedStaffId = JsonPrimitive(p.antes))
                    api.update(reservationId, cambio, llave).map { it as Reservation? }
                }
                ReservationAction.CREATE -> error("CREATE is not a runAction transition; call createReservation()")
                ReservationAction.UPDATE -> error("UPDATE is not a runAction transition; call updateReservation()")
            }
        }
        enLaCaja?.let { anotarComoQuedo(it, r, preguntando = pregunta != null) }
        val releida = (r.exceptionOrNull() as? UnknownOutcomeException)?.current
        val rechazo = r.exceptionOrNull() as? ReservationApiException
        return when {
            action == ReservationAction.RESCHEDULE && rechazo?.code == "APPOINTMENT_TIME_CHANGED" ->
                Result.failure(YaLaMovieronException(rechazo.message, horarioDeHoy = rechazo.horarioDeHoy))
            action == ReservationAction.RESCHEDULE && r.isSuccess && payload is ActionPayload.Reschedule ->
                comoQuedoAlReagendar(reservationId, payload, r)
            // Sin respuesta, y al releerla ya hay OTRA llegada: con «no sabemos si se guardó» se volvería a tocar y se borraría la verdadera.
            payload is ActionPayload.UndoCheckIn && releida?.status == ReservationStatus.CHECKED_IN &&
                releida.checkedInAt != payload.expectedCheckedInAt -> Result.failure(AvisoConReserva(ES_OTRA_LLEGADA, releida))
            else -> r
        }.also { final -> (final.exceptionOrNull() as? YaLaMovieronException)?.let { _yaLaMovieron.tryEmit(reservationId to it) } }
    }

    /** Sólo un «sí» del SERVIDOR saca «Entrégale». Al preguntar, sólo un «no quedó» lo quita: sin permiso o sin sesión, sigue sin saberse. */
    private fun anotarComoQuedo(t: ToqueEnLaCaja, r: Result<Reservation?>, preguntando: Boolean) {
        val e = r.exceptionOrNull()
        when {
            r.isSuccess -> enLaCaja.quedo(t.llave) { if (t.accion == ReservationAction.DEPOSIT_PAY_BACK) it.copy(enDuda = false, porEntregar = true) else null }
            e is UnknownOutcomeException -> enLaCaja.quedo(t.llave) { it.copy(enDuda = true) }
            preguntando && (e as? ReservationApiException)?.code != INTENTO_DESCARTADO -> Unit
            else -> enLaCaja.quedo(t.llave) { null }
        }
    }

    /**
     * Codex A4 #3: el éxito de reagendar puede ser la respuesta guardada de esa llave (la primera se perdió) aunque otra persona
     * ya haya cancelado o movido la cita. Antes de celebrar se relee: si no quedó en el nuevo horario, o está cancelada, se dice
     * en gris lo que hay. Sin relectura, manda la respuesta del SERVIDOR.
     */
    private suspend fun comoQuedoAlReagendar(id: String, p: ActionPayload.Reschedule, r: Result<Reservation?>): Result<Reservation?> {
        val releida = runCatching { releer(id) }.getOrNull()?.getOrNull() ?: return r
        // Codex A5 #6: el inicio Y el fin (otra persona pudo dejarla más corta con el mismo inicio). Codex A6 #2: contra lo que
        // GUARDÓ el SERVIDOR (su respuesta), no contra lo pedido: una cita de duración fija puede quedar con otro fin, legítimo.
        val guardada = r.getOrNull()
        val enElNuevoHorario = runCatching {
            java.time.Instant.parse(releida.startsAt) == java.time.Instant.parse(guardada?.startsAt ?: p.startsAt) &&
                (guardada == null || java.time.Instant.parse(releida.endsAt) == java.time.Instant.parse(guardada.endsAt))
        }.getOrDefault(true)
        return when {
            releida.status == com.avoqado.pos.reservations.data.model.ReservationStatus.CANCELLED ->
                Result.failure(AvisoConReserva(REAGENDADA_PERO_CANCELADA, releida))
            !enElNuevoHorario -> Result.failure(YaLaMovieronException(NO_QUEDO_EN_ESE_HORARIO, releida))
            else -> r
        }
    }

    /** Lo que identifica un toque: la misma reserva, la misma acción y los mismos datos. Otro motivo = otro toque. */
    private data class Toque(val reservationId: String, val action: ReservationAction, val payload: ActionPayload?)

    /** La llave viva de cada toque (y desde cuándo): la usa el siguiente toque igual mientras ningún éxito la consuma. */
    private val llaves = java.util.concurrent.ConcurrentHashMap<Toque, Pair<String, Long>>()

    /** Reloj monotónico de las llaves y los avisos (las pruebas ponen el suyo). */
    internal var reloj: () -> Long = { System.nanoTime() / 1_000_000 }

    // ponytail: una llave guardada vence a los 10 min. Así un toque horas después (la reserva ya cambió por otro lado) no recibe
    // la respuesta repetida de entonces; dentro de ese rato, el SERVIDOR responde lo mismo para la misma llave.
    private fun llaveDe(toque: Toque): Pair<String, Long> {
        val ahora = reloj()
        // Reagendar ya distingue cada decisión con su `intento`: mientras su confirmación siga abierta, es la misma llave (Codex r5 #1).
        val noVence = (toque.payload as? ActionPayload.Reschedule)?.intento != null
        return llaves.compute(toque) { _, viva ->
            viva?.takeIf { noVence || ahora - it.second < VIGENCIA_DE_LLAVE_MS } ?: (java.util.UUID.randomUUID().toString() to ahora)
        }!!
    }

    /**
     * Manda UNA vez con la llave, con su tope. Corre aunque la pantalla se cierre (`NonCancellable`): el cambio termina de
     * mandarse y su respuesta llega. [toque] null = aquí no se guarda la llave: es del formulario (crear y editar), o de un solo toque.
     *
     * Codex A3 #2: el primer éxito CONSUME la llave del toque. Otro éxito con la misma llave (dos toques a la vez en esta
     * pantalla) es la respuesta repetida del SERVIDOR: va con `outcome =` [REPETIDA] y no imprime otra comanda.
     */
    private suspend fun conLlave(
        toque: Toque?,
        action: ReservationAction,
        reservationId: String?,
        sinSaber: String,
        llave: Pair<String, Long>,
        plazo: Long = PLAZO_DE_ESCRITURA_MS,
        intento: suspend (String) -> Result<Reservation?>,
    ): Result<Reservation?> = withContext(NonCancellable) {
        val r = withTimeoutOrNull(plazo) { intento(llave.first) }
            ?: Result.failure(java.net.SocketTimeoutException("Sin respuesta en ${plazo / 1000} s"))
        val e = r.exceptionOrNull()
        if (e == null) {
            val primera = toque == null || llaves.remove(toque, llave)
            _changes.tryEmit(Unit)
            val reserva = r.getOrNull()
            return@withContext when {
                // hz:0e9fdf20:D1: aquí `already` habla de la llegada, no de la cuenta, que sí se pudo abrir (o fallar otra vez, `orderError`).
                // La comanda ya salió con la primera.
                reserva?.outcome == "already" && toque?.payload == ActionPayload.ContestaElAnticipo -> Result.success(reserva.copy(outcome = REPETIDA))
                reserva?.outcome == "already" -> Result.failure(AlreadyDoneException(reserva, YA_ESTABA))
                primera || reserva == null -> r
                else -> Result.success(reserva.copy(outcome = REPETIDA))
            }
        }
        when {
            nuncaSalio(e) -> Result.failure(OfflineRequiredException(mensajeSinRed(action)))
            e is com.avoqado.pos.core.data.network.SesionSinRenovar -> r // no salió: la pantalla ya tiene su texto
            esDudosa(e) -> {
                // No sabemos si quedó. La llave se queda para el siguiente toque. La relectura es sólo para enseñarla, con el
                // cliente de reservas (Codex A3 #8): no se deduce nada de ella ni se manda a recargar las demás pantallas.
                val actual = reservationId?.let { releer(it).getOrNull() }
                Result.failure(UnknownOutcomeException(sinSaber, actual))
            }
            else -> {
                // Una respuesta real del SERVIDOR (un «no», 401, 403 o 429): se dice tal cual; el siguiente toque es otro.
                toque?.let { llaves.remove(it, llave) }
                if (e is ReservationApiException || e is AvisoConReserva) _changes.tryEmit(Unit) // el anticipo sí quedó pedido, aunque su liga no salió
                if ((e as? ReservationApiException)?.code == "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY") {
                    Result.failure(LlaveYaUsadaException())
                } else {
                    r
                }
            }
        }
    }

    /**
     * El aviso de una hoja que se cerró a media escritura: lo enseña la ficha de la reserva (Codex A2 #3), con la reserva como la
     * releyó el SERVIDOR cuando se pudo ([reserva]).
     */
    data class Aviso(val texto: String, val sinRed: Boolean, val reserva: Reservation? = null)

    private val _avisosDeHojas = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** El id de la reserva que tiene un aviso nuevo de una hoja cerrada. Sólo lo oye la ficha: no recarga las pantallas. */
    val avisosDeHojas: SharedFlow<String> = _avisosDeHojas.asSharedFlow()

    private val avisos = java.util.concurrent.ConcurrentHashMap<String, Pair<Aviso, Long>>()

    /** Codex A4 #6: sólo avisa a la ficha; no manda a recargar las pantallas por el cliente general. */
    fun dejarAviso(reservationId: String, aviso: Aviso) {
        avisos[reservationId] = aviso to reloj()
        _avisosDeHojas.tryEmit(reservationId)
    }

    /** Una sola vez; si nadie volvió a la ficha en un minuto, ya no se enseña. */
    fun tomarAviso(reservationId: String): Aviso? =
        avisos.remove(reservationId)?.takeIf { (_, desde) -> reloj() - desde < 60_000 }?.first

    private val porPedirAnticipo = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** hz:0e9fdf20:D23: la cita recién creada con «Pedir anticipo» prendido. Su ficha abre esa ventana una sola vez, no cada vez que se vuelve a pintar. */
    fun pedirAnticipoAlAbrir(reservationId: String) {
        porPedirAnticipo += reservationId
    }

    fun tocaPedirAnticipo(reservationId: String): Boolean = porPedirAnticipo.remove(reservationId)

    /** El nombre de una clienta registrada (para una fila vieja de «Operaciones por revisar»); null si no se pudo leer. */
    suspend fun nombreDelCliente(customerId: String): String? =
        withTimeoutOrNull(PLAZO_DE_RELECTURA_MS) { api.cliente(customerId) }?.getOrNull()?.fullName

    // MARK: - D4 · «Sí llegó»: SOLO EN LÍNEA a propósito. Mueve el paquete y el depósito en el SERVIDOR; sin red no se
    // llama (no es un valor de `ReservationAction`: rompería los `when` exhaustivos).

    // [venueId] en las tres: la sucursal del aviso de la franja (null = la de la sesión).

    suspend fun previewUndoNoShow(reservationId: String, venueId: String? = null): Result<UndoNoShowPlan> =
        enLinea(UndoNoShowTexts.OFFLINE) { api.previewUndoNoShow(reservationId, venueId) }

    suspend fun undoNoShow(reservationId: String, reason: String? = null, venueId: String? = null): Result<UndoNoShowResult> =
        enLinea(UndoNoShowTexts.OFFLINE) { api.undoNoShow(reservationId, reason, venueId) }
            .also { if (it.isSuccess) _changes.tryEmit(Unit) }

    suspend fun resolveNoShowCorrection(reservationId: String, note: String? = null, venueId: String? = null): Result<String?> =
        enLinea(UndoNoShowTexts.OFFLINE_RESOLVE) { api.resolveNoShowCorrection(reservationId, note, venueId) }
            .also { if (it.isSuccess) _changes.tryEmit(Unit) }

    private suspend fun <T> enLinea(sinRed: String, block: suspend () -> Result<T>): Result<T> =
        if (connectivity.isOnline()) block() else Result.failure(OfflineRequiredException(sinRed))

    /** Horas reservables del día en la zona del venue (server = fuente de verdad). */
    suspend fun availableSlots(
        date: java.time.LocalDate,
        durationMin: Int?,
        zone: java.time.ZoneId,
        productId: String? = null,
        staffId: String? = null,
        includeFull: Boolean = false,
        windowSemantics: String? = null,
    ): Result<List<ReservationTimeSlot>> =
        api.availability(date.toString(), durationMin, productId, staffId, includeFull, windowSemantics).map { slots ->
            slots.mapNotNull { slot ->
                runCatching {
                    ReservationTimeSlot(
                        time = VenueTimeZone.at(java.time.Instant.parse(slot.startsAt), zone.id).toLocalTime(),
                        available = slot.available,
                        reason = slot.reason,
                        personalLibre = slot.availableStaff?.mapTo(mutableSetOf()) { it.id },
                    )
                }.getOrNull()
            }
        }

    /** hz:dfe25992:D27: ids de las mesas que otra reserva necesita en ese rato. */
    suspend fun reservedTables(
        inicio: java.time.Instant,
        durationMin: Int?,
        productId: String?,
        reservationId: String?,
    ): Result<Set<String>> = api.reservedTables(inicio.toString(), durationMin, productId, reservationId).map { it.tableIds.toSet() }

    suspend fun reservationSettings(): Result<ReservationSettingsContract> = api.settings()

    suspend fun productStaff(productId: String): Result<ProductStaffContract> = api.productStaff(productId)

    /**
     * D6 · B: crear y editar también sólo con internet. [llave] es del formulario (la guarda su pantalla): un segundo «Crear» o
     * «Guardar» del mismo formulario es el mismo para el SERVIDOR, y no hace otra cita.
     */
    suspend fun createReservation(request: CreateReservationRequest, llave: String): Result<Reservation?> {
        if (!connectivity.isOnline()) return Result.failure(OfflineRequiredException(mensajeSinRed(ReservationAction.CREATE)))
        // Codex A4 #2: tras un alta dudosa, el mismo formulario capturado otra vez (otra pantalla, otra llave) repite la llave de
        // aquélla durante 10 min: si sí entró, el SERVIDOR repite su respuesta y queda un solo folio.
        val ahora = reloj()
        val usada = altasDudosas[request]?.takeIf { ahora - it.second < VIGENCIA_DE_LLAVE_MS }?.first ?: llave
        val r = conLlave(null, ReservationAction.CREATE, null, SIN_SABER_SI_SE_CREO, usada to 0L) { api.create(request, it).map { r -> r as Reservation? } }
        when {
            r.isSuccess -> altasDudosas.remove(request)
            r.exceptionOrNull() is UnknownOutcomeException -> {
                altasDudosas.values.removeIf { ahora - it.second >= VIGENCIA_DE_LLAVE_MS }
                altasDudosas[request] = usada to ahora
            }
        }
        return r
    }

    /** Lo que se mandó en un alta dudosa → su llave y desde cuándo. */
    private val altasDudosas = java.util.concurrent.ConcurrentHashMap<CreateReservationRequest, Pair<String, Long>>()

    suspend fun updateReservation(id: String, request: UpdateReservationRequest, llave: String): Result<Reservation?> {
        if (!connectivity.isOnline()) return Result.failure(OfflineRequiredException(mensajeSinRed(ReservationAction.UPDATE)))
        // Sin releerla aquí: el formulario se vuelve a abrir con su propia lectura, y dos podían decir cosas distintas (hz:dfe25992:D27).
        return conLlave(null, ReservationAction.UPDATE, null, SIN_SABER_SI_SE_GUARDO, llave to 0L) { api.update(id, request, it).map { r -> r as Reservation? } }
    }

    sealed interface ActionPayload {
        /** hz:0e9fdf20:D4: qué se contestó por lo que el cliente ya pagó en línea; null si no se contestó nada. */
        val deposit: String? get() = null

        /** [expectedStartsAt], aquí y en [NoSePresento]: la hora de la cita que se decidió. Si la movieron, el SERVIDOR lo rechaza. */
        data class Cancel(val reason: String?, override val deposit: String? = null, val expectedStartsAt: String? = null) : ActionPayload {
            fun toRequest() = CancelReservationRequest(reason, deposit, expectedStartsAt)
        }

        /** [expectedCheckedInAt]: la llegada que enseña la ficha; el SERVIDOR no deshace otra. [deQuien]: lo que lee el gerente. */
        data class UndoCheckIn(val expectedCheckedInAt: String?, val deQuien: String) : ActionPayload

        /** hz:0e9fdf20:D1: contesta «¿Qué pasó en la caja?». Aparte de decírselo al SERVIDOR, su llave no es la del botón de la barra. */
        data object ContestaElAnticipo : ActionPayload

        /** hz:db4e970e:D1 · [antes]: a quién enseñaba la ficha; null, a nadie. */
        data class QuienLaAtendio(val staffId: String, val antes: String?) : ActionPayload

        /**
         * «No se presentó» con dinero de por medio. [deposit]: qué se hace con él; null si quien la marca no puede decidirlo. [contestaElAnticipo]:
         * salió de «No vino».
         */
        data class NoSePresento(override val deposit: String?, val contestaElAnticipo: Boolean, val expectedStartsAt: String? = null) : ActionPayload

        /**
         * «Se le devuelven» en una que ya dice «No se presentó». Va por la ruta de marcarla: si en ese rato le pusieron «Sí llegó», contesta
         * error; la de devolver le cancelaría su cuenta.
         */
        data object DevolverAQuienNoVino : ActionPayload {
            override val deposit: String get() = "REFUND"
        }

        /**
         * hz:0e9fdf20:D23. [amount] en pesos, ya revisado. [vista]: `updatedAt` de la cita que enseñaba la ficha. El mismo toque sobre la misma
         * lectura lleva la misma llave: no se supo si quedó, y no pide dos. Si ya se leyó otra cosa, es otro toque.
         */
        data class PedirAnticipo(val amount: String, val porWhatsApp: Boolean, val vista: String?) : ActionPayload

        /**
         * Mandar su liga o quitarlo. [pedidoEl]: `depositRequestedAt` del que se vio. Es también lo que distingue un toque de otro: sin él, quitar
         * $100 sin respuesta, pedir $200 y quitarlos repetía el «listo» de los $100 y los $200 seguían.
         */
        data class DeEseAnticipo(val pedidoEl: String?) : ActionPayload

        /**
         * hz:0e9fdf20:D24, recibirlo o devolverlo. Al recibir: [amount], y [pedidoEl], cuándo se pidió el que estaba pintado. Al devolver,
         * [contesta]: es «Le cobramos todo», de «¿Qué pasó en la caja?».
         */
        data class EnLaCaja(val toque: ToqueEnLaCaja, val amount: String? = null, val pedidoEl: String? = null, val contesta: Boolean = false) : ActionPayload

        /** «Revisar»: ese toque se quedó sin respuesta. Sólo pregunta: repetirlo podía registrarlo por primera vez (Codex código r2 #2). */
        data class ComoQuedoEnLaCaja(val toque: ToqueEnLaCaja) : ActionPayload

        data class Reschedule(
            val startsAt: String,
            val endsAt: String,
            val notificationChannel: com.avoqado.pos.reservations.data.model.RescheduleNotificationChannel? = null,
            val customMessage: String? = null,
            val allowOverCapacity: Boolean? = null,
            val expectedStartsAt: String? = null,
            val expectedEndsAt: String? = null,
            val duration: Int? = null,
            /** Cuál decisión es: una por cada vez que se abre la confirmación. No se manda: repetirla lleva la misma llave, y otra igual, otra. */
            val intento: String? = null,
        ) : ActionPayload {
            fun toRequest() = RescheduleRequest(
                startsAt,
                endsAt,
                notificationChannel,
                customMessage,
                allowOverCapacity,
                expectedStartsAt,
                expectedEndsAt,
                duration,
            )
        }
    }

    /** Lo que dice la red, no un rechazo: la pantalla lo pinta neutro (gris), nunca en rojo, y la reserva no cambió sola. */
    open class AvisoNeutro(message: String) : Exception(message)

    /** Sólo funciona con red: no se mandó ni se guardó nada. */
    class OfflineRequiredException(message: String) : AvisoNeutro(message)

    /** Un aviso que trae la reserva: [current] es como está ahora en el SERVIDOR (null si no se pudo leer). */
    open class AvisoConReserva(message: String, val current: Reservation?) : AvisoNeutro(message)

    /** El SERVIDOR dijo que ya estaba así (`outcome = already`): no se cambió nada y no se repiten efectos (la comanda). */
    class AlreadyDoneException(current: Reservation, message: String = YA_ESTABA) : AvisoConReserva(message, current)

    /**
     * hz:4088e050:D6: otra persona le cambió el horario mientras se reagendaba: se elige otra vez, desde el de hoy. [horarioDeHoy] viene en
     * el mismo «no» del SERVIDOR, así que se enseña aunque ya no se pueda releer.
     */
    class YaLaMovieronException(message: String, current: Reservation? = null, private val horarioDeHoy: HorarioDeHoy? = null) :
        AvisoConReserva(message, current) {
        fun comoEsta(enPantalla: Reservation?): Reservation? = current ?: horarioDeHoy?.let { hoy ->
            val minutos = Duration.between(Instant.parse(hoy.startsAt), Instant.parse(hoy.endsAt)).toMinutes().toInt()
            enPantalla?.copy(startsAt = hoy.startsAt, endsAt = hoy.endsAt, duration = minutos, updatedAt = hoy.updatedAt)
        }
    }

    /** Sin respuesta: no sabemos si quedó. [current] es la relectura, sin deducir nada de ella. */
    class UnknownOutcomeException(message: String, current: Reservation? = null) : AvisoConReserva(message, current)

    /** La llave del formulario ya se había mandado con otros datos: el siguiente intento lleva otra. */
    class LlaveYaUsadaException : AvisoNeutro(YA_SE_MANDO_CON_OTROS_DATOS)

    companion object {
        /** Las filas viejas: con menos intentos que éstos nunca tuvieron respuesta final; con éstos, el SERVIDOR las rechazó. */
        const val MAX_ATTEMPTS = 5

        /** El tope de un toque, renovar la sesión incluido (Codex A3 #7); el cliente de escritura tiene el mismo. */
        const val PLAZO_DE_ESCRITURA_MS = 10_000L
        /** «Deshacer llegada»: la petición, lo que tarde el PIN del gerente y el reenvío con él. Un SERVIDOR callado lo corta antes el cliente. */
        const val PLAZO_CON_GERENTE_MS =
            com.avoqado.pos.core.data.network.ManagerOverrideCoordinator.PROMPT_TIMEOUT_MS + 2 * PLAZO_DE_ESCRITURA_MS
        const val PLAZO_DE_RELECTURA_MS = 5_000L
        /** hz:0e9fdf20:D23: el SERVIDOR espera a WhatsApp o a Stripe antes de contestar. */
        const val PLAZO_DEL_ANTICIPO_MS = 25_000L
        const val NO_SE_PUDO_MANDAR = "No se pudo mandar por WhatsApp: copia la liga y mándasela tú."
        const val PEDIDO_SIN_MANDAR = "Anticipo pedido. $NO_SE_PUDO_MANDAR"
        const val PEDIDO_COPIA_LA_LIGA = "Anticipo pedido. Copia la liga y mándasela al cliente."
        const val NO_SE_PUDO_GUARDAR_AQUI = "No se pudo guardar en este aparato, así que no se registró nada. Inténtalo otra vez."
        const val INTENTO_DESCARTADO = "DEPOSIT_ATTEMPT_DISCARDED"
        private const val VIGENCIA_DE_LLAVE_MS = 10 * 60_000L

        const val ES_OTRA_LLEGADA = "Esa llegada ya se deshizo. La de ahora es otra, más nueva: revísala."

        /** La respuesta repetida de una llave que ya consumió otro toque de este aparato: no imprime otra comanda. */
        const val REPETIDA = "repeated"

        const val YA_ESTABA = "Ya estaba así: no se cambió nada."
        const val REAGENDADA_PERO_CANCELADA = "Ya está cancelada."
        const val NO_QUEDO_EN_ESE_HORARIO = "No quedó en ese horario: así está ahora."
        const val SIN_SABER_SI_SE_GUARDO = "Sin conexión: no sabemos si se guardó. Revisa cómo quedó."
        /** hz:ea4f509b:D6 (opción A): sin respuesta, la comanda de la llegada no salió de esta tablet, y no hay reimpresión. */
        const val SI_LA_COMANDA_NO_SALIO = "Si ya dice «Llegó», puede que su comanda no haya salido: confírmalo con quien la atiende."

        fun sinSaberSiSeGuardo(action: ReservationAction): String = when (action) {
            ReservationAction.CHECK_IN -> "$SIN_SABER_SI_SE_GUARDO $SI_LA_COMANDA_NO_SALIO"
            ReservationAction.DEPOSIT_SEND -> "Sin conexión: no sabemos si se mandó. Revisa a qué hora dice «Enviada por WhatsApp»."
            ReservationAction.DEPOSIT_RECEIVE -> "No sabemos si se registró. No le cobres otra vez: toca «Revisar»."
            ReservationAction.DEPOSIT_PAY_BACK -> "No sabemos si se registró. No entregues nada todavía: toca «Revisar»."
            else -> SIN_SABER_SI_SE_GUARDO
        }
        const val SIN_SABER_SI_SE_CREO =
            "Sin conexión: no sabemos si se creó. Toca «Crear» otra vez cuando regrese el internet: no se duplica."
        const val YA_SE_MANDO_CON_OTROS_DATOS = "Ya se había mandado con otros datos: revisa la agenda antes de crearla otra vez."
        const val REVISAR_VERSION_ANTERIOR =
            "Se guardó sin internet en una versión anterior: revisa cómo quedó y repítelo si hace falta."

        /** [palabra]: «anticipo» o «depósito», como se le dice en esa reserva. */
        fun mensajeSinRed(action: ReservationAction, palabra: String = "anticipo"): String {
            val para = when (action) {
                ReservationAction.CONFIRM -> "confirmarla"
                ReservationAction.CHECK_IN -> "marcar la llegada"
                ReservationAction.UNDO_CHECK_IN -> "deshacer la llegada"
                ReservationAction.COMPLETE -> "completarla"
                ReservationAction.NO_SHOW -> "marcar «No se presentó»"
                ReservationAction.CANCEL -> "cancelarla"
                ReservationAction.RESCHEDULE -> "reagendar"
                ReservationAction.CREATE -> "agendar"
                ReservationAction.UPDATE -> "editar"
                ReservationAction.CHANGE_STAFF -> "cambiar quién atendió"
                ReservationAction.DEPOSIT_SETTLED -> "contestar qué pasó con el $palabra"
                ReservationAction.DEPOSIT_REFUND -> "devolver el $palabra"
                ReservationAction.DEPOSIT_KEEP -> "decir qué hacer con su dinero"
                ReservationAction.DEPOSIT_REQUEST -> "pedir el anticipo"
                ReservationAction.DEPOSIT_SEND -> "mandar la liga"
                ReservationAction.DEPOSIT_REMOVE -> "quitar el anticipo"
                ReservationAction.DEPOSIT_RECEIVE -> "recibir el anticipo"
                ReservationAction.DEPOSIT_PAY_BACK -> "registrar la devolución del $palabra"
            }
            return "Sin conexión: para $para necesitas internet. Inténtalo cuando regrese."
        }

        /** Por qué una fila vieja espera a una persona: nunca tuvo respuesta, o lo que dijo el SERVIDOR al rechazarla. */
        fun motivoDeRevision(entry: PendingReservationActionEntity): String? =
            if (entry.attemptCount < MAX_ATTEMPTS) REVISAR_VERSION_ANTERIOR else entry.lastError?.takeIf { it.isNotBlank() }

        /** Pudo llegar o no: cualquier otra falla de red (el tope incluido), un 2xx ilegible, o un 408/5xx de un intermediario. */
        private fun esDudosa(e: Throwable): Boolean = when (e) {
            is com.avoqado.pos.core.data.network.SesionSinRenovar -> false // no salió: la pantalla ya tiene su texto
            is IOException -> true
            is kotlinx.serialization.SerializationException -> true
            // 409 IDEMPOTENCY_IN_FLIGHT: la primera con esta llave sigue en el SERVIDOR; no sabemos cómo termina.
            is ReservationApiException -> e.status == 408 || e.status >= 500 || e.code == "IDEMPOTENCY_IN_FLIGHT"
            else -> false
        }
    }
}
