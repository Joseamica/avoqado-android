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
import com.avoqado.pos.printing.data.GuardaDelPrimerByte
import com.avoqado.pos.printing.data.PermisoParaImprimirVencido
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
            it.conLaMasNueva(
                result.reservation.copy(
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
                val aviso = repository.tomarAviso(id)
                _state.update { it.conAviso(aviso) }
            }
        }
    }

    /**
     * Una consulta que salió antes de la última acción y contesta después trae lo de antes: no regresa la ficha (hz:nube0000:na59c6c6).
     * Las dos fechas son ISO en UTC, del mismo SERVIDOR: se comparan como texto.
     */
    private fun ReservationDetailUiState.conLaMasNueva(nueva: Reservation?) =
        if (nueva != null && nueva.updatedAt >= reservation?.updatedAt.orEmpty()) copy(reservation = nueva) else this

    /** Sin uno nuevo se queda el que ya estaba: pudo llegar antes que la consulta que abre la ficha. */
    private fun ReservationDetailUiState.conAviso(a: ReservationRepository.Aviso?) =
        if (a == null) this else conLaMasNueva(a.reserva).copy(error = a.texto, errorSinRed = a.sinRed)

    fun reload() {
        _state.update { it.copy(isLoading = true, error = null, errorSinRed = false) }
        viewModelScope.launch {
            val r = repository.fetchOne(reservationId)
            // Codex A3 #10: el aviso que dejó una hoja que se cerró a media escritura también se lee al ABRIR la ficha.
            val aviso = if (r.isSuccess) repository.tomarAviso(reservationId) else null
            _state.update {
                if (r.isSuccess) {
                    it.conLaMasNueva(r.getOrNull()).conAviso(aviso).copy(isLoading = false)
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
            val aviso = repository.tomarAviso(reservationId)
            _state.update { it.conAviso(aviso) }
            repository.fetchOne(reservationId).onSuccess { nueva -> _state.update { it.conLaMasNueva(nueva) } }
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
        _state.update { it.copy(pendingAction = action, error = null, errorSinRed = false, justCompletedAction = null) }
        // D6 · B (Codex A2 #3): cerrar la hoja a media escritura no corta la respuesta: el aviso pasa a la ficha ([cerrado]).
        // Lo acota el repositorio (un solo intento con su tope), como el cobro en `PaymentFlowViewModel`.
        viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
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
                _state.update { it.copy(pendingAction = null, error = null) }
                return@launch
            }
            val aviso = r.exceptionOrNull() as? ReservationRepository.AvisoNeutro
            // Codex A4 #7: la llegada quedó, pero su cuenta no se abrió: se dice en vez de «¡Cliente registrado!» (sin mandar a
            // cobrar: si la visita la paga un pase, no hay nada que cobrar; A5 #8).
            val sinCuenta = action == ReservationAction.CHECK_IN && r.getOrNull()?.orderError != null
            _state.update { current ->
                when {
                    sinCuenta -> current.conLaMasNueva(r.getOrNull()).copy(pendingAction = null, error = LLEGADA_SIN_CUENTA)
                    r.isSuccess -> current.conLaMasNueva(r.getOrNull()).copy(
                        pendingAction = null,
                        justCompletedAction = action,
                        cuentaCancelada = r.getOrNull()?.cuentaCancelada,
                    )
                    // D6 · B: sin red, «Ya estaba así» (lo dijo el SERVIDOR) o «no sabemos si se guardó» son avisos, no errores: en
                    // gris, y con la reserva como la releyó el SERVIDOR cuando se pudo releer (sólo para verla; no se deduce nada).
                    aviso != null -> current.conLaMasNueva((aviso as? ReservationRepository.AvisoConReserva)?.current).copy(
                        pendingAction = null,
                        errorSinRed = true,
                        error = aviso.message,
                    )
                    r.exceptionOrNull() is SesionSinRenovar -> current.copy(
                        pendingAction = null,
                        errorSinRed = !(r.exceptionOrNull() as SesionSinRenovar).motivo.startsWith("servidor:"),
                        error = ServerErrorText.humanize(r.exceptionOrNull()),
                    )
                    else -> current.copy(
                        pendingAction = null,
                        error = if (action == ReservationAction.UNDO_CHECK_IN && apiError?.status == 403 && "orders:cancel-unpaid" in apiError.message) {
                            DESHACER_PIDE_GERENTE
                        } else {
                            ServerErrorText.humanize(r.exceptionOrNull(), "No se pudo completar la acción. Inténtalo de nuevo.")
                        },
                    )
                }
            }
            if ((r.isFailure || sinCuenta) && cerrado) {
                _state.value.error?.let {
                    val releida = (r.exceptionOrNull() as? ReservationRepository.AvisoConReserva)?.current
                    repository.dejarAviso(reservationId, ReservationRepository.Aviso(it, _state.value.errorSinRed, releida))
                }
            }
            // La comanda de la llegada sale UNA vez, como en producción (hz:ea4f509b:D6, opción A del 8-dic: sin «Reimprimir
            // comanda», que duplicaba la estación que sí salió). Sólo con un `applied` real (o un SERVIDOR viejo sin `outcome`):
            // «Ya estaba así» y la respuesta repetida de una llave que ya imprimió en este aparato (Codex A3 #2) no sacan otra.
            // Sólo si la reserva es de la sucursal abierta (Codex A4 #5) y con la ficha abierta: corre en la vida de la pantalla,
            // como en `develop`, así que salir de ella (o cambiar de sucursal) la corta (Codex A5 #3).
            val marcada = r.getOrNull()
            if (
                action == ReservationAction.CHECK_IN && !cerrado && marcada != null &&
                marcada.outcome != ReservationRepository.REPETIDA && marcada.venueId == secureStorage.venueId
            ) {
                viewModelScope.launch { printCheckInComandas(marcada) }
            }
        }
    }

    /** «Deshacer llegada»: también cancela la cuenta sin cobrar que abrió. [vista]: la que enseñaba la ficha al preguntar. */
    fun undoCheckIn(vista: Reservation) {
        if (_state.value.canUndoCheckIn) {
            val deQuien = "${vista.displayName} (${vista.confirmationCode})" // dos «Sin cita» se llaman igual
            runAction(ReservationAction.UNDO_CHECK_IN, ReservationRepository.ActionPayload.UndoCheckIn(vista.checkedInAt, deQuien))
        }
    }

    /** La que enseña la ficha no es la llegada que se pidió deshacer sin saber si quedó, sino otra más nueva. */
    fun esOtraLlegada(r: Reservation) = repository.esOtraLlegada(r)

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

    fun consumeError() = _state.update { it.copy(error = null, errorSinRed = false) }
    fun consumeJustCompleted() = _state.update { it.copy(justCompletedAction = null) }

    /**
     * PRINT_STATIONS — fire-and-forget side effect of a successful CHECK_IN, mirroring
     * [com.avoqado.pos.payment.presentation.PaymentFlowViewModel.autoPrintAfterPayment].
     *
     * SAFETY: printing must NEVER affect the check-in outcome (already committed by the time
     * this runs). Every failure mode — no venue, no active stations, product cache miss,
     * printer/network exception — is swallowed here and only logged.
     */
    private suspend fun printCheckInComandas(reservation: Reservation) {
        try {
            val venueId = secureStorage.venueId ?: return
            if (venueId != reservation.venueId) return

            printConfigRepository.refresh(venueId)
            // Codex A5 #3: las estaciones de ESTA sucursal. Si a media espera abrieron otra, la memoria ya trae las de la otra;
            // `savedConfig` sólo devuelve la memoria si es de esta sucursal (si no, su copia guardada).
            val cfg = printConfigRepository.savedConfig(venueId)
            if (cfg.stations.none { it.active }) return

            // Warm the product cache so categoryId resolves below; safe no-op if already loaded,
            // and if it fails/stays empty the mapper falls back to the venue default station.
            productsRepository.fetchProducts(venueId)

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
                val productId = reservation.productId ?: return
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
            if (plans.isEmpty()) return
            // Mientras se prepara, o espera su impresora, pueden deshacer esa llegada: ya no hay a quién atender (Codex r3 #2, r4 #3). Se
            // pregunta justo antes del primer byte; si hay un «Deshacer» en camino se espera su respuesta, porque el SERVIDOR puede negarse.
            var empezo = false // la que ya empezó sale completa, en todas sus estaciones
            val guarda = GuardaDelPrimerByte { empezo || _state.value.sigueLa(reservation).also { empezo = it } }
            while (_state.first { it.pendingAction != ReservationAction.UNDO_CHECK_IN }.sigueLa(reservation)) {
                try {
                    withContext(guarda) {
                        comandaPrinter.printComandas(
                            plans = plans,
                            config = cfg,
                            orderNumber = reservation.confirmationCode.takeLast(4).ifBlank { "RES" },
                            orderType = "Reservación",
                        )
                    }
                    return
                } catch (_: PermisoParaImprimirVencido) {
                    // Tocaron «Deshacer» mientras esperaba: no salió nada. Se vuelve a ver cómo quedó.
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ Check-in comanda print failed (check-in already succeeded): ${e.message}")
        }
    }

    private fun ReservationDetailUiState.sigueLa(llegada: Reservation) =
        pendingAction != ReservationAction.UNDO_CHECK_IN && reservation?.checkedInAt == llegada.checkedInAt

    companion object {
        private const val TAG = "ReservationDetailVM"

        /** Sin red al abrir: la cita no se puede leer. Reagendar pide verla con internet (no se escribe sobre una copia vieja). */
        const val TEXTO_SIN_RED_AL_CARGAR = "Sin conexión: no se pudo abrir la cita. Ábrela de nuevo cuando vuelva el internet."
        /** Codex A5 #8: puede ser una visita que paga un pase: no se manda a cobrar sin revisar. */
        const val LLEGADA_SIN_CUENTA = "Se registró la llegada, pero no se abrió su cuenta. Revisa la cita antes de cobrarla."
        /** Nadie puso el PIN: por qué hacía falta, sin el nombre del permiso. */
        const val DESHACER_PIDE_GERENTE =
            "Esta llegada la marcó otra persona y su cuenta sigue sin cobrar: para deshacerla hace falta un gerente."
    }
}

