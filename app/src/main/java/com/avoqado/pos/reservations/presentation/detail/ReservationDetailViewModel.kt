package com.avoqado.pos.reservations.presentation.detail

import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.presentation.checkout.montoDelAnticipo
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ToqueEnLaCaja
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.NoShowCorrection
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.domain.cosaQueSeReserva
import com.avoqado.pos.reservations.domain.reservaMesas
import com.avoqado.pos.reservations.presentation.components.displayLabel
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    private val modo: PosModeManager,
    private val caja: CashDrawerRepository,
    private val equipo: StaffRepository,
) : ViewModel() {

    /** ¿Este aparato tiene la pestaña «Mesas»? */
    val conMesas: Boolean get() = modo.currentMode.value == PosMode.RESTAURANT

    val cosa: String get() = cosaQueSeReserva(secureStorage.venueType)

    private val reservationId: String = checkNotNull(savedStateHandle["reservationId"])

    /** hz:0e9fdf20:D4 · la hoja de cancelar: la hora que enseñaba la ficha al abrirla. Null en la ficha. */
    private val horaDeLaFicha: String? = savedStateHandle["startsAt"]

    private val _state = MutableStateFlow(
        ReservationDetailUiState(capability = capabilityProvider.get(), abrePedirAnticipo = repository.tocaPedirAnticipo(reservationId)),
    )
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

    /** La lectura que abre la pantalla. Va antes de `init`, que ya la usa. */
    private var lectura: Job? = null

    init {
        reload()
        viewModelScope.launch {
            repository.changes.collect { silentRefresh() }
        }
        viewModelScope.launch { repository.enLaCaja.todos.collect { conSuToque() } }
        // hz:4088e050:D6: la hoja ya enseña la hora de hoy; la ficha de atrás también, aunque no se pueda volver a pedir.
        viewModelScope.launch {
            repository.yaLaMovieron.collect { (id, e) -> if (id == reservationId) _state.update { it.conLaMasNueva(e.comoEsta(it.reservation)) } }
        }
        // Codex A4 #6: el aviso de una hoja que se cerró a media escritura no espera ninguna lectura (la API pudo estar colgada). Luego se
        // repasa, con el cliente de reservas para no prender «Sin conexión» en la caja: su cuenta pudo cobrarse sin mover la fecha.
        viewModelScope.launch {
            repository.avisosDeHojas.collect { id ->
                if (id != reservationId || cerrado) return@collect // el que dejó esta misma hoja es para la ficha
                val aviso = repository.tomarAviso(id)
                _state.update { it.conAviso(aviso) }
                launch { repasar() }
            }
        }
    }

    /**
     * Una consulta que salió antes de la última acción y contesta después trae lo de antes: no regresa la ficha (hz:nube0000:na59c6c6).
     * Las dos fechas son ISO en UTC, del mismo SERVIDOR: se comparan como texto.
     */
    private fun ReservationDetailUiState.conLaMasNueva(nueva: Reservation?) =
        if (nueva != null && nueva.updatedAt >= reservation?.updatedAt.orEmpty()) {
            copy(reservation = nueva, cambioDeHora = cambioDeHora || nueva.startsAt != (reservation?.startsAt ?: horaDeLaFicha ?: nueva.startsAt))
        } else {
            this
        }

    /**
     * Sin uno nuevo se queda el que ya estaba: pudo llegar antes que la consulta que abre la ficha. Su copia sólo entra si es posterior: con la
     * misma fecha manda lo que se acaba de leer, porque cobrar su cuenta en otra caja no mueve la fecha de la reserva.
     */
    private fun ReservationDetailUiState.conAviso(a: ReservationRepository.Aviso?) =
        if (a == null) this
        else conLaMasNueva(a.reserva?.takeIf { it.updatedAt > reservation?.updatedAt.orEmpty() }).copy(error = a.texto, errorSinRed = a.sinRed)

    fun reload() {
        _state.update { it.copy(isLoading = true, error = null, errorSinRed = false) }
        lectura = viewModelScope.launch {
            val r = repository.fetchOne(reservationId)
            ensureActive() // la hoja de cancelar puso la suya en su lugar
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
                        else -> it.copy(isLoading = false, error = ServerErrorText.humanize(e, "No se pudo cargar la $cosa."))
                    }
                }
            }
        }
    }

    /**
     * hz:0e9fdf20:D4: la hoja de cancelar no confirma nada sin decir qué pasa con lo que ya pagó. Por eso lee la reserva con el plazo corto
     * (5 s) y no espera la lectura general (30 s). Si no se pudo, la reserva se queda en null y la hoja deja reintentar.
     */
    fun leerParaCancelar() {
        if (_state.value.reservation != null) return
        lectura?.cancel()
        _state.update { it.copy(isLoading = true, error = null, errorSinRed = false) }
        lectura = viewModelScope.launch {
            val r = repository.releer(reservationId)
            ensureActive()
            _state.update { it.conLaMasNueva(r.getOrNull()).copy(isLoading = false) }
        }
    }

    /**
     * hz:0e9fdf20:D4: con su pago pendiente (o vencida su liga) el cliente pudo pagar y otra caja abrir su cuenta sin descontarlo, y esta ficha
     * no saberlo. Se relee al tocar «Cobrar»: false si ya no toca cobrar [cuenta], o si no se pudo leer (y lo dice).
     */
    suspend fun sePuedeCobrar(cuenta: CuentaSinCobrar): Boolean {
        val puedeEntrar = _state.value.reservation?.depositStatus.let { it == DepositStatus.PENDING || it == DepositStatus.EXPIRED }
        if (!puedeEntrar) return true
        val leida = repository.releer(reservationId)
        currentCoroutineContext().ensureActive() // salió de la ficha: ese toque se olvida, sin aviso
        val e = leida.exceptionOrNull()
        _state.update {
            if (e == null) it.conLaMasNueva(leida.getOrNull())
            else it.copy(
                error = ServerErrorText.humanize(e, "No se pudo cargar la $cosa.", TextosDeTarjetas.COBRAR_CUENTA_SIN_RED),
                errorSinRed = ServerErrorText.isOffline(e),
            )
        }
        return e == null && _state.value.let { it.pendingAction == null && it.cuentaSinCobrar?.id == cuenta.id }
    }

    /** Se cerró el cobro de su cuenta. */
    fun salioDelCobro(pagada: Boolean) {
        if (pagada) _state.update { it.copy(cobradaAqui = it.cuentaSinCobrar) }
        refrescar()
    }

    /** La ficha vuelve a verse (su cuenta pudo cobrarse en otra pantalla): trae cómo quedó, sin quitar lo que se ve. */
    fun refrescar() {
        if (!_state.value.isLoading && _state.value.pendingAction == null) silentRefresh()
    }

    /**
     * Mientras la ficha está abierta y falta algo del anticipo: repasa cada 30 s, y en cuanto vuelve el internet. En ANDROID se detiene
     * con la app en segundo plano; en WINDOWS sigue aunque la ventana esté minimizada. Nadie lo pidió: un repaso que falla no dice nada, y
     * nunca toca la ficha con una respuesta en camino.
     */
    suspend fun mantenerAlDia() {
        var habiaRed = true
        combine(isOnline, state) { red, s -> red to s.esperaDelAnticipo }.distinctUntilChanged().collectLatest { (red, espera) ->
            val volvio = red && !habiaRed
            habiaRed = red
            if (!red || !espera) return@collectLatest
            if (volvio) repasar()
            while (true) {
                delay(30_000)
                repasar()
            }
        }
    }

    private suspend fun repasar() {
        if (_state.value.pendingAction != null) return
        repository.releer(reservationId).onSuccess { nueva ->
            _state.update { if (it.pendingAction != null) it else it.conLaMasNueva(nueva).copy(sinRespuesta = false) }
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

    private var sinLeerLaNueva = false
    private val noPudimosLeerLaNueva get() = "La $cosa cambió de hora, pero no pudimos leer la nueva. Ciérrala y vuelve a abrirla."

    /** hz:0e9fdf20:D4: la hoja de cancelar se cierra porque la cita cambió de hora. Lo dice la ficha, donde se ve la nueva. */
    fun avisarQueCambioDeHora() {
        val r = _state.value.reservation ?: return
        cerrado = true
        if (sinLeerLaNueva) {
            repository.dejarAviso(reservationId, ReservationRepository.Aviso(noPudimosLeerLaNueva, sinRed = true))
            return
        }
        val que = if (depositoAlCancelar(r.depositDecision, null).falta) "decir qué hacemos con su dinero" else "cancelarla"
        repository.dejarAviso(reservationId, ReservationRepository.Aviso("La $cosa cambió de hora. Revísala antes de $que.", sinRed = true, r))
    }

    fun runAction(action: ReservationAction, payload: ReservationRepository.ActionPayload? = null) {
        if (_state.value.isAllowed(action)) ejecutar(action, payload)
    }

    /** hz:0e9fdf20:D1 · «¿Qué pasó en la caja?». Va por el mismo camino, y con el mismo candado, que los botones de la barra. */
    fun contestarAnticipo(cual: RespuestaDelAnticipo, deposit: DestinoDelDeposito? = null, expectedStartsAt: String? = null) {
        if (cual !in _state.value.respuestasDelAnticipo) return
        val payload = if (cual == RespuestaDelAnticipo.NO_VINO) {
            ReservationRepository.ActionPayload.NoSePresento(deposit?.name, contestaElAnticipo = true, expectedStartsAt)
        } else {
            ReservationRepository.ActionPayload.ContestaElAnticipo
        }
        ejecutar(cual.accion, payload, cual)
    }

    /** hz:0e9fdf20:D4 · «Guardar respuesta» de «¿Qué hacemos con sus $300.00?», en una cancelada o que no se presentó. */
    fun decidirDeposito(cual: DestinoDelDeposito) {
        val s = _state.value
        val r = s.reservation ?: return
        if (!puedeDecidir(r, s.capability) || cual !in destinosPosibles(r, s.capability)) return
        when (cual) {
            DestinoDelDeposito.REFUND -> ejecutar(
                ReservationAction.DEPOSIT_REFUND,
                ReservationRepository.ActionPayload.DevolverAQuienNoVino.takeIf { r.status == ReservationStatus.NO_SHOW },
            )
            DestinoDelDeposito.KEEP -> ejecutar(ReservationAction.DEPOSIT_KEEP, null)
            DestinoDelDeposito.SETTLED -> ejecutar(ReservationAction.DEPOSIT_SETTLED, null)
        }
    }

    /**
     * hz:0e9fdf20:D23: la sección «Anticipo» con su botón. En un restaurante o un bar, una reserva sin servicio es una mesa: no abre cuenta de
     * dónde descontarlo, y no se ofrece (como en el panel).
     */
    fun ofreceAnticipo(s: ReservationDetailUiState): Boolean = s.ofrecePedirAnticipo && s.reservation?.let {
        !reservaMesas(secureStorage.venueType) || it.productId != null || !it.services.isNullOrEmpty() || !it.noEsDeClase
    } == true

    /** hz:0e9fdf20:D24: al abrir una de sus ventanas se relee la cita y se ve si hay caja abierta donde entre o de donde salga el efectivo. */
    fun alAbrirSuVentana() {
        refrescar()
        // Al SERVIDOR sólo si aquí puede entrar o salir efectivo: quien nada más manda la liga puede no tener permiso de ver la caja.
        val hayEfectivo = _state.value.run { dejandoloAqui != null || reservation?.depositPaidWith == EFECTIVO }
        viewModelScope.launch { caja.cajaParaElServidor(preguntando = hayEfectivo).let { leida -> _state.update { it.copy(caja = leida) } } }
    }

    /** Lo que esta caja tiene sin terminar de esta cita, aunque se haya tocado en otra ficha que ya se cerró. */
    private fun conSuToque() = _state.update { it.copy(enLaCaja = repository.enLaCaja.de(reservationId)) }

    /** No hace nada si es en efectivo y no hay caja abierta, o si de uno anterior no se sabe cómo quedó. */
    private fun mover(accion: ReservationAction, paidWith: String, monto: String?, amount: String? = null, pedidoEl: String? = null, contesta: Boolean = false) {
        val r = _state.value.reservation ?: return
        val abierta = (_state.value.caja as? CashDrawerRepository.CajaParaElServidor.Abierta)?.id.takeIf { paidWith == EFECTIVO }
        if (repository.enLaCaja.de(reservationId) != null || (paidWith == EFECTIVO && abierta == null)) return
        val toque = ToqueEnLaCaja(
            r.venueId, r.id, accion, llave = java.util.UUID.randomUUID().toString(), paidWith, abierta,
            deQuien = "${r.displayName} (${r.confirmationCode})", cuanto = montoDelAnticipo(monto).orEmpty(),
        )
        ejecutar(accion, ReservationRepository.ActionPayload.EnLaCaja(toque, amount, pedidoEl, contesta))
    }

    /** hz:0e9fdf20:D24. [pedidoEl]: el anticipo que estaba pintado al tocar, o null. */
    fun recibirAnticipo(amount: String, paidWith: String, pedidoEl: String?) {
        if (_state.value.dejandoloAqui != null) mover(ReservationAction.DEPOSIT_RECEIVE, paidWith, amount, amount, pedidoEl)
    }

    /** [contesta]: «Le cobramos todo». */
    fun devolverEnLaCaja(contesta: Boolean) {
        val r = _state.value.reservation ?: return
        val como = r.depositAtRegister?.takeIf { it.canPayBack }?.paidWith ?: return
        mover(ReservationAction.DEPOSIT_PAY_BACK, como, r.depositAmount, contesta = contesta)
    }

    /** Pregunta cómo quedó; no lo repite. Mientras va en camino no: su respuesta todavía puede llegar (Codex código r2 #1). */
    fun revisarSiSeRegistro() {
        _state.value.enLaCaja?.takeIf { it.enDuda }?.let { ejecutar(it.accion, ReservationRepository.ActionPayload.ComoQuedoEnLaCaja(it)) }
    }

    /** Con la ficha en pantalla, su duda no sale también en una ventana. */
    fun seVe(aLaVista: Boolean) = if (aLaVista) repository.enLaCaja.seVe(reservationId) else repository.enLaCaja.yaNoSeVe(reservationId)

    fun entregarlo() {
        _state.value.enLaCaja?.let { repository.enLaCaja.abrirVentana(it.llave) }
    }

    /** [amount]: lo que ya revisó [importeDelAnticipo]. */
    fun pedirAnticipo(amount: String, porWhatsApp: Boolean) {
        val s = _state.value
        if (ofreceAnticipo(s) && s.porLaLiga != null && s.reservation != null) {
            ejecutar(ReservationAction.DEPOSIT_REQUEST, ReservationRepository.ActionPayload.PedirAnticipo(amount, porWhatsApp, s.reservation.updatedAt))
        }
    }

    /** [pedidoEl]: `depositRequestedAt` del que estaba pintado al tocar, no del que acaba de llegar. */
    fun mandarLiga(pedidoEl: String?) {
        if (_state.value.esperaQueLoPague && _state.value.capability.canUpdate)
            ejecutar(ReservationAction.DEPOSIT_SEND, ReservationRepository.ActionPayload.DeEseAnticipo(pedidoEl))
    }

    /** [pedidoEl], como en [mandarLiga]. */
    fun quitarAnticipo(pedidoEl: String?) {
        if (_state.value.puedeQuitarAnticipo) ejecutar(ReservationAction.DEPOSIT_REMOVE, ReservationRepository.ActionPayload.DeEseAnticipo(pedidoEl))
    }

    fun ligaCopiada() = _state.update { it.copy(notice = "Liga copiada") }
    fun yaSePidioAlAbrir() = _state.update { it.copy(abrePedirAnticipo = false) }

    private fun ejecutar(action: ReservationAction, payload: ReservationRepository.ActionPayload?, respuesta: RespuestaDelAnticipo? = null) {
        // Global in-flight lock: PENDING allows CONFIRM+CHECK_IN+NO_SHOW+CANCEL
        // simultaneously; without this a 2nd tap fired two concurrent mutations
        // on the same reservation (e.g. confirm + no-show racing).
        if (_state.value.pendingAction != null) return
        _state.update { it.copy(pendingAction = action, respuestaElegida = respuesta, error = null, errorSinRed = false, yaLaMovieron = false, justCompletedAction = null) }
        // D6 · B (Codex A2 #3): cerrar la hoja a media escritura no corta la respuesta: el aviso pasa a la ficha ([cerrado]).
        // Lo acota el repositorio (un solo intento con su tope), como el cobro en `PaymentFlowViewModel`.
        viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
            val r = repository.runAction(reservationId, action, payload)
            r.getOrNull()?.movimientoDeCaja?.let { movimiento ->
                runCatching { caja.guardarMovimientoDelServidor(movimiento) }.onFailure { Log.w(TAG, "El movimiento entra con la siguiente lectura de la caja: ${it.message}") }
            }
            val apiError = r.exceptionOrNull() as? ReservationApiException
            // hz:0e9fdf20:D4: «cambió de hora» se dice ya con la hora nueva a la vista: la lectura general puede tardar 30 s con la de antes.
            val movida = apiError?.code == "APPOINTMENT_TIME_CHANGED"
            val alDia = if (movida) repository.releer(reservationId).getOrNull() else null
            sinLeerLaNueva = movida && alDia == null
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
            conSuToque()
            val aviso = r.exceptionOrNull() as? ReservationRepository.AvisoNeutro
            // Codex A4 #7: la llegada quedó, pero su cuenta no se abrió: se dice en vez de «¡Cliente registrado!» (sin mandar a
            // cobrar: si la visita la paga un pase, no hay nada que cobrar; A5 #8).
            val sinCuenta = action == ReservationAction.CHECK_IN && r.getOrNull()?.orderError != null
            // hz:0e9fdf20:D1 y D4: un 200 que no salió bien nunca se enseña como listo. Si además canceló o marcó, va primero lo que sí quedó.
            val quedo = r.getOrNull()
            val decidio = payload?.deposit != null || (respuesta == null && action in DECIDEN_SU_DINERO)
            val cancelaOMarca = action == ReservationAction.CANCEL || action == ReservationAction.NO_SHOW
            val loQueSiQuedo = if (cancelaOMarca) "${successCopy(action, null)}. " else ""
            val mandado = payload?.deposit ?: DECIDEN_SU_DINERO[action]?.name
            val ganador = when {
                quedo?.refundStatus != null -> DestinoDelDeposito.REFUND
                quedo?.depositStatus == DepositStatus.FORFEITED -> DestinoDelDeposito.KEEP
                quedo?.depositSettledAt != null -> DestinoDelDeposito.SETTLED
                else -> null
            }
            val quedoMal = when {
                sinCuenta -> if (respuesta == null) LLEGADA_SIN_CUENTA else ANTICIPO_SIN_CUENTA
                quedo?.refundStatus == "FAILED" && (decidio || action == ReservationAction.DEPOSIT_REFUND) -> loQueSiQuedo + DEVOLUCION_RECHAZADA
                decidio && quedo?.dineroSinDecidir == true ->
                    loQueSiQuedo + DINERO_SIN_GUARDAR
                // Su banco lo retiró en ese rato: no hay devolución que prometer ni dinero que el negocio se quede.
                mandado != null && quedo?.loQueDiceSuBanco != null -> loQueSiQuedo + quedo.loQueDiceSuBanco
                // Otra persona contestó antes, y otra cosa: sin decirlo, al cliente le prometen lo que se eligió aquí.
                mandado != null && ganador != null && mandado != ganador.name -> loQueSiQuedo + yaHabianContestado(ganador)
                else -> null
            }
            _state.update { current ->
                when {
                    quedoMal != null -> current.conLaMasNueva(
                        // Sin su cuenta, la pregunta sigue: la respuesta de una llegada no la trae.
                        quedo?.let {
                            if (!sinCuenta) it
                            else it.copy(depositQuestion = current.reservation?.depositQuestion, depositDecision = current.reservation?.depositDecision)
                        },
                    ).copy(pendingAction = null, error = quedoMal)
                    r.isSuccess -> current.conLaMasNueva(
                        // Su respuesta no trae la cuenta ni si se puede volver a cambiar: sin esto, «Cobrar» se iría hasta la siguiente lectura.
                        if (action != ReservationAction.CHANGE_STAFF) r.getOrNull()
                        else r.getOrNull()?.let { nueva ->
                            current.reservation?.copy(assignedStaffId = nueva.assignedStaffId, assignedStaff = nueva.assignedStaff, updatedAt = nueva.updatedAt)
                        },
                    ).copy(
                        pendingAction = null,
                        justCompletedAction = action.takeUnless { it == ReservationAction.DEPOSIT_PAY_BACK },
                        sinRespuesta = false,
                        cuentaCancelada = r.getOrNull()?.cuentaCancelada,
                    )
                    // Lo dice su propio aviso ([porRevisar]), no uno más.
                    aviso is ReservationRepository.UnknownOutcomeException && (action == ReservationAction.DEPOSIT_RECEIVE || action == ReservationAction.DEPOSIT_PAY_BACK) ->
                        current.conLaMasNueva(aviso.current).copy(pendingAction = null, sinRespuesta = true)
                    // D6 · B: sin red, «Ya estaba así» (lo dijo el SERVIDOR) o «no sabemos si se guardó» son avisos, no errores: en
                    // gris, y con la reserva como la releyó el SERVIDOR cuando se pudo releer (sólo para verla; no se deduce nada).
                    aviso != null -> current.conLaMasNueva(
                        (aviso as? ReservationRepository.YaLaMovieronException)?.comoEsta(current.reservation)
                            ?: (aviso as? ReservationRepository.AvisoConReserva)?.current,
                    ).copy(
                        pendingAction = null,
                        errorSinRed = true,
                        sinRespuesta = current.sinRespuesta || aviso is ReservationRepository.UnknownOutcomeException,
                        // Sin red sale de aquí: el repositorio no sabe si en esta reserva se dice «anticipo» o «depósito».
                        error = current.reservation?.takeIf { aviso is ReservationRepository.OfflineRequiredException && action in DECIDEN_SU_DINERO }
                            ?.let { ReservationRepository.mensajeSinRed(action, it.palabra) } ?: aviso.message,
                        yaLaMovieron = aviso is ReservationRepository.YaLaMovieronException,
                    )
                    r.exceptionOrNull() is SesionSinRenovar -> current.copy(
                        pendingAction = null,
                        errorSinRed = !(r.exceptionOrNull() as SesionSinRenovar).motivo.startsWith("servidor:"),
                        error = ServerErrorText.humanize(r.exceptionOrNull()),
                    )
                    else -> current.conLaMasNueva(alDia).copy(
                        pendingAction = null,
                        cambioDeHora = current.cambioDeHora || movida,
                        noSeDeshace = if (apiError?.code != "CHECK_IN_UNDO_HAS_PAYMENT") current.noSeDeshace
                            else current.reservation?.depositQuestion?.orderWithoutDeposit?.id,
                        error = if (sinLeerLaNueva) {
                            noPudimosLeerLaNueva
                        } else if (action == ReservationAction.UNDO_CHECK_IN && apiError?.status == 403 && "orders:cancel-unpaid" in apiError.message) {
                            DESHACER_PIDE_GERENTE
                        } else {
                            yaLaMovieron(apiError?.message)
                                ?: ServerErrorText.humanize(r.exceptionOrNull(), "No se pudo completar la acción. Inténtalo de nuevo.")
                        },
                    )
                }
            }
            if ((r.isFailure || quedoMal != null) && cerrado) {
                _state.value.error?.let {
                    val releida = alDia ?: (r.exceptionOrNull() as? ReservationRepository.AvisoConReserva)?.current
                    repository.dejarAviso(reservationId, ReservationRepository.Aviso(it, _state.value.errorSinRed, releida))
                }
            }
            // hz:97e5caff:D1: la cuenta que abrió la llegada no viene en esta respuesta; se relee para decir cuánto falta cobrar.
            if (action == ReservationAction.CHECK_IN && r.isSuccess && !sinCuenta && !cerrado) silentRefresh()
            // La comanda de la llegada sale UNA vez, como en producción (hz:ea4f509b:D6, opción A del 8-dic: sin «Reimprimir
            // comanda», que duplicaba la estación que sí salió). Sólo con un `applied` real (o un SERVIDOR viejo sin `outcome`):
            // «Ya estaba así» y la respuesta repetida de una llave que ya imprimió en este aparato (Codex A3 #2) no sacan otra.
            // Sólo si la reserva es de la sucursal abierta (Codex A4 #5). Cerrar la ficha, o que entre otra persona, no la corta: no hay
            // cómo repetirla (hz:7f6c365e:D4). Tampoco cerrar la sesión. Abrir otra sucursal sí: se vuelve a mirar antes de imprimir.
            val marcada = r.getOrNull()
            if (
                action == ReservationAction.CHECK_IN && !cerrado && marcada != null &&
                marcada.outcome != ReservationRepository.REPETIDA && !abrieronOtraSucursal(marcada.venueId)
            ) {
                viewModelScope.launch { withContext(NonCancellable) { printCheckInComandas(marcada) } }
            }
        }
    }

    /** hz:db4e970e:D1: a quién se le puede poner. Null mientras se lee. */
    private val _personal = MutableStateFlow<Result<List<StaffMember>>?>(null)
    val personal: StateFlow<Result<List<StaffMember>>?> = _personal.asStateFlow()

    /** Al abrir la lista: el equipo activo completo, también quien no vende o no hace ese servicio (ya pasó, no se está agendando). */
    fun alElegirQuienAtendio() {
        refrescar()
        _personal.value = null
        viewModelScope.launch { _personal.value = equipo.getActiveStaff() }
    }

    fun cambiarQuienAtendio(staffId: String) {
        val antes = _state.value.reservation?.assignedStaffId
        if (staffId != antes) runAction(ReservationAction.CHANGE_STAFF, ReservationRepository.ActionPayload.QuienLaAtendio(staffId, antes))
    }

    /** «Deshacer llegada»: también cancela la cuenta sin cobrar que abrió. [vista]: la que enseñaba la ficha al preguntar. */
    fun undoCheckIn(vista: Reservation) {
        if (_state.value.canUndoCheckIn) {
            val deQuien = "${vista.displayName} (${vista.confirmationCode})" // dos «Sin cita» se llaman igual
            runAction(ReservationAction.UNDO_CHECK_IN, ReservationRepository.ActionPayload.UndoCheckIn(vista.checkedInAt, deQuien))
        }
    }

    fun undoNoShow() {
        val r = _state.value.reservation ?: return
        if (!_state.value.canUndoNoShow || _state.value.pendingAction != null) return
        undo.start(r.id, UndoNoShowTexts.title(r, secureStorage.venueTimezone), cita = r.noEsDeClase)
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

    /** Sin ninguna abierta (cerraron la sesión) no hay otra: el papel sale en la suya. */
    private fun abrieronOtraSucursal(venueId: String) = secureStorage.venueId.let { it != null && it != venueId }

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
            val venueId = reservation.venueId
            if (abrieronOtraSucursal(venueId)) return

            if (secureStorage.venueId != null) printConfigRepository.refresh(venueId) // sin sesión, la guardada
            // Codex A5 #3: las estaciones de ESTA sucursal. Si a media espera abrieron otra, la memoria ya trae las de la otra;
            // `savedConfig` sólo devuelve la memoria si es de esta sucursal (si no, su copia guardada).
            val cfg = printConfigRepository.savedConfig(venueId)
            if (cfg.stations.none { it.active }) return

            // Warm the product cache so categoryId resolves below; safe no-op if already loaded,
            // and if it fails/stays empty the mapper falls back to the venue default station.
            // De fondo: si en eso entró otra persona, un 403 no le abre el teclado del PIN.
            productsRepository.fetchProducts(venueId, enSegundoPlano = true)
            if (abrieronOtraSucursal(venueId)) return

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
            if (plans.isNotEmpty()) comandaPrinter.printComandas(
                plans = plans,
                config = cfg,
                orderNumber = reservation.confirmationCode.takeLast(4).ifBlank { "RES" },
                orderType = "Reservación",
            )
        } catch (e: Exception) {
            Log.w(TAG, "⚠️ Check-in comanda print failed (check-in already succeeded): ${e.message}")
        }
    }

    companion object {
        private const val TAG = "ReservationDetailVM"

        /** Sin red al abrir: la cita no se puede leer. Reagendar pide verla con internet (no se escribe sobre una copia vieja). */
        const val TEXTO_SIN_RED_AL_CARGAR = "Sin conexión: no se pudo abrir. Inténtalo de nuevo cuando vuelva el internet."
        /** Codex A5 #8: puede ser una visita que paga un pase: no se manda a cobrar sin revisar. */
        const val LLEGADA_SIN_CUENTA = "Se registró la llegada, pero no se abrió su cuenta. Revisa cómo quedó antes de cobrarle."
        const val ANTICIPO_SIN_CUENTA = "Su llegada quedó marcada, pero no se abrió su cuenta. Vuelve a tocar «Todavía no le cobramos»"
        /** hz:0e9fdf20:D4: quien no puede cancelar recibe un 200 y su respuesta no se guarda. */
        const val DINERO_SIN_GUARDAR = "No se guardó qué hacer con su dinero. Revisa cómo quedó."
        private fun yaHabianContestado(ganador: DestinoDelDeposito) = "Ya habían contestado: " + when (ganador) {
            DestinoDelDeposito.REFUND -> "se le devuelven."
            DestinoDelDeposito.KEEP -> "el negocio se los queda."
            DestinoDelDeposito.SETTLED -> "ya se los descontaron en la caja."
        }
        private val DECIDEN_SU_DINERO = mapOf(
            ReservationAction.DEPOSIT_KEEP to DestinoDelDeposito.KEEP,
            ReservationAction.DEPOSIT_REFUND to DestinoDelDeposito.REFUND,
            ReservationAction.DEPOSIT_SETTLED to DestinoDelDeposito.SETTLED,
        )
        /** Nadie puso el PIN: por qué hacía falta, sin el nombre del permiso. */
        const val DESHACER_PIDE_GERENTE =
            "Esta llegada la marcó otra persona y su cuenta sigue sin cobrar: para deshacerla hace falta un gerente."

        /**
         * Otra persona ya la confirmó, completó o canceló: el SERVIDOR lo rechaza con sus nombres internos («No se puede cambiar de
         * COMPLETED a CHECKED_IN») y ese texto no se cambia allá, porque lo leen las apps instaladas. Aquí se dice como en el panel.
         */
        private fun yaLaMovieron(mensaje: String?): String? {
            val estado = Regex("^No se puede cambiar de (\\w+) a ").find(mensaje.orEmpty())?.groupValues?.get(1)
            return ReservationStatus.entries.find { it.name == estado }?.let { "Ya está en «${it.displayLabel}». Así quedó." }
        }
    }
}

