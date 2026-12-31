package com.avoqado.pos.reservations.presentation.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoFullscreenHeader
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.avisaSiHayDedo
import com.avoqado.pos.designsystem.components.rememberCalmaDeLaVentana
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.payment.presentation.CobrarCuentaPorId
import com.avoqado.pos.pos.presentation.cart.StaffSelectorSheet
import com.avoqado.pos.pos.presentation.checkout.dondeSeCobra
import com.avoqado.pos.pos.presentation.checkout.montoDelAnticipo
import com.avoqado.pos.reservations.data.model.CuentaSinCobrar
import com.avoqado.pos.reservations.data.model.DepositStatus
import com.avoqado.pos.reservations.data.model.PersonaFija
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.data.model.displayLabel
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.presentation.undo.NoticeToast
import com.avoqado.pos.reservations.presentation.undo.PendingPanel
import com.avoqado.pos.reservations.presentation.undo.SiLlegoButton
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowOverlays
import com.avoqado.pos.reservations.presentation.components.ReservationStatusBadge
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReservationDetailScreen(
    onClose: () -> Unit,
    onEdit: () -> Unit = {},
    onReschedule: () -> Unit,
    /** Con la hora que enseña la ficha: la hoja la lee por su cuenta, y si ya es otra no se cancela con la que nadie vio. */
    onCancel: (startsAt: String) -> Unit,
    formatter: VenueDateTimeFormatter,
    viewModel: ReservationDetailViewModel = hiltViewModel(),
    /** El cobro de la cuenta de la reserva: el mismo de «Cuentas». */
    cobroDeLaCuenta: @Composable (orderId: String, saldoTocado: Int, onSalir: (pagada: Boolean) -> Unit) -> Unit =
        { id, saldo, salir -> CobrarCuentaPorId(id, saldo, salir) },
    /** No, si ya se abrió otra pantalla o se está cerrando: mientras sale, sus botones siguen tomando toques. */
    estaEncima: () -> Boolean = { true },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val undoUi by viewModel.undo.ui.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    /** La palomita y su renglón de abajo. */
    var successLabel by remember { mutableStateOf<Pair<String, String?>?>(null) }
    /** La reserva como se enseñaba al preguntar: se deshace ESA llegada aunque la ficha se actualice con la pregunta abierta. */
    var porDeshacer by remember { mutableStateOf<Reservation?>(null) }

    // hz:fa9494ad:D13: los avisos («no sabemos si se guardó», «Ya estaba así», un rechazo) duran ~10 s, no ~4 s: si RECEPCIÓN no
    // estaba mirando, alcanza a leer por qué la cita quedó como quedó.
    LaunchedEffect(state.error) {
        state.error?.let {
            snack.showSnackbar(it, duration = SnackbarDuration.Long)
            viewModel.consumeError()
        }
    }
    LaunchedEffect(state.justCompletedAction) {
        // Sin acción no se toca: al consumirla, este efecto corre otra vez y borraba la palomita recién puesta.
        val hecho = state.justCompletedAction ?: return@LaunchedEffect
        successLabel = successCopy(hecho, state.reservation, com.avoqado.pos.reservations.domain.cosaDe(state.reservation, viewModel.cosa)) to
            (state.cuentaCancelada?.let(::cuentaCancelada) ?: state.cuentaSinCobrar.takeIf { hecho == ReservationAction.COMPLETE }?.let(::faltaCobrar))
        viewModel.consumeJustCompleted()
    }

    // hz:97e5caff:D1: al volver a la ficha, su cuenta pudo cobrarse en «Cuentas».
    LifecycleResumeEffect(viewModel) {
        viewModel.refrescar()
        onPauseOrDispose { }
    }
    DisposableEffect(viewModel) {
        viewModel.seVe(true)
        onDispose { viewModel.seVe(false) }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, viewModel) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) { viewModel.mantenerAlDia() }
    }
    /** La cuenta que se está cobrando: es la del toque, aunque la ficha se actualice con el cobro abierto. */
    var cobrando by rememberSaveable { mutableStateOf<Pair<String, Int>?>(null) }
    /** Se tocó «Cobrar» y falta saber si todavía se puede. Al salir de la ficha, ese toque se olvida. */
    var consultando by remember { mutableStateOf(false) }
    fun vaACobrar() = consultando || cobrando != null
    val scope = rememberCoroutineScope()

    // Con la pregunta abierta, otro aparato la completó o la deshizo: ya no aplica.
    LaunchedEffect(state.canUndoCheckIn) { if (!state.canUndoCheckIn) porDeshacer = null }
    /** hz:0e9fdf20:D4: «No se presentó» con dinero de por medio pregunta antes qué se hace con él. */
    var marcandoQueNoVino by remember { mutableStateOf(false) }
    val puedeNoPresentarse = state.isAllowed(ReservationAction.NO_SHOW)
    LaunchedEffect(puedeNoPresentarse) { if (!puedeNoPresentarse) marcandoQueNoVino = false }
    /** hz:db4e970e:D1. Con la lista abierta, otra caja cobró su cuenta: ya no se cambia. */
    var eligiendoQuienAtendio by remember { mutableStateOf(false) }
    val puedeCambiarQuienAtendio = state.isAllowed(ReservationAction.CHANGE_STAFF)
    LaunchedEffect(puedeCambiarQuienAtendio) { if (!puedeCambiarQuienAtendio) eligiendoQuienAtendio = false }
    val porConfirmar = remember { mutableStateOf<Pair<RespuestaDelAnticipo, String>?>(null) }
    val ventanaDelAnticipo = remember { mutableStateOf<VentanaDelAnticipo?>(null) }
    /** Una sola a la vez: tocados dos botones antes de que salga la primera, la segunda quedaba debajo, lista bajo el dedo. */
    fun sinPreguntas() = porDeshacer == null && !marcandoQueNoVino && !eligiendoQuienAtendio && porConfirmar.value == null && ventanaDelAnticipo.value == null
    fun sinVentanas() = sinPreguntas() && !vaACobrar() && estaEncima()

    // hz:0e9fdf20:D23: se creó con «Pedir anticipo» prendido. Si no se le puede pedir, la ficha dice por qué junto a su botón.
    LaunchedEffect(state.abrePedirAnticipo, state.reservation?.id) {
        if (!state.abrePedirAnticipo || state.reservation == null) return@LaunchedEffect
        viewModel.yaSePidioAlAbrir()
        if (viewModel.ofreceAnticipo(state) && (state.porLaLiga ?: state.dejandoloAqui) != null && sinVentanas()) {
            ventanaDelAnticipo.value = VentanaDelAnticipo.PEDIR
            viewModel.alAbrirSuVentana()
        }
    }

    val hayDedo = remember { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.avisaSiHayDedo(hayDedo),
        topBar = {
            AvoqadoFullscreenHeader(
                title = state.reservation?.confirmationCode ?: "",
                onNav = onClose,
            )
        },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            state.reservation?.let { r ->
                ActionBar(
                    state = state,
                    onConfirm = { viewModel.runAction(ReservationAction.CONFIRM) },
                    onCheckIn = { viewModel.runAction(ReservationAction.CHECK_IN) },
                    onComplete = { viewModel.runAction(ReservationAction.COMPLETE) },
                    onNoShow = {
                        if (r.depositDecision?.noShowOptions.isNullOrEmpty()) viewModel.runAction(ReservationAction.NO_SHOW)
                        else if (sinVentanas()) marcandoQueNoVino = true
                    },
                    onReschedule = { if (sinPreguntas()) onReschedule() },
                    onEdit = { if (sinPreguntas()) onEdit() },
                    onCancel = { if (sinPreguntas()) onCancel(r.startsAt) },
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                state.isLoading -> AvoqadoBrandLoader(
                    modifier = Modifier.align(Alignment.Center),
                    size = 72.dp,
                )
                state.reservation == null -> Text("No se pudo cargar la ${viewModel.cosa}", Modifier.align(Alignment.Center))
                else -> {
                    val r = state.reservation!!
                    // hz:0e9fdf20:D4: «Cobrar» sale donde estaba la pregunta que se acaba de contestar. Si ya estaba al abrir la ficha, no espera.
                    val hastaArriba = rememberScrollState()
                    // Quien recibió el anticipo está viendo el final de la ficha: que no se quede sin ver «No sabemos si se registró».
                    LaunchedEffect(state.avisoDeLaCaja != null) { if (state.avisoDeLaCaja != null) hastaArriba.animateScrollTo(0) }
                    val toques = remember { mutableIntStateOf(0) }
                    val cobrarQuieto = yaSeAsentaron(listOf(state.cuentaSinCobrar?.id), state.pendingAction != null, toques.intValue, alSalir = false)
                    Column(
                        Modifier
                            .cuenta(toques)
                            .fillMaxSize()
                            .verticalScroll(hastaArriba)
                            .widthIn(max = 880.dp)
                            .align(Alignment.TopCenter)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(r.displayName, style = MaterialTheme.typography.headlineSmall)
                        ReservationStatusBadge(r.status)
                        AvisoDeLaCaja(
                            state, isOnline, ocupada = undoUi.busyId != null || vaACobrar(),
                            onRevisar = viewModel::revisarSiSeRegistro, onEntregar = viewModel::entregarlo,
                        )
                        // D4: quedó «Llegó» por una corrección; lo que falte, en ámbar con «Marcar resuelto».
                        r.noShowCorrection?.let { c -> UndoNoShowTexts.correctedNote(c, c.createdAt?.let { formatter.formatTime(it) }) }?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        state.cuentaSinCobrar?.let { cuenta ->
                            // Discreta mientras la atienden; en ámbar si ya se completó y nadie la cobró.
                            PendingPanel(
                                faltaCobrar(cuenta),
                                lines = emptyList(),
                                color = if (r.status == ReservationStatus.COMPLETED) Warning.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant,
                            ) {
                                when {
                                    cuenta.isTableOrder -> Text("Está en una mesa: cóbrala ${dondeSeCobra(true, viewModel.conMesas)}.", style = MaterialTheme.typography.bodySmall)
                                    else -> OutlinedButton(
                                        onClick = {
                                            if (!sinVentanas()) return@OutlinedButton
                                            consultando = true
                                            scope.launch {
                                                if (viewModel.sePuedeCobrar(cuenta)) cobrando = cuenta.id to cuenta.amountDueCents
                                                consultando = false
                                            }
                                        },
                                        enabled = isOnline && cobrarQuieto && !consultando && cobrando == null,
                                        shape = RoundedCornerShape(50),
                                    ) {
                                        Text(if (consultando || cobrando != null) TextosDeTarjetas.CONSULTANDO else TextosDeTarjetas.cobrar(cuenta.amountDueCents))
                                    }
                                }
                                if (!isOnline && !cuenta.isTableOrder) {
                                    Text(TextosDeTarjetas.COBRAR_CUENTA_SIN_RED, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        if (r.paidWithPack) {
                            Text(com.avoqado.pos.payment.presentation.PAGADA_CON_PAQUETE, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (state.porRevisar == null) PreguntaDelAnticipoPanel(
                            state, isOnline, ocupada = undoUi.busyId != null || vaACobrar(), formatter, hayDedo, porConfirmar, ::sinVentanas, cosa = viewModel.cosa,
                            conMesas = viewModel.conMesas,
                            onDecidir = viewModel::decidirDeposito,
                            onDevolver = {
                                ventanaDelAnticipo.value = if (it) VentanaDelAnticipo.LE_COBRAMOS_TODO else VentanaDelAnticipo.DEVOLVER
                                viewModel.alAbrirSuVentana()
                            },
                            onNoVino = { viewModel.contestarAnticipo(RespuestaDelAnticipo.NO_VINO, it, r.startsAt) },
                            onContestar = { viewModel.contestarAnticipo(it) },
                        )
                        if (state.openPendingTexts.isNotEmpty()) {
                            PendingPanel(UndoNoShowTexts.BANNER_TITLE, state.openPendingTexts) {
                                if (state.capability.canUpdate) {
                                    OutlinedButton(
                                        onClick = viewModel::resolvePending,
                                        enabled = isOnline && !state.resolvingPending,
                                        shape = RoundedCornerShape(50),
                                    ) {
                                        if (state.resolvingPending) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                        else Text(UndoNoShowTexts.RESOLVE)
                                    }
                                    if (!isOnline) Text(UndoNoShowTexts.OFFLINE_RESOLVE, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        if (state.canUndoNoShow) {
                            SiLlegoButton(online = isOnline, busy = undoUi.busyId != null, onClick = viewModel::undoNoShow, enabled = state.pendingAction == null)
                        }
                        if (state.canUndoCheckIn) {
                            SiLlegoButton(
                                online = isOnline,
                                busy = state.pendingAction == ReservationAction.UNDO_CHECK_IN,
                                onClick = { if (sinVentanas()) porDeshacer = r },
                                texto = DESHACER_LLEGADA,
                                ocupado = GUARDANDO,
                                sinRed = ReservationRepository.mensajeSinRed(ReservationAction.UNDO_CHECK_IN),
                                enabled = state.pendingAction == null && !vaACobrar(), // al salir del cobro la pregunta quedaba lista bajo el dedo
                            )
                        }
                        InfoSection(viewModel.cosa.replaceFirstChar(Char::uppercase)) {
                            InfoRow("Fecha", formatter.formatDate(r.startsAt))
                            InfoRow("Hora", "${formatter.formatTime(r.startsAt)} – ${formatter.formatTime(r.endsAt)}")
                            InfoRow("Duración", "${r.duration} min")
                            InfoRow("Personas", r.partySize.toString())
                            InfoRow("Servicio", r.displayServiceName)
                            InfoRow("Mesa", r.table?.let { etiquetaDeMesa(it.number) })
                            val sePuedeCambiar = state.isAllowed(ReservationAction.CHANGE_STAFF)
                            InfoRow("Personal", r.assignedStaff?.displayName ?: "Sin asignar".takeIf { sePuedeCambiar })
                            if (sePuedeCambiar) CambiarQuienAtendio(
                                guardando = state.pendingAction == ReservationAction.CHANGE_STAFF,
                                ocupada = state.pendingAction != null || undoUi.busyId != null || vaACobrar(),
                                online = isOnline,
                            ) {
                                if (sinVentanas()) {
                                    eligiendoQuienAtendio = true
                                    viewModel.alElegirQuienAtendio()
                                }
                            }
                            state.personaFija?.let {
                                Text(porQueNoSeCambia(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (state.seCambiaEnElPanel) {
                                Text(
                                    LA_CLASE_SE_CAMBIA_EN_EL_PANEL,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        InfoSection("Cliente") {
                            InfoRow("Teléfono", r.displayPhone)
                            InfoRow("Correo", r.customer?.email ?: r.guestEmail)
                            InfoRow("Canal", r.channel.displayLabel(viewModel.cosa))
                        }
                        if (!r.specialRequests.isNullOrBlank() || !r.internalNotes.isNullOrBlank()) {
                            InfoSection("Notas") {
                                InfoRow("Solicitudes", r.specialRequests)
                                InfoRow("Internas", r.internalNotes)
                            }
                        }
                        AnticipoDeLaCita(
                            state, isOnline, ocupada = undoUi.busyId != null || vaACobrar(), seOfrece = viewModel.ofreceAnticipo(state), formatter, hayDedo,
                            ventanaDelAnticipo, ::sinVentanas, cosa = viewModel.cosa,
                            onAbrir = viewModel::alAbrirSuVentana,
                            onPedir = viewModel::pedirAnticipo,
                            onRecibir = viewModel::recibirAnticipo,
                            onDevolver = viewModel::devolverEnLaCaja,
                            onMandar = viewModel::mandarLiga,
                            onQuitar = viewModel::quitarAnticipo,
                            onCopiada = viewModel::ligaCopiada,
                        )
                    }
                }
            }
        }
    }

    porDeshacer?.let { vista ->
        val calma = rememberCalmaDeLaVentana(vista to state.reservation, hayDedo, hastaConfirmar = true) // su pago puede entrar con la ventana abierta
        AvoqadoDialog(
            title = "¿Deshacer la llegada de ${vista.displayName}?",
            description = vista.checkedInAt?.let { "Se marcó a las ${formatter.formatTime(it)}. " }.orEmpty() +
                "Regresa a como estaba antes de marcarla. Si al llegar se abrió su cuenta y sigue sin cobrar, también se cancela." +
                if ((state.reservation ?: vista).run { depositStatus == DepositStatus.PAID && refundStatus == null }) " El ${vista.palabra} ${if (vista.depositPaidWith == null) "pagado en línea" else "que dejó"} se conserva." else "",
            onDismiss = { porDeshacer = null },
            enLaVentana = calma.modifier,
            actionButton = {
                // Se cierra al tocar: si hace falta el PIN de un gerente, su teclado no queda detrás.
                PrimaryButton(
                    text = DESHACER_LLEGADA, onClick = { porDeshacer = null; viewModel.undoCheckIn(vista) }, modifier = calma.delBoton,
                    enabled = calma.quieta, fullWidth = true,
                )
            },
        ) {}
    }
    state.reservation?.takeIf { marcandoQueNoVino }?.let { r ->
        NoSePresentoDialog(r, "No se presentó", formatter, state.capability.canCancel, isOnline, hayDedo, onDismiss = { marcandoQueNoVino = false }) { deposit ->
            viewModel.runAction(ReservationAction.NO_SHOW, ReservationRepository.ActionPayload.NoSePresento(deposit?.name, contestaElAnticipo = false, r.startsAt))
        }
    }
    state.reservation?.takeIf { eligiendoQuienAtendio }?.let { r ->
        val personal by viewModel.personal.collectAsStateWithLifecycle()
        StaffSelectorSheet(
            titulo = "¿Quién atendió a ${r.displayName}?",
            detalle = loQueCambiaConQuienAtendio(r),
            staff = personal?.getOrNull().orEmpty(),
            selectedStaffId = r.assignedStaffId.orEmpty(),
            isLoading = personal == null,
            error = personal?.exceptionOrNull()?.let { ServerErrorText.humanize(it, "No se pudo cargar el personal. Ciérrala y vuelve a abrirla.") },
            onStaffSelected = { viewModel.cambiarQuienAtendio(it.id) },
            onDismiss = { eligiendoQuienAtendio = false },
        )
    }
    cobrando?.let { (id, saldo) ->
        cobroDeLaCuenta(id, saldo) { pagada ->
            cobrando = null
            viewModel.salioDelCobro(pagada)
        }
    }
    successLabel?.let { (label, detalle) ->
        AvoqadoSuccessToast(
            message = label,
            subtitle = detalle,
            durationMs = if (detalle == null) 1_600 else 3_500, // con renglón, el tiempo de leerlo
            onDismiss = { successLabel = null },
        )
    }
    state.notice?.let { AvoqadoSuccessToast(message = it, onDismiss = viewModel::consumeNotice) }
    state.resolveNotice?.let { NoticeToast(it, viewModel::consumeResolveNotice) }
    UndoNoShowOverlays(viewModel.undo, hayDedo)
}

internal fun successCopy(action: ReservationAction, r: Reservation?, cosa: String = "reserva"): String = when (action) {
    ReservationAction.CONFIRM -> "¡${cosa.replaceFirstChar(Char::uppercase)} confirmada!"
    ReservationAction.CHECK_IN -> "Llegada registrada"
    ReservationAction.UNDO_CHECK_IN -> "Llegada deshecha"
    ReservationAction.COMPLETE -> "¡${cosa.replaceFirstChar(Char::uppercase)} completada!"
    ReservationAction.NO_SHOW -> "Marcada como «No se presentó»"
    ReservationAction.CANCEL -> "${cosa.replaceFirstChar(Char::uppercase)} cancelada"
    ReservationAction.RESCHEDULE -> "¡${cosa.replaceFirstChar(Char::uppercase)} reagendada!"
    ReservationAction.CREATE -> "¡${cosa.replaceFirstChar(Char::uppercase)} creada!"
    ReservationAction.UPDATE -> "¡${cosa.replaceFirstChar(Char::uppercase)} actualizada!"
    ReservationAction.CHANGE_STAFF -> r?.assignedStaff?.let { "Listo: ${it.displayName} atendió a ${r.displayName}" } ?: "Listo: ya se cambió quién atendió"
    // Cómo quedó su dinero, no qué se pidió: otra persona pudo contestar un segundo antes.
    ReservationAction.DEPOSIT_SETTLED, ReservationAction.DEPOSIT_REFUND, ReservationAction.DEPOSIT_KEEP ->
        r?.let(::estadoDelAnticipo) ?: "Respuesta guardada"
    ReservationAction.DEPOSIT_REQUEST -> "Anticipo pedido y enviado por WhatsApp"
    ReservationAction.DEPOSIT_SEND -> "Liga enviada por WhatsApp"
    ReservationAction.DEPOSIT_REMOVE -> "Anticipo quitado"
    ReservationAction.DEPOSIT_RECEIVE -> "Anticipo recibido"
    ReservationAction.DEPOSIT_PAY_BACK -> "Devolución registrada" // no sale: la ventana que dice cuánto entregar ocupa su lugar
}

internal const val DESHACER_LLEGADA = "Deshacer llegada"

// hz:db4e970e:D1 · quién la atendió, ya que llegó. Los mismos textos que el panel (`person` en su reservations.json).
internal const val CAMBIAR_QUIEN_ATENDIO = "Cambiar quién atendió"

internal fun porQueNoSeCambia(p: PersonaFija): String = when (p.code) {
    "ORDER_CLOSED" -> "La cuenta ${p.orderNumber} ya se cerró: quién atendió ya no se cambia."
    "ORDER_SHARED" -> "La cuenta se separó o se juntó con la ${p.orderNumber}: quién atendió ya no se cambia."
    else -> "Quién atendió ya no se cambia."
}

internal fun loQueCambiaConQuienAtendio(r: Reservation): List<String> = listOfNotNull(
    "Elige a quien de verdad atendió. La hora y el precio no cambian.",
    r.unpaidOrder?.let { "La cuenta ${it.orderNumber} también pasa a nombre de quien elijas. Si pagas comisión a quien atiende, al cobrarla será de esa persona." },
    r.unpaidOrder?.paidCents?.takeIf { it > 0 }?.let { "La comisión de los ${formatMoneyFromCents(it)} que ya pagó no cambia." },
)

@Composable
private fun CambiarQuienAtendio(guardando: Boolean, ocupada: Boolean, online: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = online && !ocupada, shape = RoundedCornerShape(50), modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (guardando) GUARDANDO else CAMBIAR_QUIEN_ATENDIO)
    }
    if (!online) {
        Text(
            ReservationRepository.mensajeSinRed(ReservationAction.CHANGE_STAFF),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** hz:0e9fdf20:D1: lo mismo que dice el panel. */
internal const val DEVOLUCION_RECHAZADA = "El banco rechazó la devolución. Avoqado ya lo está revisando: no le digas que ya la tiene"

/** hz:0e9fdf20:D1: la devolución manda: con «Le cobramos todo» trae las dos cosas, y lo que importa es si su dinero ya regresó. */
internal fun estadoDelAnticipo(r: Reservation): String? = r.loQueDiceSuBanco ?: when {
    r.depositPaidWith != null && r.refundStatus == "SUCCEEDED" -> "Devolución registrada en la caja, ${comoLoDejo(r.depositPaidWith)}"
    r.depositPaidWith != null && r.dineroSinDecidir -> "Lo dejó ${comoLoDejo(r.depositPaidWith)}"
    r.refundStatus == "PENDING" -> "Devolución en proceso"
    r.depositRequestedAt == null && r.depositStatus == DepositStatus.REFUNDED -> DepositStatus.REFUNDED.displayLabel // el depósito, como siempre
    r.refundStatus == "SUCCEEDED" -> "Devuelto"
    r.refundStatus == "FAILED" -> DEVOLUCION_RECHAZADA
    r.refundStatus == null && r.depositSettledAt != null -> "Ya se descontó en la caja"
    r.anticipoSinPagar && r.porLlegar -> when (r.depositPayable?.motivo) {
        null -> "Falta que lo pague"
        "ENDED" -> "Ya no se puede pagar: la reserva ya terminó"
        "ABOVE_TOTAL" -> "No se puede pagar: es más de lo que cobra la reserva. Quítalo y pide otro"
        "HAS_BILL" -> "No se puede pagar en línea: la reserva ya tiene su cuenta y se cobra ahí"
        "ONLINE_CHARGES_OFF" -> "No se puede pagar: los cobros en línea del negocio están apagados"
        else -> DepositStatus.PENDING.displayLabel
    }
    else -> r.depositStatus?.displayLabel
}

private fun cuentaCancelada(folio: String) = "Se canceló su cuenta $folio."
internal fun faltaCobrar(cuenta: CuentaSinCobrar) = "Falta cobrar ${formatMoneyFromCents(cuenta.amountDueCents)} de su cuenta ${cuenta.orderNumber}."

/**
 * Los botones cambian de lugar si cambia la cita y también al quitarse «Guardando…», que mide distinto (aunque haya fallado): un segundo en
 * gris, para que un segundo toque no caiga en otro.
 *
 * hz:0e9fdf20:D4 · cada toque que cae ahí en gris ([toques], los que [cuenta]) vuelve a empezar la espera, y con [alSalir] también esperan
 * recién salidos: quien pica con la red lenta no aprieta lo que aparece debajo del dedo. En la CPAD, picando «Cobrar», la pregunta del
 * anticipo salió en ese lugar: un toque la contestó solo y el siguiente abrió el cobro completo.
 */
@Composable
internal fun <T> yaSeAsentaron(visibles: List<T>, guardando: Boolean, toques: Int, alSalir: Boolean = true): Boolean {
    var asentados by remember { mutableStateOf(visibles.takeUnless { alSalir }) }
    LaunchedEffect(visibles, guardando, toques) {
        if (guardando) asentados = null
        else if (asentados != visibles) {
            delay(1_000)
            asentados = visibles
        }
    }
    return !guardando && visibles == asentados
}

/** Los toques que caen aquí, aunque el botón esté en gris: para [yaSeAsentaron]. */
internal fun Modifier.cuenta(toques: MutableIntState) = pointerInput(toques) {
    awaitPointerEventScope { while (true) if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) toques.intValue++ }
}

/**
 * Sólo lo que aplica a como va la cita, y cada botón del ancho de su texto: los que no caben bajan de renglón. Los siete en una sola fila
 * salían en blanco en un teléfono o una terminal (hz:b7281909:D1).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionBar(
    state: ReservationDetailUiState,
    onConfirm: () -> Unit,
    onCheckIn: () -> Unit,
    onComplete: () -> Unit,
    onNoShow: () -> Unit,
    onReschedule: () -> Unit,
    onEdit: () -> Unit,
    onCancel: () -> Unit,
) {
    val enCamino = state.pendingAction.takeIf { state.contestando == null } // lo que se contesta del anticipo lo dice su propio botón
    val acciones = listOf(
        Triple(ReservationAction.CONFIRM, "Confirmar", onConfirm),
        Triple(ReservationAction.CHECK_IN, "Marcar llegada", onCheckIn),
        Triple(ReservationAction.COMPLETE, "Completar", onComplete),
        Triple(ReservationAction.NO_SHOW, "No se presentó", onNoShow),
        Triple(ReservationAction.RESCHEDULE, "Reagendar", onReschedule),
        Triple(ReservationAction.UPDATE, "Editar", onEdit),
        Triple(ReservationAction.CANCEL, "Cancelar", onCancel),
    ).filter { (accion) -> state.isAllowed(accion) || accion == enCamino } // el tocado se queda, aunque otro aparato mueva la cita
    val toques = remember { mutableIntStateOf(0) }
    // D6 · A: también en gris mientras espera al SERVIDOR.
    val libre = yaSeAsentaron(acciones.map { it.first }, state.pendingAction != null, toques.intValue, alSalir = false)
    if (acciones.isEmpty()) return
    Surface(tonalElevation = 4.dp) {
        FlowRow(
            Modifier.cuenta(toques).fillMaxWidth().padding(AvoqadoTheme.spacing.md),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm, Alignment.CenterHorizontally),
        ) {
            acciones.forEach { (accion, texto, alTocar) ->
                key(accion) {
                    Button(
                        onClick = alTocar,
                        enabled = libre,
                        colors = if (accion == ReservationAction.CANCEL) {
                            ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        shape = RoundedCornerShape(50),
                    ) { Text(if (accion == enCamino) GUARDANDO else texto) }
                }
            }
        }
    }
}

/** hz:4088e050:D4 */
internal const val LA_CLASE_SE_CAMBIA_EN_EL_PANEL = "Es de una clase: se cambia a otra desde el panel, con «Reagendar» en esta reserva."

/** D6 · A: lo que dice el botón mientras espera al SERVIDOR (gris, sin poder tocarlo otra vez). */
internal const val GUARDANDO = "Guardando…"
