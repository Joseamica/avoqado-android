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
import com.avoqado.pos.reservations.data.model.RescheduleRequest
import com.avoqado.pos.reservations.data.model.UndoNoShowPlan
import com.avoqado.pos.reservations.data.model.UndoNoShowResult
import com.avoqado.pos.reservations.data.model.UpdateReservationRequest
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.map
import javax.inject.Inject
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
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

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

    /**
     * Lets external callers (e.g. [ReservationActionsRetrier] after an offline-queue drain)
     * signal that server state changed without going through a mutation method here.
     */
    fun notifyChanged() {
        _changes.tryEmit(Unit)
    }

    /**
     * Lo que falta por subir en esta sucursal: los cambios del personal y las llegadas del kiosco de ESTA sucursal (Codex r4
     * #10: contaba las de otra, que no salen hasta volver a ella). Lo que está en revisión no cuenta.
     */
    fun pendingActionsCount(venueId: String?): Flow<Int> = pendingDao.observeAll().map {
        pendientesDelPersonal(it) + com.avoqado.pos.kiosk.data.KioskTap.pendingFor(it, venueId, MAX_ATTEMPTS)
    }

    /** Acciones que agotaron los reintentos y esperan resolución manual. */
    val quarantinedCount: Flow<Int> = pendingDao.exhaustedCount(MAX_ATTEMPTS)

    suspend fun quarantinedActions(): List<PendingReservationActionEntity> = pendingDao.exhausted(MAX_ATTEMPTS)

    /** Llegadas del kiosco guardadas sin red que todavía se van a mandar con esta sucursal (Modo Autoservicio 0.e). */
    suspend fun pendingKioskArrivals(venueId: String?): Int =
        com.avoqado.pos.kiosk.data.KioskTap.pendingFor(pendingDao.all(), venueId, MAX_ATTEMPTS)

    /**
     * hz:ea4f509b:D6 (Codex r1 #2 y r2) · Cambios del personal (confirmar, llegada, cancelar…) guardados sin red que todavía se
     * van a mandar. La fila no guarda su sucursal y sale con la que esté activa: cambiar de sucursal o cerrar sesión antes
     * de subirla la mandaba a otra, que contestaba «No se encontró…». Frena la salida igual que las llegadas del kiosco.
     */
    suspend fun pendientesDelPersonal(): Int = pendientesDelPersonal(pendingDao.all())

    /**
     * Codex r5 #10 · Lo pone [ReservationActionsRetrier] al nacer: sube lo guardado sin red de una reserva. Una acción con red sobre
     * ella lo llama antes para no adelantarse (si no, la llegada entraba primero y el SERVIDOR rechazaba luego la nota guardada).
     */
    @Volatile internal var subirPendientesDe: (suspend (String) -> Unit)? = null

    private suspend fun tienePendientes(reservationId: String): Boolean =
        pendingDao.all().any { it.reservationId == reservationId && pendientesDelPersonal(listOf(it)) > 0 }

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

    suspend fun runAction(
        reservationId: String,
        action: ReservationAction,
        payload: ActionPayload? = null,
    ): Result<Reservation?> {
        if (!connectivity.isOnline()) {
            // hz:ea4f509b:D6 (7-dic): reagendar va con internet, como editar: cambia la hora y sin red no se sabe si el horario
            // nuevo sigue libre. Lo que una versión anterior dejó guardado sí sale (el reintentador lo manda). Codex r6: crear y
            // editar tampoco se guardan aquí; así la cola sólo puede traer altas y ediciones de una versión anterior.
            if (action in SOLO_CON_RED) return Result.failure(OfflineRequiredException(SIN_RED_EDITAR_O_CREAR))
            pendingDao.enqueue(
                PendingReservationActionEntity(
                    reservationId = reservationId,
                    action = action.name,
                    payloadJson = payload?.toJson(json),
                ),
            )
            return Result.failure(OfflineEnqueuedException(action))
        }
        antesLoGuardado(reservationId)?.let { return Result.failure(it) }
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
        // Codex r6 #6: «ya estaba así» (la confirmación guardada salió justo antes de este toque) es éxito.
        val final = if (yaEstabaEnEseEstado(result.exceptionOrNull())) Result.success(null) else result
        if (final.isSuccess) _changes.tryEmit(Unit)
        return final
    }

    /**
     * Codex r5 #10 y r6 #7 · Antes de una acción con red sobre una reserva, sube lo que esa reserva guardó sin red, en orden. Si no
     * subió (el SERVIDOR no contestó, pidió esperar, u otra vuelta sigue en camino tras 8 s): no se adelanta. Lo que fue a revisión
     * ya no frena.
     */
    private suspend fun antesLoGuardado(reservationId: String): CambioAnteriorPorSubirException? {
        if (!tienePendientes(reservationId)) return null
        subirPendientesDe?.invoke(reservationId)
        return if (tienePendientes(reservationId)) CambioAnteriorPorSubirException() else null
    }

    // MARK: - D4 · «Sí llegó»: SOLO EN LÍNEA a propósito. Mueve el paquete y el depósito en el SERVIDOR; sin red no se
    // llama ni se encola (no es un valor de `ReservationAction`: rompería los `when` exhaustivos y el reintentador).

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

    /** Lo que sólo funciona con red: no se guardó nada, la pantalla lo dice y el botón queda en gris. */
    class OfflineRequiredException(message: String) : Exception(message)

    /** Codex r5 #10: no se mandó nada; antes tiene que subir lo que esta reserva guardó sin red. */
    class CambioAnteriorPorSubirException : Exception(CAMBIO_ANTERIOR_POR_SUBIR)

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

    /**
     * hz:ea4f509b:D6 (founder, 7-dic: «Editar/crear con internet») · Crear y editar ya no se guardan sin red: un alta o un
     * cambio guardado en el aparato salía después contra una agenda que otro ya había movido (una clase llena, un paquete
     * que no deja cambiar personas) y el SERVIDOR lo rechazaba cuando la gerente ya se había ido. Lo del día (llegada,
     * confirmar, completar, no se presentó, cancelar) sí sigue sin red, por [runAction].
     */
    suspend fun createReservation(request: CreateReservationRequest): Result<Reservation?> =
        enLinea(SIN_RED_EDITAR_O_CREAR) { api.create(request).map { it as Reservation? } }
            .also { if (it.isSuccess) _changes.tryEmit(Unit) }

    suspend fun updateReservation(id: String, request: UpdateReservationRequest): Result<Reservation?> =
        enLinea(SIN_RED_EDITAR_O_CREAR) {
            // Codex r6 #7: «Guardar» no se adelanta a lo que esta reserva guardó sin red (una cancelación, una nota vieja).
            antesLoGuardado(id)?.let { return@enLinea Result.failure(it) }
            api.update(id, request).map { it as Reservation? }
        }.also { if (it.isSuccess) _changes.tryEmit(Unit) }

    sealed interface ActionPayload {
        fun toJson(json: Json): String

        data class Cancel(val reason: String?) : ActionPayload {
            fun toRequest() = CancelReservationRequest(reason)
            override fun toJson(json: Json): String =
                json.encodeToString(CancelReservationRequest.serializer(), CancelReservationRequest(reason))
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
            override fun toJson(json: Json): String =
                json.encodeToString(RescheduleRequest.serializer(), toRequest())
        }
    }

    /**
     * La acción SE GUARDÓ y se enviará al reconectar. Viaja como `failure` porque
     * no hay reserva actualizada que devolver, pero NO es un fallo: la pantalla
     * tiene que decirlo así.
     *
     * Antes el mensaje era "Action CONFIRM enqueued for retry" y las pantallas lo
     * pintaban tal cual en el hueco del error. El mesero leía un error en inglés,
     * veía la reserva sin cambiar, y volvía a tocar — encolando la acción otra vez.
     */
    class OfflineEnqueuedException(val action: ReservationAction) :
        Exception(mensajeEncolado(action))

    companion object {
        /** Espejo del límite del reintentador: pasado esto, va a cuarentena. */
        const val MAX_ATTEMPTS = 5

        /** Ver [pendientesDelPersonal]: las del kiosco y las que ya están en revisión no cuentan. */
        fun pendientesDelPersonal(rows: List<PendingReservationActionEntity>): Int =
            rows.count { r -> r.attemptCount < MAX_ATTEMPTS && ReservationAction.entries.any { it.name == r.action } }

        /** Sin red no se guardan en la cola (D6, 7-dic): sólo pueden llegar de una versión anterior. */
        private val SOLO_CON_RED = setOf(ReservationAction.RESCHEDULE, ReservationAction.CREATE, ReservationAction.UPDATE)

        /** El id local de un alta que una versión anterior guardó sin red (todavía no tiene id del SERVIDOR). */
        const val PENDING_NEW = "PENDING_NEW"

        const val CAMBIO_ANTERIOR_POR_SUBIR =
            "Primero tiene que subir un cambio de esta reserva que se guardó sin conexión. Inténtalo otra vez en un momento."

        const val SIN_RED_EDITAR_O_CREAR =
            "Sin conexión: para cambiar o crear una reserva necesitas internet. Llegadas, confirmar y cancelar sí funcionan sin conexión."

        fun mensajeEncolado(action: ReservationAction): String = when (action) {
            ReservationAction.CONFIRM -> "Sin conexión: se confirmará al volver el internet."
            ReservationAction.CHECK_IN -> "Sin conexión: la llegada se registrará al volver el internet."
            ReservationAction.COMPLETE -> "Sin conexión: se marcará como completada al volver el internet."
            ReservationAction.NO_SHOW -> "Sin conexión: se marcará como no presentado al volver el internet."
            ReservationAction.CANCEL -> "Sin conexión: se cancelará al volver el internet."
            ReservationAction.RESCHEDULE -> "Sin conexión: se reagendará al volver el internet."
            ReservationAction.CREATE -> "Sin conexión: la reserva se creará al volver el internet."
            ReservationAction.UPDATE -> "Sin conexión: los cambios se guardarán al volver el internet."
        }
    }
}
