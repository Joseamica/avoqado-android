package com.avoqado.pos.reservations.presentation.classsessions

import com.avoqado.pos.core.util.VenueTimeZone
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.customers.presentation.EstadoDeLaBusqueda
import com.avoqado.pos.customers.presentation.sePuedeElegir
import com.avoqado.pos.designsystem.components.AvisoDeLecturaFallida
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.CalmaDeLaVentana
import com.avoqado.pos.designsystem.components.avisaSiHayDedo
import com.avoqado.pos.designsystem.components.rememberCalmaDeLaVentana
import com.avoqado.pos.designsystem.components.TextosDeLecturaFallida
import com.avoqado.pos.designsystem.components.AvoqadoFullscreenHeader
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.checkout.montoDelAnticipo
import com.avoqado.pos.reservations.data.ClaseSinConfirmar
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionAttendee
import com.avoqado.pos.reservations.data.model.ClassSessionStatus
import com.avoqado.pos.reservations.data.model.DevolucionesDeLaClase
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.presentation.components.ReservationStatusBadge
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.presentation.classsessions.ClassSessionDetailViewModel.AlInscribir
import com.avoqado.pos.reservations.presentation.classsessions.ClassSessionDetailViewModel.Boton
import com.avoqado.pos.reservations.presentation.detail.DepositoAlCancelar
import com.avoqado.pos.reservations.presentation.detail.DestinoDelDeposito
import com.avoqado.pos.reservations.presentation.detail.depositoAlCancelar
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowOverlays
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ClassSessionDetailScreen(
    onClose: () -> Unit,
    onEdit: () -> Unit,
    /** Lleva a «Cobrar» con la clase ya puesta. `null` = quien está en la caja no tiene esa pestaña: sólo «Solo inscribir» (hz:d4b40380:D4). */
    onChargeSeeded: (() -> Unit)?,
    viewModel: ClassSessionDetailViewModel = hiltViewModel(),
    buscador: CustomersViewModel = hiltViewModel(),
) {
    val session by viewModel.session.collectAsStateWithLifecycle()
    val aviso by viewModel.aviso.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val listaVieja by viewModel.listaVieja.collectAsStateWithLifecycle()
    val undoUi by viewModel.undo.ui.collectAsStateWithLifecycle()
    val alInscribir by viewModel.alInscribir.collectAsStateWithLifecycle()
    val isSubmitting by viewModel.isSubmitting.collectAsStateWithLifecycle()
    val cancelando by viewModel.cancelando.collectAsStateWithLifecycle()
    // Una clase en $0 no tiene nada que llevar a la caja.
    val puedeCobrar = onChargeSeeded != null && session?.esGratis != true
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var success by remember { mutableStateOf<String?>(null) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var showAdd by remember { mutableStateOf(false) }
    var showCancelConfirm by remember { mutableStateOf(false) }
    var attendeeToRemove by remember { mutableStateOf<ClassSessionAttendee?>(null) }

    LaunchedEffect(message) {
        message?.fold(
            onSuccess = {
                success = it
                // Con dinero devuelto se cierra al irse el aviso: si no, nadie alcanza a leer cuánto (hz:0e9fdf20:D4).
                if (it == CANCELADA && viewModel.devuelto == null) onClose()
            },
            onFailure = {
                // «No sabemos si se guardó» dura más: si no estaba mirando, alcanza a leerlo (hz:0e9fdf20:D4).
                val cuanto = if (it is ClaseSinConfirmar) SnackbarDuration.Long else SnackbarDuration.Short
                scope.launch { snackbar.showSnackbar(it.message ?: "No se pudo completar la acción", duration = cuanto) }
            },
        )
    }

    // La clase se canceló con la pantalla abierta: lo que estaba abierto para cambiarla se cierra (hz:3306cf47:D1).
    LaunchedEffect(session?.status) {
        if (session?.status == ClassSessionStatus.CANCELLED) {
            showAdd = false
            showCancelConfirm = false
            attendeeToRemove = null
        }
    }

    // hz:0e9fdf20:D4: otro aparato ya quitó a esa persona: no se pregunta por alguien que ya no está.
    LaunchedEffect(session) {
        if (session?.reservations?.none { it.id == attendeeToRemove?.id } == true) attendeeToRemove = null
    }

    // Walk-in "Inscribir y cobrar": seat reserved + cart seeded → jump to register.
    val irACobrar by rememberUpdatedState(onChargeSeeded)
    LaunchedEffect(Unit) {
        viewModel.navigateToCheckout.collect {
            showAdd = false
            PantallaDelPos.guardandoAlta.value = false // ya quedó: con la marca puesta, «Cobrar» no se abriría
            irACobrar?.invoke()
        }
    }

    // Mientras inscribe no se sale, ni por las pestañas: se descontaría su paquete y nadie lo sabría (como «Crear cliente»). El envío tiene su tope.
    androidx.activity.compose.BackHandler(enabled = isSubmitting) {}
    DisposableEffect(isSubmitting) {
        PantallaDelPos.guardandoAlta.value = isSubmitting
        onDispose { PantallaDelPos.guardandoAlta.value = false }
    }

    // Una pregunta a la vez (hz:0e9fdf20:D22): si no, la de «Sí llegó» que tardó en revisarse sale sobre la inscripción de otra, y la que queda atrás
    // cumple su segundo sin que nadie la lea. Se mira al tocar, no lo que ya se pintó.
    fun sinOtraPregunta() = !showAdd && !showCancelConfirm && attendeeToRemove == null && !viewModel.undo.ui.value.enCurso &&
        viewModel.alInscribir.value !is AlInscribir.Pregunta
    val ocupada = isSubmitting || undoUi.busyId != null
    val hayDedo = remember { mutableStateOf(false) }
    Scaffold(
        modifier = Modifier.avisaSiHayDedo(hayDedo),
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AvoqadoFullscreenHeader(
                title = session?.title ?: "Clase",
                onNav = onClose,
                navEnabled = !isSubmitting,
                primaryActionText = if (session?.status == ClassSessionStatus.CANCELLED) null else "Editar",
                onPrimaryAction = onEdit,
                primaryActionEnabled = session != null && !isSubmitting,
                showDivider = true,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val s = session
        val a = aviso
        if (s == null) {
            CargandoOAviso(a, onReintentar = viewModel::reintentar, modifier = Modifier.padding(padding))
        } else {
            Column(Modifier.padding(padding).fillMaxSize()) {
                Column(Modifier.padding(AvoqadoTheme.spacing.lg)) {
                    // Cancelada: se dice arriba y la clase queda de sólo lectura, como en el DASHBOARD (hz:3306cf47:D1).
                    if (s.status == ClassSessionStatus.CANCELLED) {
                        ReservationStatusBadge(ReservationStatus.CANCELLED, Modifier.padding(bottom = AvoqadoTheme.spacing.xs))
                    }
                    Text(formatRange(s, viewModel.zone), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("${s.asistentes}/${s.capacity} asistentes", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
                TabRow(selectedTabIndex = selectedTab) {
                    Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Detalles") })
                    Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Asistentes (${s.asistentes}/${s.capacity})") })
                }
                if (selectedTab == 0) {
                    DetailsTab(s, viewModel.zone, ocupada = ocupada, cancelando = cancelando, onCancel = {
                        if (sinOtraPregunta()) {
                            showCancelConfirm = true
                            // Alguien pudo pagar o faltar con la pantalla abierta (hz:0e9fdf20:D4).
                            if (s.cancelRefunds != null) viewModel.refresh(background = true)
                        }
                    })
                } else {
                    AttendeesTab(
                        s,
                        zone = viewModel.zone,
                        listaVieja = listaVieja,
                        onAdd = { if (sinOtraPregunta()) showAdd = true },
                        onRemove = {
                            // El aviso de inscribir ya llegó y su ventana va saliendo: ese toque no era para el bote (hz:0e9fdf20:D22).
                            if (viewModel.alInscribir.value == null && sinOtraPregunta()) {
                                attendeeToRemove = it
                                // Pudo pagar con la pantalla abierta (hz:0e9fdf20:D4).
                                if (s.cancelRefunds != null) viewModel.refresh(background = true)
                            }
                        },
                        canUndo = viewModel::canUndo,
                        onUndo = { if (sinOtraPregunta()) viewModel.undoNoShow(it) },
                        online = isOnline,
                        undoBusyId = undoUi.busyId,
                        ocupada = ocupada,
                    )
                }
            }
        }
    }

    if (showAdd) {
        AvoqadoModalBottomSheet(
            onDismissRequest = { showAdd = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            com.avoqado.pos.designsystem.components.ImmersiveWindow()
            AddAttendeeSheet(
                viewModel = viewModel,
                buscador = buscador,
                puedeCobrar = puedeCobrar,
                hayDedo = hayDedo,
                onDone = { showAdd = false },
            )
        }
    }

    if (showCancelConfirm) {
        val calma = rememberCalmaDeLaVentana(session?.cancelRefunds, hayDedo)
        AvoqadoDialog(
            title = "¿Cancelar esta sesión?",
            description = "Se cancelarán las reservaciones de los asistentes inscritos.",
            onDismiss = { showCancelConfirm = false },
            enLaVentana = calma.modifier,
            actionButton = {
                PrimaryButton("Cancelar sesión", onClick = { showCancelConfirm = false; viewModel.cancel() }, enabled = calma.quieta, fullWidth = true)
            },
        ) {
            session?.cancelRefunds?.takeIf { it.count > 0 }?.let { LoQueSeDevuelve(it) }
        }
    }

    attendeeToRemove?.let { attendee ->
        QuitarDeLaClase(
            attendee,
            hayDinero = (session?.cancelRefunds?.count ?: 0) > 0,
            isOnline = isOnline,
            loQuePago = viewModel::loQuePago,
            hayDedo = hayDedo,
            onDismiss = { attendeeToRemove = null },
            onQuitar = { deposit ->
                attendeeToRemove = null
                viewModel.removeAttendee(attendee.id, deposit)
            },
        )
    }

    success?.let { label ->
        val devuelto = viewModel.devuelto?.takeIf { label == CANCELADA }
        AvoqadoSuccessToast(
            message = label,
            subtitle = devuelto?.let(::comoVaLaDevolucion),
            onDismiss = {
                success = null
                if (devuelto != null) onClose()
            },
            durationMs = if (devuelto == null) 1_600L else 3_500L,
        )
    }
    alInscribir?.let { aviso ->
        LaunchedEffect(aviso) { showAdd = false }
        when (aviso) {
            // Más que el aviso de siempre (1.6 s): trae qué se usó y cuántas quedan, y se le dice a la clienta.
            is AlInscribir.ConSuPaquete ->
                AvoqadoSuccessToast(message = aviso.titulo, subtitle = aviso.texto, onDismiss = viewModel::cerrarAlInscribir, durationMs = 3_500L)
            is AlInscribir.Pregunta ->
                VentanaAlInscribir(aviso, puedeCobrar = puedeCobrar, hayDedo = hayDedo, onBoton = viewModel::tocar, onCerrar = viewModel::cerrarAlInscribir)
        }
    }
    UndoNoShowOverlays(viewModel.undo, hayDedo)
}

/**
 * hz:0e9fdf20:D4: con [hayDinero] en la clase, si es de esta persona lo dice su ficha, no la lista: hasta leerla no se puede quitar. Lo leído y
 * lo elegido son de ESTA persona y de esta vez.
 */
@Composable
private fun QuitarDeLaClase(
    attendee: ClassSessionAttendee,
    hayDinero: Boolean,
    isOnline: Boolean,
    loQuePago: suspend (String) -> Result<Reservation>,
    hayDedo: State<Boolean>,
    onDismiss: () -> Unit,
    onQuitar: (DestinoDelDeposito?) -> Unit,
) {
    var lectura by remember(attendee.id) { mutableStateOf<Result<Reservation>?>(null) }
    var elegido by remember(attendee.id) { mutableStateOf<DestinoDelDeposito?>(null) }
    var intento by remember(attendee.id) { mutableIntStateOf(0) }
    LaunchedEffect(attendee.id, hayDinero, intento) {
        if (!hayDinero) return@LaunchedEffect
        lectura = null
        lectura = loQuePago(attendee.id)
    }
    val r = lectura?.getOrNull()
    val dinero = depositoAlCancelar(r?.depositDecision, elegido)
    val sePuede = !hayDinero || r != null // al acabar de revisar, «Quitar» sube a donde estaba «Reintentar»
    val calma = rememberCalmaDeLaVentana(sePuede to r?.depositDecision, hayDedo) // toda la ventana, no sólo el botón (hz:0e9fdf20:D22)
    AvoqadoDialog(
        title = "¿Quitar a ${attendee.displayName} de la clase?",
        description = if (dinero.opciones.isEmpty()) "Se cancelará su reservación." else "Se cancela su reservación y no se puede deshacer.",
        onDismiss = onDismiss,
        enLaVentana = calma.modifier,
        actionButton = {
            PrimaryButton(
                "Quitar", onClick = { onQuitar(dinero.deposit) }, enabled = calma.quieta && sePuede && !dinero.falta, fullWidth = true,
            )
        },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            when {
                r != null -> DepositoAlCancelar(r, elegido, onElegir = { elegido = it }, enabled = true)
                !hayDinero -> {}
                lectura == null -> Text("Cargando…", style = MaterialTheme.typography.bodyMedium)
                else -> {
                    Text("No pudimos revisar si pagó en línea.", style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = { intento++ }, shape = RoundedCornerShape(50)) { Text("Reintentar") }
                    if (!isOnline) {
                        Text(
                            "Sin conexión: para quitar a alguien de la clase necesitas internet. Inténtalo cuando regrese.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

private const val CANCELADA = "Sesión cancelada"

/** [monto] null: no se pudo leer. */
private fun DevolucionesDeLaClase.deCuales(monto: String?): String {
    val cuales = if (count == 1) "una reserva pagada en línea." else "$count reservas pagadas en línea."
    return if (monto == null) "el dinero de $cuales" else if (count == 1) "$monto de $cuales" else "$monto en total de $cuales"
}

/** Antes de cancelarla. */
private fun cuantoSeDevuelve(d: DevolucionesDeLaClase): String {
    val monto = montoDelAnticipo(d.total)
    return (if (monto == null) "Se devuelve " else "Se devuelven ") + d.deCuales(monto)
}

/** Ya cancelada: sólo se sabe que se pidió, el banco pudo rechazar alguna. En cero, otra persona pudo cancelarla antes y sí van en camino. */
private fun comoVaLaDevolucion(d: DevolucionesDeLaClase): String =
    if (d.count == 0) "En esta cancelación no se pidió ninguna devolución: revisa cómo quedó cada reserva."
    else "Se pidió devolver " + d.deCuales(montoDelAnticipo(d.total))

/** hz:0e9fdf20:D4: no pregunta qué hacer con ese dinero: el que cancela es el negocio, y se devuelve. */
@Composable
private fun LoQueSeDevuelve(d: DevolucionesDeLaClase) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
        Text(cuantoSeDevuelve(d), style = MaterialTheme.typography.bodyMedium)
        if (d.noShowCount > 0) Text("Incluye a quien no se presentó, si su pago sigue sin decidir.", style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * hz:99e19f75:D3: su paquete no la cubrió, ya estaba en la clase o no se sabe si quedó. Sin la pestaña «Cobrar» (recepción), sólo «Entendido».
 *
 * hz:0e9fdf20:D22: sale mientras siguen picando «+» con la red lenta. En un teléfono el dedo cae en «Agregar otro lugar» (apartaba otro lugar y
 * descontaba otra clase) y en una tableta, afuera (la cerraba sin leerse). La ventana entera no oye ningún toque hasta que
 * pasa un segundo sin dedos encima ([CalmaDeLaVentana]). Atrás y Escape sí la cierran.
 */
@Composable
private fun VentanaAlInscribir(aviso: AlInscribir.Pregunta, puedeCobrar: Boolean, hayDedo: State<Boolean>, onBoton: (Boton) -> Unit, onCerrar: () -> Unit) {
    val sinCaja = aviso.principal.cobra && !puedeCobrar
    val principal = if (sinCaja) Boton("Entendido") else aviso.principal
    val calma = rememberCalmaDeLaVentana(aviso to sinCaja, hayDedo)
    AvoqadoDialog(
        title = aviso.titulo,
        description = aviso.texto,
        onDismiss = onCerrar,
        dismissOnClickOutside = false,
        enLaVentana = calma.modifier,
        actionButton = {
            Column(Modifier.fillMaxWidth()) {
                PrimaryButton(text = principal.texto, onClick = { onBoton(principal) }, enabled = calma.quieta, fullWidth = true)
                aviso.otro?.takeUnless { sinCaja }?.let { otro ->
                    TextButton(onClick = { onBoton(otro) }, enabled = calma.quieta, modifier = Modifier.fillMaxWidth()) { Text(otro.texto) }
                }
            }
        },
    ) {}
}

@Composable
private fun DetailsTab(session: ClassSession, zone: ZoneId, ocupada: Boolean, cancelando: Boolean, onCancel: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        InfoRow("Clase", session.title)
        InfoRow("Horario", formatRange(session, zone))
        InfoRow("Capacidad", "${session.capacity}")
        InfoRow("Personal", session.assignedStaff?.displayName ?: "Cualquiera")
        InfoRow("Notas", session.internalNotes ?: "Sin notas")
        if (session.status != ClassSessionStatus.CANCELLED) {
            Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
            TextButton(
                onClick = onCancel,
                enabled = !ocupada,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(if (cancelando) "Cancelando…" else "Cancelar sesión") }
        }
    }
}

@Composable
private fun AttendeesTab(
    session: ClassSession,
    zone: ZoneId,
    listaVieja: String?,
    onAdd: () -> Unit,
    onRemove: (ClassSessionAttendee) -> Unit,
    canUndo: (ClassSessionAttendee) -> Boolean,
    onUndo: (ClassSessionAttendee) -> Unit,
    online: Boolean,
    undoBusyId: String?,
    ocupada: Boolean,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        val cancelled = session.status == ClassSessionStatus.CANCELLED
        if (!cancelled) {
            item {
                val full = session.enrolled >= session.capacity
                PrimaryButton(
                    text = if (full) "Sesión llena" else "Agregar asistente",
                    onClick = onAdd,
                    enabled = !full,
                    isLoading = ocupada, // con la red lenta, un segundo toque se perdería callado
                    fullWidth = true,
                )
            }
        }
        listaVieja?.let { item { Nota(it) } }
        // Las «Completada» llegan aparte porque ya no ocupan cupo, pero también son de la clase (hz:2d212ea6:D7).
        val personas = session.reservations + session.completed
        items(personas, key = { it.id }) { attendee ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AvoqadoTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                Box(
                    modifier = Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Group, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(attendee.displayName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    ConQueEntro(attendee)
                    attendee.renglonDeContacto?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    attendee.status?.let { ReservationStatusBadge(it) }
                    UndoNoShowTexts.hhmm(attendee.arrivedAt, zone.id)?.let { Nota(it) }
                }
                if (!cancelled && attendee.status != ReservationStatus.COMPLETED) {
                    Icon(
                        Icons.Filled.DeleteOutline,
                        contentDescription = "Eliminar",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.clickable(enabled = !ocupada) { onRemove(attendee) },
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (session.moreCompleted > 0) item { Nota(UndoNoShowTexts.more(session.moreCompleted)) }
        if (personas.any { it.access?.kind == "NONE" }) {
            item {
                Nota(
                    "«Sin pago registrado»: su reserva no tiene un paquete ni un cobro ligado. Si le descontaste la clase a mano desde " +
                        "su paquete, aquí no se ve.",
                )
            }
        }
        // D4: quienes quedaron como «No se presentó», debajo de los asistentes y sin contar en el cupo. «Sí llegó» se
        // ofrece aunque la clase ya haya pasado; la falta de un pase sólo se etiqueta (se corrige desde su app).
        if (session.noShows.isNotEmpty()) {
            item {
                Text(
                    UndoNoShowTexts.NO_SHOW,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = AvoqadoTheme.spacing.lg),
                )
            }
            items(session.noShows, key = { "no-show-${it.id}" }) { noShow ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(UndoNoShowTexts.shortName(noShow.customer, noShow.guestName), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        if (noShow.access?.kind != "NONE") ConQueEntro(noShow)
                        Text(UndoNoShowTexts.NO_SHOW, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (noShow.aggregatorBooking != null) {
                        Text(
                            UndoNoShowTexts.PASS,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = AvoqadoTheme.spacing.xxs),
                        )
                    } else if (canUndo(noShow)) {
                        OutlinedButton(
                            onClick = { onUndo(noShow) },
                            enabled = online && undoBusyId == null && !ocupada,
                            shape = RoundedCornerShape(50),
                        ) { Text(if (undoBusyId == noShow.id) "…" else UndoNoShowTexts.BUTTON) }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            if (session.moreNoShows > 0) {
                item {
                    Text(UndoNoShowTexts.more(session.moreNoShows), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (!online && session.noShows.any(canUndo)) {
                item { Text(UndoNoShowTexts.OFFLINE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

/** Con [key]: si la lista se acomoda con el dedo ya puesto, el renglón sigue siendo de la misma persona (hz:99e19f75:D12). */
@Composable
internal fun RenglonesParaInscribir(clientes: List<Customer>, onInscribir: (Customer) -> Unit, onInscribirYCobrar: ((Customer) -> Unit)?) {
    clientes.forEach { customer ->
        key(customer.id) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                Text(customer.fullName, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                // Solo inscribir (reserva el lugar, no cobra)
                Icon(Icons.Filled.Add, contentDescription = "Solo inscribir", modifier = Modifier.clickable { onInscribir(customer) })
                // Inscribir y cobrar (reserva + siembra carrito + va a la caja)
                if (onInscribirYCobrar != null) {
                    Icon(
                        Icons.Filled.Payments,
                        contentDescription = "Inscribir y cobrar",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { onInscribirYCobrar(customer) },
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun Nota(texto: String) = Text(texto, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Nada si el SERVIDOR es anterior y no lo manda. */
@Composable
private fun ConQueEntro(persona: ClassSessionAttendee) {
    persona.access?.texto(persona.partySize)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun AddAttendeeSheet(
    viewModel: ClassSessionDetailViewModel,
    buscador: CustomersViewModel,
    puedeCobrar: Boolean,
    hayDedo: State<Boolean>,
    onDone: () -> Unit,
) {
    val customers by viewModel.customers.collectAsStateWithLifecycle()
    val encontrados by buscador.customers.collectAsStateWithLifecycle()
    val session by viewModel.session.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        viewModel.cargarClientesSiFaltan()
        buscador.buscarEnSelector("")
    }
    // Cap "Lugares" at the seats actually left; the server still re-checks.
    val available = session?.let { (it.capacity - it.enrolled).coerceAtLeast(1) } ?: 1
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var guestName by remember { mutableStateOf("") }
    var guestPhone by remember { mutableStateOf("") }
    var guestEmail by remember { mutableStateOf("") }
    var partySize by remember { mutableIntStateOf(1) }
    var usarPaquete by remember { mutableStateOf(true) }
    if (partySize > available) partySize = available
    // hz:99e19f75:D12: lo escrito lo busca el SERVIDOR en todo el negocio; `customers` son sólo los 50 más nuevos.
    val filtered = if (query.isBlank()) customers.take(8) else encontrados
    val sePuedeElegir = sePuedeElegir(buscador, filtered)

    // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
    // a su ventana, asi que el ajuste va en el contenido. Se desliza: con el teclado abierto en una tablet acostada, el buscador quedaba atrás.
    Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(bottom = AvoqadoTheme.spacing.xxl)) {
        Text(
            "Agregar asistente",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
        )
        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Cliente existente") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Invitado") })
        }

        LugaresYPaquete(
            lugares = partySize, disponibles = available, onLugares = { partySize = it },
            usarPaquete = usarPaquete.takeIf { tab == 0 && session?.acceptsPackages == true }, onUsarPaquete = { usarPaquete = it },
            hayDedo = hayDedo,
        )

        if (tab == 0) {
            Column(Modifier.padding(AvoqadoTheme.spacing.lg)) {
                SearchPillField(query = query, onQueryChange = { query = it; buscador.buscarEnSelector(it) }, placeholder = "Buscar cliente", modifier = Modifier.fillMaxWidth())
                EstadoDeLaBusqueda(buscador, query, Modifier.padding(top = AvoqadoTheme.spacing.xs))
                Spacer(Modifier.height(AvoqadoTheme.spacing.md))
                RenglonesParaInscribir(
                    clientes = filtered,
                    onInscribir = { customer ->
                        if (sePuedeElegir) {
                            viewModel.addCustomer(customer, partySize, usarPaquete)
                            onDone()
                        }
                    },
                    // El VM dispara la navegación a la caja.
                    onInscribirYCobrar = if (puedeCobrar) {
                        { customer ->
                            if (sePuedeElegir) {
                                viewModel.addCustomerAndCharge(customer, partySize, usarPaquete)
                                onDone()
                            }
                        }
                    } else {
                        null
                    },
                )
            }
        } else {
            Column(
                Modifier.padding(AvoqadoTheme.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                OutlinedTextField(guestName, { guestName = it }, label = { Text("Nombre*") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(guestPhone, { guestPhone = it }, label = { Text("Teléfono") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(guestEmail, { guestEmail = it }, label = { Text("Email") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                if (puedeCobrar) {
                    PrimaryButton(
                        text = "Inscribir y cobrar",
                        onClick = {
                            viewModel.addGuestAndCharge(guestName, guestPhone, guestEmail, partySize)
                            onDone()
                        },
                        enabled = guestName.isNotBlank(),
                        fullWidth = true,
                    )
                }
                TextButton(
                    onClick = {
                        viewModel.addGuest(guestName, guestPhone, guestEmail, partySize)
                        onDone()
                    },
                    enabled = guestName.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Solo inscribir")
                }
            }
        }
    }
}

/**
 * Salen donde estaba «Agregar asistente»: el segundo toque apagaba «Usar su paquete» o pedía otro lugar sin que se notara (hz:0e9fdf20:D22). Sólo
 * ellos esperan: elegir a la clienta sigue igual de rápido. [usarPaquete] null: no se ofrece.
 */
@Composable
internal fun LugaresYPaquete(
    lugares: Int,
    disponibles: Int,
    onLugares: (Int) -> Unit,
    usarPaquete: Boolean?,
    onUsarPaquete: (Boolean) -> Unit,
    hayDedo: State<Boolean>,
) {
    val calma = rememberCalmaDeLaVentana(Unit, hayDedo)
    Column(calma.modifier) {
        // Shared "Lugares" stepper — applies to whichever attendee is added.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Lugares", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            FilterChip(selected = false, onClick = { if (lugares > 1) onLugares(lugares - 1) }, enabled = calma.quieta, label = { Text("–") })
            Text(
                "$lugares",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.md),
            )
            FilterChip(selected = false, onClick = { if (lugares < disponibles) onLugares(lugares + 1) }, enabled = calma.quieta, label = { Text("+") })
        }
        // hz:99e19f75:D3: prendido siempre al abrir; se apaga para una clase de cortesía o si prefiere pagar ésta y guardar su paquete.
        if (usarPaquete != null) {
            Row(
                // El renglón entero: tocar el texto y que el interruptor no se mueva descontaría una clase que no querían usar.
                modifier = Modifier.fillMaxWidth()
                    .toggleable(usarPaquete, enabled = calma.quieta, role = Role.Switch, onValueChange = onUsarPaquete)
                    .padding(horizontal = AvoqadoTheme.spacing.lg),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Usar su paquete", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Switch(checked = usarPaquete, onCheckedChange = null, enabled = calma.quieta)
            }
        }
    }
}

@Composable
fun ClassSessionEditScreen(
    onClose: () -> Unit,
    viewModel: ClassSessionDetailViewModel = hiltViewModel(),
) {
    val session by viewModel.session.collectAsStateWithLifecycle()
    val staff by viewModel.staff.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val aviso by viewModel.aviso.collectAsStateWithLifecycle()
    var capacity by remember(session?.id) { mutableStateOf(session?.capacity ?: 1) }
    var selectedStaffId by remember(session?.id) { mutableStateOf(session?.assignedStaffId) }
    var selectedStaffName by remember(session?.id) { mutableStateOf(session?.assignedStaff?.displayName) }
    var notes by remember(session?.id) { mutableStateOf(session?.internalNotes.orEmpty()) }
    var success by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(message) {
        message?.onSuccess { success = it }
    }

    // «Guardar» sale donde estaba «Editar»: sin nada cambiado, el segundo toque guardaba y cerraba la edición (hz:0e9fdf20:D22).
    val cambio = session?.let { capacity != it.capacity || selectedStaffId != it.assignedStaffId || notes != it.internalNotes.orEmpty() } == true
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AvoqadoFullscreenHeader(
                title = "Editar clase",
                onNav = onClose,
                primaryActionText = "Guardar",
                onPrimaryAction = { viewModel.update(capacity, selectedStaffId, notes) },
                primaryActionEnabled = cambio,
                showDivider = true,
            )
        },
    ) { padding ->
        val s = session
        if (s == null) {
            // D3: sin la clase, nada que editar: «Cargando clase...» o el fallo con «Reintentar».
            CargandoOAviso(aviso, onReintentar = viewModel::reintentar, modifier = Modifier.padding(padding))
        } else Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            InfoRow("Clase", s.title)
            InfoRow("Fecha y hora", formatRange(s, viewModel.zone))
            Text("Capacidad", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(selected = false, onClick = { capacity = (capacity - 1).coerceAtLeast(session?.enrolled ?: 1) }, label = { Text("-") })
                Text("$capacity plazas", style = MaterialTheme.typography.titleMedium)
                FilterChip(selected = false, onClick = { capacity++ }, label = { Text("+") })
            }
            Text("Personal", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                FilterChip(selected = selectedStaffId == null, onClick = { selectedStaffId = null; selectedStaffName = null }, label = { Text("Cualquiera") })
            }
            staff.forEach { member ->
                FilterChip(
                    selected = selectedStaffId == member.id,
                    onClick = { selectedStaffId = member.id; selectedStaffName = member.fullName },
                    label = { Text(member.fullName) },
                )
            }
            OutlinedTextField(notes, { notes = it }, label = { Text("Notas internas") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
        }
    }

    success?.let {
        AvoqadoSuccessToast(message = it, onDismiss = { success = null; onClose() })
    }
}

/** D3: sin clase en pantalla, «Cargando clase...» o, si la lectura falló, el motivo con «Reintentar»; nunca se queda girando. */
@Composable
private fun CargandoOAviso(aviso: ClassSessionDetailViewModel.Aviso?, onReintentar: () -> Unit, modifier: Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (aviso == null) {
            Text("Cargando clase...")
        } else {
            AvisoDeLecturaFallida(
                fallo = aviso.fallo,
                textos = TextosDeLecturaFallida(
                    titulo = if (aviso.fallo == FalloDeLectura.SIN_RED) "Sin conexión" else "No se pudo cargar la clase",
                    texto = aviso.texto,
                ),
                onReintentar = onReintentar,
            )
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Column {
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

private fun formatRange(session: ClassSession, zone: ZoneId): String {
    val start = VenueTimeZone.at(ZonedDateTime.parse(session.startsAt).toInstant(), zone.id)
    val end = VenueTimeZone.at(ZonedDateTime.parse(session.endsAt).toInstant(), zone.id)
    val date = start.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale("es"))).replaceFirstChar { it.uppercase() }
    return "$date · ${start.format(TIME)}-${end.format(TIME)}"
}

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
