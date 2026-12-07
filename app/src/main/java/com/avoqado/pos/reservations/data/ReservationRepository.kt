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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
     * D6 · B (dirección de la coordinadora, 7-dic; dentro de la «A» del founder: sólo con internet, como Square). Sin red no se
     * manda ni se guarda nada ([OfflineRequiredException]). Cada toque lleva su llave, creada ANTES de mandar: con una respuesta
     * dudosa se reenvía con la MISMA llave y el mismo cuerpo durante ≈20 s ([PLAZO_DE_REENVIO_MS]) y el SERVIDOR lo aplica una sola
     * vez. Si sigue sin respuesta, [UnknownOutcomeException] con la reserva releída, sin deducir nada de ella; volver a tocarlo
     * lleva la misma llave. «Ya estaba así» ([AlreadyDoneException]) sólo cuando el SERVIDOR lo dice (`outcome = already`).
     */
    suspend fun runAction(
        reservationId: String,
        action: ReservationAction,
        payload: ActionPayload? = null,
    ): Result<Reservation?> {
        if (!connectivity.isOnline()) return Result.failure(OfflineRequiredException(mensajeSinRed(action)))
        val toque = Toque(reservationId, action, payload)
        return conLlave(toque, action, reservationId, SIN_SABER_SI_SE_GUARDO, llaveDe(toque)) { llave ->
            when (action) {
                ReservationAction.CONFIRM -> api.confirm(reservationId, llave).map { it as Reservation? }
                ReservationAction.CHECK_IN -> api.checkIn(reservationId, llave).map { it as Reservation? }
                ReservationAction.COMPLETE -> api.complete(reservationId, llave).map { it as Reservation? }
                ReservationAction.NO_SHOW -> api.noShow(reservationId, llave).map { it as Reservation? }
                ReservationAction.CANCEL -> api.cancel(
                    reservationId,
                    (payload as? ActionPayload.Cancel)?.toRequest() ?: CancelReservationRequest(),
                    llave,
                ).map { null }
                ReservationAction.RESCHEDULE -> api.reschedule(
                    reservationId,
                    (payload as ActionPayload.Reschedule).toRequest(),
                    llave,
                ).map { it as Reservation? }
                ReservationAction.CREATE -> error("CREATE is not a runAction transition; call createReservation()")
                ReservationAction.UPDATE -> error("UPDATE is not a runAction transition; call updateReservation()")
            }
        }
    }

    /** Lo que identifica un toque: la misma reserva, la misma acción y los mismos datos. Otro motivo = otro toque. */
    private data class Toque(val reservationId: String, val action: ReservationAction, val payload: ActionPayload?)

    /** Las llaves de los toques que quedaron sin saber, para que el siguiente toque igual sea el mismo para el SERVIDOR. */
    private val llaves = java.util.concurrent.ConcurrentHashMap<Toque, Pair<String, Long>>()

    /** Reloj monotónico de los reenvíos y las llaves (las pruebas ponen el suyo). */
    internal var reloj: () -> Long = { System.nanoTime() / 1_000_000 }

    // ponytail: una llave guardada vence a los 10 min. Así un toque horas después (la reserva ya cambió por otro lado) no recibe
    // la respuesta repetida de entonces; dentro de ese rato, el SERVIDOR responde lo mismo para la misma llave.
    private fun llaveDe(toque: Toque): String {
        val ahora = reloj()
        llaves[toque]?.let { (llave, desde) -> if (ahora - desde < VIGENCIA_DE_LLAVE_MS) return llave }
        return java.util.UUID.randomUUID().toString().also { llaves[toque] = it to ahora }
    }

    /**
     * Manda con [llave] y, si la respuesta es dudosa, reenvía con la misma llave hasta [PLAZO_DE_REENVIO_MS]. Corre aunque la
     * pantalla se cierre (`NonCancellable`): así el cambio termina de mandarse con su llave y no queda a medias.
     * [toque] null = la llave es del formulario (crear y editar): la guarda quien la llama.
     */
    private suspend fun conLlave(
        toque: Toque?,
        action: ReservationAction,
        reservationId: String?,
        sinSaber: String,
        llave: String,
        intento: suspend (String) -> Result<Reservation?>,
    ): Result<Reservation?> = withContext(NonCancellable) {
        val inicio = reloj()
        var pudoLlegar = false
        var vez = 0
        while (true) {
            val r = intento(llave)
            val e = r.exceptionOrNull()
            if (e == null) {
                toque?.let { llaves.remove(it) }
                _changes.tryEmit(Unit)
                val reserva = r.getOrNull()
                return@withContext if (reserva != null && reserva.outcome == "already") Result.failure(AlreadyDoneException(reserva)) else r
            }
            // Seguro no salió (no conectó, sin sesión): sólo es dudosa si un intento anterior pudo llegar. Va antes que
            // [esDudosa] porque una ConnectException también es IOException.
            val noSalio = nuncaSalio(e) || e is com.avoqado.pos.core.data.network.SesionSinRenovar
            val dudosa = if (noSalio) pudoLlegar else esDudosa(e)
            if (!dudosa) {
                return@withContext when {
                    nuncaSalio(e) -> Result.failure(OfflineRequiredException(mensajeSinRed(action)))
                    e is com.avoqado.pos.core.data.network.SesionSinRenovar -> r // no salió: la pantalla ya tiene su texto
                    else -> {
                        // Una respuesta del SERVIDOR (un «no»): esta llave ya dio su resultado; el siguiente toque es otro.
                        toque?.let { llaves.remove(it) }
                        if (e is ReservationApiException) _changes.tryEmit(Unit)
                        if ((e as? ReservationApiException)?.code == "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY") {
                            Result.failure(LlaveYaUsadaException())
                        } else {
                            r
                        }
                    }
                }
            }
            pudoLlegar = true
            vez++
            val espera = minOf(vez, 5) * 1_000L
            if (reloj() - inicio + espera >= PLAZO_DE_REENVIO_MS) break
            delay(espera)
        }
        // Sigue sin respuesta: se dice que no sabemos. La reserva releída es sólo para enseñarla; no se deduce nada de ella.
        val actual = reservationId?.let { id -> withTimeoutOrNull(PLAZO_DE_RELECTURA_MS) { api.releer(id) }?.getOrNull() }
        _changes.tryEmit(Unit)
        Result.failure(UnknownOutcomeException(sinSaber, actual))
    }

    /** El aviso de una hoja que se cerró a media escritura: lo enseña la ficha de la reserva (Codex A2 #3). */
    data class Aviso(val texto: String, val sinRed: Boolean)

    private val avisos = java.util.concurrent.ConcurrentHashMap<String, Pair<Aviso, Long>>()

    fun dejarAviso(reservationId: String, aviso: Aviso) {
        avisos[reservationId] = aviso to reloj()
        _changes.tryEmit(Unit)
    }

    /** Una sola vez; si nadie volvió a la ficha en un minuto, ya no se enseña. */
    fun tomarAviso(reservationId: String): Aviso? =
        avisos.remove(reservationId)?.takeIf { (_, desde) -> reloj() - desde < 60_000 }?.first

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
                    )
                }.getOrNull()
            }
        }

    suspend fun reservationSettings(): Result<ReservationSettingsContract> = api.settings()

    suspend fun productStaff(productId: String): Result<ProductStaffContract> = api.productStaff(productId)

    /**
     * D6 · B: crear y editar también sólo con internet. [llave] es del formulario (la guarda su pantalla): un segundo «Crear» o
     * «Guardar» del mismo formulario es el mismo para el SERVIDOR, y no hace otra cita.
     */
    suspend fun createReservation(request: CreateReservationRequest, llave: String): Result<Reservation?> {
        if (!connectivity.isOnline()) return Result.failure(OfflineRequiredException(mensajeSinRed(ReservationAction.CREATE)))
        return conLlave(null, ReservationAction.CREATE, null, SIN_SABER_SI_SE_CREO, llave) { api.create(request, it).map { r -> r as Reservation? } }
    }

    suspend fun updateReservation(id: String, request: UpdateReservationRequest, llave: String): Result<Reservation?> {
        if (!connectivity.isOnline()) return Result.failure(OfflineRequiredException(mensajeSinRed(ReservationAction.UPDATE)))
        return conLlave(null, ReservationAction.UPDATE, id, SIN_SABER_SI_SE_GUARDO, llave) { api.update(id, request, it).map { r -> r as Reservation? } }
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

    /** Un aviso que trae la reserva: [current] es como está ahora en el SERVIDOR (null si no se pudo leer). */
    open class AvisoConReserva(message: String, val current: Reservation?) : AvisoNeutro(message)

    /** El SERVIDOR dijo que ya estaba así (`outcome = already`): no se cambió nada y no se repiten efectos (la comanda). */
    class AlreadyDoneException(current: Reservation) : AvisoConReserva(YA_ESTABA, current)

    /** Sigue sin respuesta tras reenviar: no sabemos si quedó. [current] es la relectura, sin deducir nada de ella. */
    class UnknownOutcomeException(message: String, current: Reservation? = null) : AvisoConReserva(message, current)

    /** La llave del formulario ya se había mandado con otros datos: el siguiente intento lleva otra. */
    class LlaveYaUsadaException : AvisoNeutro(YA_SE_MANDO_CON_OTROS_DATOS)

    companion object {
        /** Las filas viejas: con menos intentos que éstos nunca tuvieron respuesta final; con éstos, el SERVIDOR las rechazó. */
        const val MAX_ATTEMPTS = 5

        /** Cuánto se reenvía una respuesta dudosa con la misma llave (cada intento tiene además su plazo de 10 s). */
        const val PLAZO_DE_REENVIO_MS = 20_000L
        const val PLAZO_DE_RELECTURA_MS = 5_000L
        private const val VIGENCIA_DE_LLAVE_MS = 10 * 60_000L

        const val YA_ESTABA = "Ya estaba así: no se cambió nada."
        const val SIN_SABER_SI_SE_GUARDO =
            "Sin conexión: no sabemos si se guardó. Si hace falta, vuelve a tocarlo cuando regrese el internet: no se repite."
        const val SIN_SABER_SI_SE_CREO =
            "Sin conexión: no sabemos si se creó. Toca «Crear» otra vez cuando regrese el internet: no se duplica."
        const val YA_SE_MANDO_CON_OTROS_DATOS = "Ya se había mandado con otros datos: revisa la agenda antes de crearla otra vez."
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
            // 409 IDEMPOTENCY_IN_FLIGHT: la primera con esta llave sigue en el SERVIDOR; se espera su respuesta repetida.
            is ReservationApiException -> e.status == 408 || e.status >= 500 || e.code == "IDEMPOTENCY_IN_FLIGHT"
            else -> false
        }
    }
}
