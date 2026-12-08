package com.avoqado.pos.reservations.presentation.detail

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.model.NoShowCorrection
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Provider

@HiltViewModel
class ReservationDetailViewModel @Inject constructor(
    private val repository: ReservationRepository,
    private val capabilityProvider: Provider<ReservationsCapability>,
    private val secureStorage: SecureStorage,
    private val printConfigRepository: PrintConfigRepository,
    private val comandaPrinter: ComandaPrinter,
    private val productsRepository: ProductsRepository,
    savedStateHandle: SavedStateHandle,
    connectivity: ConnectivityMonitor,
    private val comandasEnCamino: ComandasDeLlegadaEnCamino = ComandasDeLlegadaEnCamino(),
) : ViewModel() {

    private val reservationId: String = checkNotNull(savedStateHandle["reservationId"])

    private val _state = MutableStateFlow(ReservationDetailUiState(capability = capabilityProvider.get()))
    val state: StateFlow<ReservationDetailUiState> = _state.asStateFlow()

    private val _overCapacityConfirmation = MutableStateFlow<String?>(null)
    val overCapacityConfirmation: StateFlow<String?> = _overCapacityConfirmation.asStateFlow()
    private var pendingOverCapacityReschedule: ReservationRepository.ActionPayload.Reschedule? = null

    /** Con red Y con servidor: «Sí llegó» y «Marcar resuelto» son sólo en línea (el botón queda en gris sin ella). */
    val isOnline: StateFlow<Boolean> = combine(connectivity.isConnected, connectivity.isServerReachable) { red, servidor -> red && servidor }
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectivity.isFullyConnected)

    /** D4 · «Sí llegó». Al corregirse, la reserva queda «Llegó» con su pendiente a la vista (la recarga trae el resto). */
    val undo = UndoNoShowFlow(repository, viewModelScope, { secureStorage.venueTimezone }) { result ->
        _state.update {
            it.copy(
                reservation = result.reservation.copy(
                    noShowCorrection = result.reservation.noShowCorrection
                        ?: NoShowCorrection(pending = result.correction.pending, resolvedAt = result.correction.resolvedAt),
                ),
            )
        }
    }

    init {
        reload()
        viewModelScope.launch {
            repository.changes.collect { silentRefresh() }
        }
        // Codex A4 #6: el aviso de una hoja que se cerró a media escritura llega sin volver a pedir la reserva (la API pudo
        // estar colgada; pedirla por el cliente general podría prender «Sin conexión» en la caja).
        viewModelScope.launch {
            repository.avisosDeHojas.collect { id ->
                if (id != reservationId) return@collect
                repository.tomarAviso(id)?.let { a ->
                    _state.update { it.copy(error = a.texto, errorSinRed = a.sinRed, reservation = a.reserva ?: it.reservation) }
                }
            }
        }
        // Codex A4 #1: «Reimprimir comanda» va apagado mientras cualquier comanda de esta reserva va en camino en este aparato.
        viewModelScope.launch {
            comandasEnCamino.enCamino.collect { enCamino -> _state.update { it.copy(reprinting = reservationId in enCamino) } }
        }
    }

    fun reload() {
        _state.update { it.copy(isLoading = true, error = null, errorSinRed = false) }
        viewModelScope.launch {
            val r = repository.fetchOne(reservationId)
            // Codex A3 #10: el aviso que dejó una hoja que se cerró a media escritura también se lee al ABRIR la ficha.
            val aviso = if (r.isSuccess) repository.tomarAviso(reservationId) else null
            _state.update {
                if (r.isSuccess) {
                    it.copy(isLoading = false, reservation = r.getOrNull(), error = aviso?.texto, errorSinRed = aviso?.sinRed == true)
                } else {
                    // na15bdb8: nunca el texto crudo del sistema («Failed to connect to /192.168…», en inglés).
                    val e = r.exceptionOrNull()
                    when {
                        // La sesión no se renovó: su propio texto ya lo explica (Codex r2 #6).
                        e is SesionSinRenovar -> it.copy(
                            isLoading = false,
                            errorSinRed = !e.motivo.startsWith("servidor:"),
                            error = ServerErrorText.humanize(e),
                        )
                        ServerErrorText.isOffline(e) -> it.copy(isLoading = false, errorSinRed = true, error = TEXTO_SIN_RED_AL_CARGAR)
                        else -> it.copy(isLoading = false, error = ServerErrorText.humanize(e, "No se pudo cargar la cita."))
                    }
                }
            }
        }
    }

    private fun silentRefresh() {
        viewModelScope.launch {
            // D6 · B (Codex A2 #3): el aviso que dejó una hoja que se cerró a media escritura.
            repository.tomarAviso(reservationId)?.let { a -> _state.update { it.copy(error = a.texto, errorSinRed = a.sinRed) } }
            val r = repository.fetchOne(reservationId)
            if (r.isSuccess) {
                _state.update { it.copy(reservation = r.getOrNull()) }
            }
        }
    }

    /** La hoja (cancelar, reagendar) se cerró: lo que conteste la escritura en curso lo enseña la ficha. */
    @Volatile private var cerrado = false

    override fun onCleared() {
        cerrado = true
        super.onCleared()
    }

    fun runAction(action: ReservationAction, payload: ReservationRepository.ActionPayload? = null) {
        if (!_state.value.isAllowed(action)) return
        // Global in-flight lock: PENDING allows CONFIRM+CHECK_IN+NO_SHOW+CANCEL
        // simultaneously; without this a 2nd tap fired two concurrent mutations
        // on the same reservation (e.g. confirm + no-show racing).
        if (_state.value.pendingAction != null) return
        val before = _state.value.reservation
        // Codex A4 #1: la comanda de la llegada toma su candado desde que se manda; si ya va una (la reimpresión), no sale otra.
        val tomoLaComanda = action == ReservationAction.CHECK_IN && comandasEnCamino.tomar(reservationId)
        _state.update { it.copy(pendingAction = action, error = null, errorSinRed = false, justCompletedAction = null) }
        // D6 · B (Codex A2 #3): cerrar la hoja a media escritura no corta la respuesta: la comanda sale igual y el aviso pasa a la
        // ficha ([cerrado]). Lo acota el repositorio (un solo intento con su tope), como el cobro en `PaymentFlowViewModel`.
        viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
            try {
                val r = repository.runAction(reservationId, action, payload)
                val apiError = r.exceptionOrNull() as? ReservationApiException
                if (
                    action == ReservationAction.RESCHEDULE &&
                    payload is ReservationRepository.ActionPayload.Reschedule &&
                    apiError?.code == "OVER_CAPACITY_CONFIRMATION_REQUIRED"
                ) {
                    val pregunta = buildString {
                        append(apiError.message)
                        apiError.preview?.let { append("\nOcupación: $it.") }
                    }
                    if (cerrado) {
                        repository.dejarAviso(reservationId, ReservationRepository.Aviso(pregunta, sinRed = false))
                    } else {
                        pendingOverCapacityReschedule = payload
                        _overCapacityConfirmation.value = pregunta
                    }
                    _state.update { it.copy(reservation = before, pendingAction = null, error = null) }
                    return@launch
                }
                val aviso = r.exceptionOrNull() as? ReservationRepository.AvisoNeutro
                // Codex A4 #7: la llegada quedó, pero su cuenta no se abrió: se dice en vez de «¡Cliente registrado!» (sin mandar a
                // cobrar: si la visita la paga un pase, no hay nada que cobrar; A5 #8).
                val sinCuenta = action == ReservationAction.CHECK_IN && r.getOrNull()?.orderError != null
                _state.update { current ->
                    when {
                        sinCuenta -> current.copy(reservation = r.getOrNull(), pendingAction = null, error = LLEGADA_SIN_CUENTA)
                        r.isSuccess -> {
                            val updated = r.getOrNull() ?: before
                            current.copy(reservation = updated, pendingAction = null, justCompletedAction = action)
                        }
                        // D6 · B: sin red, «Ya estaba así» (lo dijo el SERVIDOR) o «no sabemos si se guardó» son avisos, no errores: en
                        // gris, y con la reserva como la releyó el SERVIDOR cuando se pudo releer (sólo para verla; no se deduce nada).
                        aviso != null -> current.copy(
                            reservation = (aviso as? ReservationRepository.AvisoConReserva)?.current ?: before,
                            pendingAction = null,
                            errorSinRed = true,
                            error = aviso.message,
                        )
                        r.exceptionOrNull() is SesionSinRenovar -> current.copy(
                            reservation = before,
                            pendingAction = null,
                            errorSinRed = !(r.exceptionOrNull() as SesionSinRenovar).motivo.startsWith("servidor:"),
                            error = ServerErrorText.humanize(r.exceptionOrNull()),
                        )
                        else -> current.copy(
                            reservation = before,
                            pendingAction = null,
                            error = ServerErrorText.humanize(r.exceptionOrNull(), "No se pudo completar la acción. Inténtalo de nuevo."),
                        )
                    }
                }
                if ((r.isFailure || sinCuenta) && cerrado) {
                    _state.value.error?.let {
                        val releida = (r.exceptionOrNull() as? ReservationRepository.AvisoConReserva)?.current
                        repository.dejarAviso(reservationId, ReservationRepository.Aviso(it, _state.value.errorSinRed, releida))
                    }
                }
                // Sólo con un `applied` real (o un SERVIDOR viejo sin `outcome`): «Ya estaba así» y la respuesta repetida de una llave
                // que ya imprimió en este aparato (Codex A3 #2) no sacan otra comanda. Si no salió, está «Reimprimir comanda».
                // Codex A4 #5: y sólo si la reserva es de la sucursal abierta; si cambiaron de sucursal mientras tanto, la comanda
                // saldría en las impresoras de la otra: queda para «Reimprimir comanda».
                val marcada = r.getOrNull()
                if (
                    tomoLaComanda && marcada != null && marcada.outcome != ReservationRepository.REPETIDA &&
                    marcada.venueId == secureStorage.venueId
                ) {
                    printCheckInComandas(marcada)
                }
            } finally {
                if (tomoLaComanda) comandasEnCamino.soltar(reservationId)
            }
        }
    }

    fun undoNoShow() {
        val r = _state.value.reservation ?: return
        if (!_state.value.canUndoNoShow) return
        undo.start(r.id, UndoNoShowTexts.title(r, secureStorage.venueTimezone))
    }

    /** «Marcar resuelto» del pendiente: mismo permiso que «Sí llegó», sólo en línea, un solo POST. */
    fun resolvePending() {
        val s = _state.value
        if (s.resolvingPending || !s.capability.canUpdate || s.reservation?.noShowCorrection?.isOpen != true) return
        _state.update { it.copy(resolvingPending = true, error = null, resolveNotice = null) }
        viewModelScope.launch {
            val r = repository.resolveNoShowCorrection(reservationId)
            _state.update { cur ->
                r.fold(
                    onSuccess = { at ->
                        cur.copy(
                            resolvingPending = false,
                            notice = UndoNoShowTexts.RESOLVED,
                            reservation = cur.reservation?.let { res ->
                                res.copy(noShowCorrection = res.noShowCorrection?.copy(resolvedAt = at ?: java.time.Instant.now().toString()))
                            },
                        )
                    },
                    onFailure = { e -> cur.copy(resolvingPending = false, resolveNotice = UndoNoShowFlow.resolveFailure(e)) },
                )
            }
        }
    }

    fun consumeNotice() = _state.update { it.copy(notice = null) }
    fun consumeResolveNotice() = _state.update { it.copy(resolveNotice = null) }

    fun confirmOverCapacityReschedule() {
        val payload = pendingOverCapacityReschedule ?: return
        pendingOverCapacityReschedule = null
        _overCapacityConfirmation.value = null
        runAction(ReservationAction.RESCHEDULE, payload.copy(allowOverCapacity = true))
    }

    fun dismissOverCapacityReschedule() {
        pendingOverCapacityReschedule = null
        _overCapacityConfirmation.value = null
    }

    /**
     * «Reimprimir comanda» de una reserva que ya llegó: la salida manual de una comanda que no salió (respuesta perdida,
     * impresora apagada). Sale marcada «REIMPRESIÓN», como la de Mesas, para que la cocina no la tome por otra.
     */
    fun reimprimirComanda() {
        val s = _state.value
        val reserva = s.reservation ?: return
        if (!s.canReprint || !comandasEnCamino.tomar(reservationId)) return
        _state.update { it.copy(reprinting = true, notice = null, error = null, errorSinRed = false) }
        viewModelScope.launch {
            val salio = try {
                printCheckInComandas(reserva, reimpresion = true)
            } finally {
                comandasEnCamino.soltar(reservationId)
            }
            _state.update {
                when (salio) {
                    true -> it.copy(reprinting = false, notice = COMANDA_REIMPRESA)
                    false -> it.copy(reprinting = false, error = COMANDA_NO_SALIO)
                    null -> it.copy(reprinting = false, error = SIN_COMANDA)
                }
            }
        }
    }

    fun consumeError() = _state.update { it.copy(error = null, errorSinRed = false) }
    fun consumeJustCompleted() = _state.update { it.copy(justCompletedAction = null) }

    /**
     * PRINT_STATIONS — fire-and-forget side effect of a successful CHECK_IN, mirroring
     * [com.avoqado.pos.payment.presentation.PaymentFlowViewModel.autoPrintAfterPayment].
     *
     * SAFETY: printing must NEVER affect the check-in outcome (already committed by the time
     * this runs). Every failure mode — no venue, no active stations, product cache miss,
     * printer/network exception — is swallowed here and only logged.
     *
     * @return true si salió completa, false si falló, null si no hay comanda que imprimir (sin estaciones, sin servicio).
     */
    private suspend fun printCheckInComandas(reservation: Reservation, reimpresion: Boolean = false): Boolean? {
        try {
            val venueId = secureStorage.venueId ?: return null

            // Codex A4 #6: la reimpresión usa la configuración y el catálogo que ya tiene el aparato, sin pedirlos a la red (con
            // la API colgada esperaba sin tope y podía prender «Sin conexión» en la caja).
            val cfg = if (reimpresion) {
                printConfigRepository.savedConfig(venueId)
            } else {
                printConfigRepository.refresh(venueId)
                printConfigRepository.getCurrentConfig()
            }
            if (cfg.stations.none { it.active }) return null

            // Warm the product cache so categoryId resolves below; safe no-op if already loaded,
            // and if it fails/stays empty the mapper falls back to the venue default station.
            if (!reimpresion) productsRepository.fetchProducts(venueId)

            val services = reservation.services
            val items = if (!services.isNullOrEmpty()) {
                services.map { service ->
                    RoutableItem(
                        orderItemId = service.id,
                        productId = service.id,
                        categoryId = productsRepository.getProduct(service.id)?.categoryId,
                        productName = service.name,
                        quantity = 1,
                    )
                }
            } else {
                val productId = reservation.productId ?: return null
                listOf(
                    RoutableItem(
                        orderItemId = productId,
                        productId = productId,
                        categoryId = productsRepository.getProduct(productId)?.categoryId,
                        productName = reservation.product?.name ?: reservation.displayServiceName ?: "Servicio",
                        quantity = 1,
                    ),
                )
            }

            // «No lleva comanda»: el check-in es una venta del POS.
            val plans = PrintRoutingMapper.rutear(items, cfg, omitirSinComanda = true).plans
            if (plans.isEmpty()) return null
            val imprimir: suspend () -> ComandaPrinter.Result = {
                comandaPrinter.printComandas(
                    plans = plans,
                    config = cfg,
                    orderNumber = reservation.confirmationCode.takeLast(4).ifBlank { "RES" },
                    orderType = if (reimpresion) "Reservación · REIMPRESIÓN" else "Reservación",
                )
            }
            // Codex A4 #6: la reimpresión con su tope (la automática ya corre suelta, sin nadie esperando).
            val r = if (reimpresion) {
                kotlinx.coroutines.withTimeoutOrNull(TOPE_DE_REIMPRESION_MS) { imprimir() } ?: return false
            } else {
                imprimir()
            }
            return !r.nothingPrinted && r.stationsSinComanda.isEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ Check-in comanda print failed (check-in already succeeded): ${e.message}")
            return false
        }
    }

    companion object {
        private const val TAG = "ReservationDetailVM"

        /** Sin red al abrir: la cita no se puede leer. Reagendar pide verla con internet (no se escribe sobre una copia vieja). */
        const val TEXTO_SIN_RED_AL_CARGAR = "Sin conexión: no se pudo abrir la cita. Ábrela de nuevo cuando vuelva el internet."
        const val COMANDA_REIMPRESA = "Comanda enviada a la impresora."
        const val COMANDA_NO_SALIO = "No salió la comanda: revisa la impresora."
        const val SIN_COMANDA = "Esta cita no lleva comanda: no hay estación de comandas para su servicio."
        /** Codex A5 #8: puede ser una visita que paga un pase: no se manda a cobrar sin revisar. */
        const val LLEGADA_SIN_CUENTA = "Se registró la llegada, pero no se abrió su cuenta. Revisa la cita antes de cobrarla."

        /** Codex A4 #6: lo más que espera «Reimprimir comanda» (cada impresora ya corta sola a los ~10 s). */
        const val TOPE_DE_REIMPRESION_MS = 30_000L
    }
}

/**
 * Codex A4 #1: la comanda de llegada de cada reserva que va en camino en este aparato, la original o la reimpresión. Mientras
 * una va, «Reimprimir comanda» está apagado en todas las fichas de esa reserva: un solo papel a la vez.
 */
@javax.inject.Singleton
class ComandasDeLlegadaEnCamino @Inject constructor() {
    private val _enCamino = MutableStateFlow<Set<String>>(emptySet())
    val enCamino: StateFlow<Set<String>> = _enCamino.asStateFlow()

    /** false si ya va una de esa reserva. */
    fun tomar(reservationId: String): Boolean {
        var tomo = false
        _enCamino.update { if (reservationId in it) it.also { tomo = false } else (it + reservationId).also { tomo = true } }
        return tomo
    }

    fun soltar(reservationId: String) = _enCamino.update { it - reservationId }
}
