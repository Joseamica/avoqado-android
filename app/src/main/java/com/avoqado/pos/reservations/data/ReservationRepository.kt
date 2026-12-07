package com.avoqado.pos.reservations.data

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
import com.avoqado.pos.reservations.data.model.UndoNoShowPlan
import com.avoqado.pos.reservations.data.model.UndoNoShowResult
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationStateMachine
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.inject.Inject
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.inject.Singleton

data class ReservationTimeSlot(
    val time: java.time.LocalTime,
    val available: Boolean,
    val reason: String? = null,
) {
    val isFull: Boolean get() = !available && reason == "FULL"
}

@Singleton
class ReservationRepository @Inject constructor(
    private val api: ReservationApi,
    private val pendingDao: PendingReservationActionDao,
    private val connectivity: ConnectivityMonitor,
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
    ): Result<List<Reservation>> =
        api.calendar(dateFrom, dateTo, background = background, rafaga = rafaga)

    /** [venueId]: la sucursal de un aviso de la franja (null = la de la sesión). */
    /** [background]: sin el aviso de permisos ni el PIN de gerente en un 403 (D13: la consulta de la clase pendiente es opcional). */
    suspend fun fetchOne(id: String, venueId: String? = null, background: Boolean = false): Result<Reservation> =
        api.get(id, venueId, background)

    /**
     * D6 · A: sólo con internet. Sin red no se manda ni se guarda nada ([OfflineRequiredException]). Con una respuesta dudosa
     * (se cortó, tiempo agotado, SERVIDOR colgado) se vuelve a leer la reserva: si el cambio quedó es éxito, si no
     * [NotSavedException], y si tampoco se puede leer [UnknownOutcomeException]. Repetir es seguro: el SERVIDOR rechaza
     * pasar de X a X, y ese rechazo se relee ([AlreadyDoneException]).
     */
    suspend fun runAction(
        reservationId: String,
        action: ReservationAction,
        payload: ActionPayload? = null,
    ): Result<Reservation?> {
        if (!connectivity.isOnline()) return Result.failure(OfflineRequiredException(mensajeSinRed(action)))
        val result = when (action) {
            ReservationAction.CONFIRM -> api.confirm(reservationId).map { it as Reservation? }
            ReservationAction.CHECK_IN -> api.checkIn(reservationId).map { it as Reservation? }
            ReservationAction.COMPLETE -> api.complete(reservationId).map { it as Reservation? }
            ReservationAction.NO_SHOW -> api.noShow(reservationId).map { it as Reservation? }
            ReservationAction.CANCEL -> api.cancel(
                reservationId,
                (payload as? ActionPayload.Cancel)?.toRequest() ?: CancelReservationRequest(),
            ).map { null }
            ReservationAction.RESCHEDULE -> api.reschedule(
                reservationId,
                (payload as ActionPayload.Reschedule).toRequest(),
            ).map { it as Reservation? }
            ReservationAction.CREATE -> error("CREATE is not a runAction transition; call createReservation()")
            ReservationAction.UPDATE -> error("UPDATE is not a runAction transition; call updateReservation()")
        }
        val e = result.exceptionOrNull() ?: return result.also { _changes.tryEmit(Unit) }
        return when {
            nuncaSalio(e) -> Result.failure(OfflineRequiredException(mensajeSinRed(action)))
            esDudosa(e) -> releer(reservationId, action, payload, e, dudosa = true)
            e is ReservationApiException && (e.status == 400 || e.status == 409) ->
                releer(reservationId, action, payload, e, dudosa = false)
            else -> result
        }
    }

    /** [dudosa]: no se sabe si el cambio entró. Si no, es un 400/409 que puede ser «ya estaba así». */
    private suspend fun releer(
        id: String,
        action: ReservationAction,
        payload: ActionPayload?,
        original: Throwable,
        dudosa: Boolean,
    ): Result<Reservation?> {
        val actual = api.releer(id).getOrElse {
            return Result.failure(if (dudosa) UnknownOutcomeException(SIN_SABER_SI_SE_GUARDO) else original)
        }
        // Reagendar: inicio Y fin (Codex A1 #4: alargar con el mismo inicio y un choque de mesa no es «ya estaba así»).
        val quedo = if (action == ReservationAction.RESCHEDULE) {
            (payload as? ActionPayload.Reschedule)
                ?.let { mismoInstante(actual.startsAt, it.startsAt) && mismoInstante(actual.endsAt, it.endsAt) } == true
        } else {
            actual.status == destino(action)
        }
        // Releída: las pantallas (calendario, lista) vuelven a leer y enseñan cómo quedó de verdad.
        _changes.tryEmit(Unit)
        return when {
            quedo && dudosa -> Result.success(actual)
            // Ya estaba así (otro aparato, o un intento anterior sí entró): se enseña, sin repetir efectos (la comanda).
            quedo -> Result.failure(AlreadyDoneException(actual))
            // Codex A1 #3: otra persona ya la movió a donde esta acción no aplica: no se invita a repetir.
            dudosa && !ReservationStateMachine.canExecute(actual.status, action) -> Result.failure(ChangedMeanwhileException(actual))
            dudosa -> Result.failure(NotSavedException(actual))
            else -> Result.failure(original)
        }
    }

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
                    )
                }.getOrNull()
            }
        }

    suspend fun reservationSettings(): Result<ReservationSettingsContract> = api.settings()

    suspend fun productStaff(productId: String): Result<ProductStaffContract> = api.productStaff(productId)

    /** D6 · A: crear y editar también sólo con internet. Una respuesta dudosa no se adivina: se dice que no sabemos. */
    suspend fun createReservation(request: CreateReservationRequest): Result<Reservation?> =
        escribir(ReservationAction.CREATE, SIN_SABER_SI_SE_CREO) { api.create(request) }

    suspend fun updateReservation(id: String, request: UpdateReservationRequest): Result<Reservation?> =
        escribir(ReservationAction.UPDATE, SIN_SABER_SI_SE_GUARDO) { api.update(id, request) }

    private suspend fun escribir(
        action: ReservationAction,
        sinSaber: String,
        block: suspend () -> Result<Reservation>,
    ): Result<Reservation?> {
        if (!connectivity.isOnline()) return Result.failure(OfflineRequiredException(mensajeSinRed(action)))
        val r = block()
        val e = r.exceptionOrNull() ?: return r.map { it as Reservation? }.also { _changes.tryEmit(Unit) }
        return Result.failure(
            when {
                nuncaSalio(e) -> OfflineRequiredException(mensajeSinRed(action))
                // La agenda vuelve a leer: ahí se ve si quedó antes de hacerlo otra vez (Codex A1 #8).
                esDudosa(e) -> UnknownOutcomeException(sinSaber).also { _changes.tryEmit(Unit) }
                else -> e
            },
        )
    }

    sealed interface ActionPayload {
        data class Cancel(val reason: String?) : ActionPayload {
            fun toRequest() = CancelReservationRequest(reason)
        }

        data class Reschedule(
            val startsAt: String,
            val endsAt: String,
            val notificationChannel: com.avoqado.pos.reservations.data.model.RescheduleNotificationChannel? = null,
            val customMessage: String? = null,
            val allowOverCapacity: Boolean? = null,
        ) : ActionPayload {
            fun toRequest() = RescheduleRequest(
                startsAt,
                endsAt,
                notificationChannel,
                customMessage,
                allowOverCapacity,
            )
        }
    }

    /** Lo que dice la red, no un rechazo: la pantalla lo pinta neutro (gris), nunca en rojo, y la reserva no cambió sola. */
    open class AvisoNeutro(message: String) : Exception(message)

    /** Sólo funciona con red: no se mandó ni se guardó nada. */
    class OfflineRequiredException(message: String) : AvisoNeutro(message)

    /** Un aviso que trae la reserva releída: [current] es como está ahora en el SERVIDOR. */
    open class AvisoConReserva(message: String, val current: Reservation) : AvisoNeutro(message)

    /** La respuesta se perdió y la relectura dice que NO quedó, y todavía se puede hacer. */
    class NotSavedException(current: Reservation) : AvisoConReserva(NO_SE_GUARDO, current)

    /** El SERVIDOR dijo que no porque ya estaba así. */
    class AlreadyDoneException(current: Reservation) : AvisoConReserva(YA_ESTABA, current)

    /** La respuesta se perdió y, al releer, otra persona ya la había movido a donde esta acción no aplica. */
    class ChangedMeanwhileException(current: Reservation) : AvisoConReserva(CAMBIO, current)

    /** La respuesta se perdió y tampoco se pudo releer. */
    class UnknownOutcomeException(message: String) : AvisoNeutro(message)

    companion object {
        /** Las filas viejas: con menos intentos que éstos nunca tuvieron respuesta final; con éstos, el SERVIDOR las rechazó. */
        const val MAX_ATTEMPTS = 5

        const val NO_SE_GUARDO = "No se guardó. Puedes intentarlo otra vez."
        const val YA_ESTABA = "Ya estaba así: no se cambió nada."
        const val CAMBIO = "La reserva cambió mientras se guardaba. Revisa cómo quedó."
        const val SIN_SABER_SI_SE_GUARDO = "Sin conexión: no sabemos si se guardó. Revisa la reserva cuando regrese el internet."
        const val SIN_SABER_SI_SE_CREO = "Sin conexión: no sabemos si se creó. Revisa la agenda antes de crearla otra vez."
        const val REVISAR_VERSION_ANTERIOR =
            "Se guardó sin internet en una versión anterior: revisa la reserva y repítelo si hace falta."

        fun mensajeSinRed(action: ReservationAction): String {
            val para = when (action) {
                ReservationAction.CONFIRM -> "confirmar la reserva"
                ReservationAction.CHECK_IN -> "marcar la llegada"
                ReservationAction.COMPLETE -> "completar la reserva"
                ReservationAction.NO_SHOW -> "marcar «No se presentó»"
                ReservationAction.CANCEL -> "cancelar la reserva"
                ReservationAction.RESCHEDULE -> "reagendar"
                ReservationAction.CREATE -> "crear una reserva"
                ReservationAction.UPDATE -> "editar"
            }
            return "Sin conexión: para $para necesitas internet. Inténtalo cuando regrese."
        }

        /** Por qué una fila vieja espera a una persona: nunca tuvo respuesta, o lo que dijo el SERVIDOR al rechazarla. */
        fun motivoDeRevision(entry: PendingReservationActionEntity): String? =
            if (entry.attemptCount < MAX_ATTEMPTS) REVISAR_VERSION_ANTERIOR else entry.lastError?.takeIf { it.isNotBlank() }

        private fun destino(action: ReservationAction): ReservationStatus? = when (action) {
            ReservationAction.CONFIRM -> ReservationStatus.CONFIRMED
            ReservationAction.CHECK_IN -> ReservationStatus.CHECKED_IN
            ReservationAction.COMPLETE -> ReservationStatus.COMPLETED
            ReservationAction.NO_SHOW -> ReservationStatus.NO_SHOW
            ReservationAction.CANCEL -> ReservationStatus.CANCELLED
            else -> null
        }

        private fun mismoInstante(a: String, b: String): Boolean =
            runCatching { java.time.Instant.parse(a) == java.time.Instant.parse(b) }.getOrDefault(false)

        /**
         * Seguro no salió del aparato: no conectó. Si OkHttp ya había intentado antes con otra conexión (`suppressed`), ese
         * intento pudo llegar: entonces es dudosa.
         */
        private fun nuncaSalio(e: Throwable): Boolean = e.suppressed.isEmpty() && (
            e is ConnectException || e is UnknownHostException || e is NoRouteToHostException ||
                e is SSLHandshakeException || e is SSLPeerUnverifiedException
            )

        /** Pudo llegar o no: cualquier otra falla de red, un 2xx que no se pudo leer, o un 408/5xx de un intermediario. */
        private fun esDudosa(e: Throwable): Boolean = when (e) {
            is com.avoqado.pos.core.data.network.SesionSinRenovar -> false // no salió: la pantalla ya tiene su texto
            is IOException -> true
            is kotlinx.serialization.SerializationException -> true
            is ReservationApiException -> e.status == 408 || e.status >= 500
            else -> false
        }
    }
}
