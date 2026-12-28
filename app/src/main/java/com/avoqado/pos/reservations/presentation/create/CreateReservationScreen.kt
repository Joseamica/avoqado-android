package com.avoqado.pos.reservations.presentation.create

import androidx.compose.foundation.clickable
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.avoqado.pos.designsystem.components.AvoqadoFullscreenHeader
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.domain.CreateReservationDraft
import com.avoqado.pos.reservations.domain.MesasOcupadas
import com.avoqado.pos.reservations.domain.avisoDeLaMesa
import com.avoqado.pos.reservations.domain.loQueFaltaSaber
import com.avoqado.pos.reservations.presentation.create.sections.CustomerSection
import com.avoqado.pos.reservations.presentation.create.sections.GuestFields
import com.avoqado.pos.reservations.presentation.create.sections.DateTimeSection
import com.avoqado.pos.reservations.presentation.create.sections.DetailsSection
import com.avoqado.pos.reservations.presentation.create.sections.ServiceSection
import com.avoqado.pos.reservations.presentation.detail.LA_CLASE_SE_CAMBIA_EN_EL_PANEL
import com.avoqado.pos.reservations.presentation.detail.PEDIR_ANTICIPO
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import kotlinx.coroutines.launch
import java.time.format.DateTimeFormatter
import java.util.Locale
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

/**
 * Square-style summary form: four tappable rows (Cliente, Servicio, Fecha y hora,
 * Detalles), each opens a [ModalBottomSheet] with the actual picker.
 *
 * Replaces the previous 1-pager that stacked all four pickers inline — that
 * design hid the structure of the form and read as just "a long customer list".
 *
 * Cliente and Servicio sheets auto-close the moment the user picks something.
 * Fecha y hora and Detalles sheets stay open (user dismisses with X) since they
 * accept multiple coordinated edits (date + time, party size + table + staff +
 * notes).
 */
@Composable
fun CreateReservationScreen(
    onClose: () -> Unit,
    /** hz:fa9494ad:D9: «Ver la cita» de «Puede que esta cita ya exista» abre la ficha de esa cita en lugar de este formulario. */
    onOpenReservation: (String) -> Unit,
    viewModel: CreateReservationViewModel = hiltViewModel(),
) {
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    val isSubmitting by viewModel.isSubmitting.collectAsStateWithLifecycle()
    val result by viewModel.result.collectAsStateWithLifecycle()
    val isEditing by viewModel.isEditing.collectAsStateWithLifecycle()
    val staffAware by viewModel.staffAware.collectAsStateWithLifecycle()
    val eligibleStaffAvailable by viewModel.eligibleStaffAvailable.collectAsStateWithLifecycle()
    val requiresSlotReselection by viewModel.requiresSlotReselection.collectAsStateWithLifecycle()
    val overCapacityConfirmation by viewModel.overCapacityConfirmation.collectAsStateWithLifecycle()
    val citaDuplicada by viewModel.citaDuplicada.collectAsStateWithLifecycle()
    val editLoaded by viewModel.editLoaded.collectAsStateWithLifecycle()
    val editLoadError by viewModel.editLoadError.collectAsStateWithLifecycle()
    val tables by viewModel.tables.collectAsStateWithLifecycle()
    val mesasOcupadas by viewModel.mesasOcupadas.collectAsStateWithLifecycle()
    val servicioOpcional by viewModel.servicioOpcional.collectAsStateWithLifecycle()
    val horaOcupada by viewModel.avisoDeHora.collectAsStateWithLifecycle()
    val sinComprobar by viewModel.horasSinComprobar.collectAsStateWithLifecycle()
    val falloLaLista by viewModel.slotLoadError.collectAsStateWithLifecycle()
    // «Revisando…» sale sólo dentro de las hojas: aquí movería los renglones en cada cambio.
    val avisoDeHora = horaOcupada ?: sinComprobar.takeIf { falloLaLista != null }
    val editandoClase by viewModel.editandoClase.collectAsStateWithLifecycle()
    val ofreceAnticipo by viewModel.ofreceAnticipo.collectAsStateWithLifecycle()
    val pedirAnticipo by viewModel.pedirAnticipo.collectAsStateWithLifecycle()

    var showSuccess by remember { mutableStateOf(false) }
    var submitError by remember { mutableStateOf<String?>(null) }
    // D6: sin red, o sin saber si se guardó, es un aviso con su propio título; el de error («No se pudo guardar») haría creer
    // que falló algo que pudo haber entrado.
    var aviso by remember { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(result) {
        result?.onSuccess { showSuccess = true }
        // Failure branch was silently dropped: the button just re-enabled
        // and nothing happened (fields ARE preserved in the VM's draft).
        result?.onFailure { error ->
            if (error is com.avoqado.pos.reservations.data.ReservationRepository.AvisoNeutro) {
                val titulo = when {
                    error is com.avoqado.pos.reservations.data.ReservationRepository.LlaveYaUsadaException -> "Revisa la agenda"
                    error !is com.avoqado.pos.reservations.data.ReservationRepository.UnknownOutcomeException -> "Sin conexión"
                    isEditing -> "No sabemos si se guardó"
                    else -> NO_SABEMOS_SI_SE_CREO
                }
                aviso = titulo to error.message.orEmpty()
            } else {
                submitError = com.avoqado.pos.core.data.network.ServerErrorText.humanize(
                    error.message,
                    "No se pudo guardar la ${viewModel.cosa}. Intenta de nuevo.",
                )
            }
        }
    }

    var activeSheet by remember { mutableStateOf<CreateSheet?>(null) }

    val title = "${if (isEditing) "Editar" else "Crear"} ${viewModel.cosa}"
    val actionLabel = when {
        isSubmitting -> com.avoqado.pos.reservations.presentation.detail.GUARDANDO
        isEditing -> "Guardar"
        else -> "Crear"
    }
    val staffAwareAppointment = staffAware && draft.productType == "APPOINTMENTS_SERVICE"
    val falta = draft.loQueFalta(servicioOpcional, viewModel.cosa)
    val canSubmit = falta == null && (
        isEditing || (!requiresSlotReselection && (!staffAwareAppointment || eligibleStaffAvailable))
    )

    // D6 · Codex A3 #6: mientras dice «Guardando…» no se cierra (cerrarlo y volver a capturar es otra llave: otra cita). El
    // envío tiene su tope, así que la espera es corta.
    androidx.activity.compose.BackHandler(enabled = isSubmitting) {}
    // Tampoco con la barra de abajo: tocar «Calendario» quitaba el formulario y no se sabía cómo terminó. Si no se supo, hasta leer
    // el aviso: un «Ver» de un pedido en línea espera a «Entendido» en vez de taparlo.
    val noSeSale = isSubmitting ||
        result?.exceptionOrNull() is com.avoqado.pos.reservations.data.ReservationRepository.UnknownOutcomeException
    DisposableEffect(noSeSale) {
        PantallaDelPos.guardandoAlta.value = noSeSale
        onDispose { PantallaDelPos.guardandoAlta.value = false }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AvoqadoFullscreenHeader(
                title = title,
                onNav = onClose,
                navEnabled = !isSubmitting,
                primaryActionText = actionLabel,
                onPrimaryAction = { viewModel.submit() },
                // `result == null`: con un resultado sin leer no sale otro envío; «Entendido» borraría el del segundo (hz:dfe25992:D27).
                primaryActionEnabled = canSubmit && !isSubmitting && result == null && editLoaded,
                showDivider = true,
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))

            // Por qué "Crear" está apagado. Sin esto el botón se ve muerto y nada en
            // pantalla lo conecta con los renglones que faltan por llenar.
            if (!isEditing && !isSubmitting && falta != null) {
                Text(
                    text = falta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg),
                )
            }

            // D6 · A: al editar, sin la reserva leída no se pintan renglones vacíos (el D6 original): se dice por qué.
            if (!editLoaded) {
                Text(
                    text = editLoadError ?: "Cargando la ${viewModel.cosa}…",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg),
                )
                if (editLoadError != null) {
                    PrimaryButton(
                        text = "Reintentar",
                        onClick = viewModel::retryEditLoad,
                        modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg),
                    )
                }
            } else {
                PickerRow(
                    sectionLabel = "Cliente",
                    icon = Icons.Filled.Person,
                    primaryText = customerSummary(draft),
                    placeholder = if (isEditing) "Sin nombre" else "Seleccionar cliente",
                    secondaryText = customerSubtitle(draft),
                    // hz:01434b10:D5: como en Square, el cliente de una reserva guardada no se cambia: de él son su paquete, su anticipo y la
                    // liga que ya le llegó. Los datos de un invitado sí se corrigen.
                    enabled = !isSubmitting && !(isEditing && draft.customerId != null),
                    hint = when {
                        !isEditing -> null
                        draft.customerId != null -> "Para cambiar de cliente, cancela esta ${viewModel.cosa} y agenda otra."
                        draft.guestName.isNullOrBlank() -> "Escribe el nombre para poder guardar."
                        else -> null
                    },
                    onClick = { activeSheet = CreateSheet.CUSTOMER },
                )

                PickerRow(
                    sectionLabel = if (servicioOpcional) "Servicio (opcional)" else "Servicio",
                    icon = Icons.Filled.Inventory2,
                    primaryText = draft.productName,
                    placeholder = "Seleccionar servicio",
                    secondaryText = draft.durationMinutes?.takeIf { draft.productName != null }?.let { "$it min" },
                    enabled = !editandoClase && !isSubmitting,
                    onClick = { activeSheet = CreateSheet.SERVICE },
                )

                PickerRow(
                    sectionLabel = "Fecha y hora",
                    icon = Icons.Filled.Schedule,
                    primaryText = dateTimeSummary(draft),
                    placeholder = dateTimeSummary(draft),
                    enabled = !isEditing && !isSubmitting,
                    hint = when {
                        editandoClase -> LA_CLASE_SE_CAMBIA_EN_EL_PANEL
                        isEditing -> "Para cambiar fecha u hora usa «Reagendar»"
                        else -> avisoDeHora
                    },
                    onClick = { activeSheet = CreateSheet.DATE_TIME },
                )

                PickerRow(
                    sectionLabel = "Detalles",
                    icon = Icons.Filled.Tune,
                    primaryText = detailsSummary(draft),
                    placeholder = detailsSummary(draft),
                    secondaryText = detailsSecondary(draft),
                    // Codex A5 #7: mientras dice «Guardando…» todo el formulario va apagado (la relectura de una duda lo reemplaza).
                    enabled = !isSubmitting,
                    // También aquí: la hora se puede cambiar después de haber elegido mesa.
                    hint = listOfNotNull(
                        avisoDeLaMesa(tables, mesasOcupadas, draft.partySize, draft.tableId),
                        loQueFaltaSaber(mesasOcupadas).takeIf { draft.tableId != null && mesasOcupadas == MesasOcupadas.NoSeSabe },
                        avisoDeHora.takeIf { isEditing },
                    ).joinToString(" ").ifEmpty { null },
                    onClick = { activeSheet = CreateSheet.DETAILS },
                )

                // hz:0e9fdf20:D23
                if (ofreceAnticipo) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(pedirAnticipo, enabled = !isSubmitting, role = Role.Switch, onValueChange = viewModel::ponerPedirAnticipo)
                            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(PEDIR_ANTICIPO, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Al crear la ${viewModel.cosa} escribes cuánto. El cliente lo paga en línea.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = pedirAnticipo, onCheckedChange = null, enabled = !isSubmitting)
                    }
                }
            }

            Spacer(Modifier.height(AvoqadoTheme.spacing.xxl))
        }
    }

    activeSheet?.let { which ->
        PickerSheet(
            title = which.title,
            onDismiss = { activeSheet = null },
        ) { close ->
            when (which) {
                CreateSheet.CUSTOMER -> if (isEditing) {
                    // Se desliza: con el teclado abierto, «Correo» queda abajo.
                    Column(Modifier.verticalScroll(rememberScrollState())) { GuestFields(viewModel) }
                } else {
                    CustomerSection(viewModel, onCustomerPicked = close)
                }
                CreateSheet.SERVICE -> ServiceSection(viewModel, onServicePicked = close)
                CreateSheet.DATE_TIME -> DateTimeSection(viewModel)
                CreateSheet.DETAILS -> DetailsSection(viewModel)
            }
        }
    }

    // D6 · B (Codex A2 #5): cerrar el aviso deja el formulario con todo lo escrito. Un segundo «Crear» del mismo formulario lleva
    // la misma llave: el SERVIDOR no hace otro folio.
    val leido = {
        aviso = null
        submitError = null
        viewModel.resultadoLeido()
    }
    aviso?.let { (titulo, texto) ->
        AvoqadoDialog(
            title = titulo,
            description = texto,
            onDismiss = leido,
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = leido)
            },
            content = {},
        )
    }

    if (submitError != null) {
        AvoqadoDialog(
            title = "No se pudo guardar",
            description = submitError ?: "",
            onDismiss = leido,
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = leido)
            },
            content = {},
        )
    }

    if (overCapacityConfirmation != null) {
        AvoqadoDialog(
            title = "Horario lleno",
            description = overCapacityConfirmation,
            onDismiss = viewModel::dismissOverCapacityConfirmation,
            actionButton = {
                PrimaryButton(
                    text = "Sobre-agendar",
                    onClick = viewModel::confirmOverCapacity,
                    isLoading = isSubmitting,
                )
            },
            content = {
                Text(
                    text = "El profesionista y los demás conflictos duros seguirán protegidos.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
    }

    citaDuplicada?.let { aviso ->
        AvoqadoDialog(
            title = "Puede que esta ${viewModel.cosa} ya exista",
            description = aviso.texto,
            onDismiss = viewModel::descartarCitaDuplicada,
            actionButton = {
                PrimaryButton(
                    text = "Ver la ${viewModel.cosa}",
                    onClick = { viewModel.verCitaExistente(onOpenReservation) },
                    isLoading = isSubmitting,
                    fullWidth = true,
                )
            },
            content = {
                OutlinedButton(
                    onClick = viewModel::crearOtra,
                    modifier = Modifier.fillMaxWidth().height(AvoqadoTheme.dimensions.buttonLarge),
                    shape = RoundedCornerShape(50),
                    enabled = !isSubmitting,
                ) { Text("Crear otra", style = MaterialTheme.typography.titleMedium) }
            },
        )
    }

    if (showSuccess) {
        AvoqadoSuccessToast(
            message = "¡${viewModel.cosa.replaceFirstChar { it.uppercase() }} ${if (isEditing) "actualizada" else "creada"}!",
            onDismiss = {
                showSuccess = false
                viewModel.fichaParaPedirAnticipo()?.let(onOpenReservation) ?: onClose()
            },
        )
    }
}

private const val NO_SABEMOS_SI_SE_CREO = "No sabemos si se creó"

private enum class CreateSheet(val title: String) {
    CUSTOMER("Cliente"),
    SERVICE("Servicio"),
    DATE_TIME("Fecha y hora"),
    DETAILS("Detalles"),
}

@Composable
private fun PickerRow(
    sectionLabel: String,
    icon: ImageVector,
    primaryText: String?,
    placeholder: String,
    secondaryText: String? = null,
    enabled: Boolean = true,
    hint: String? = null,
    onClick: () -> Unit,
) {
    val isSet = primaryText != null && primaryText.isNotBlank()

    Column(modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg)) {
        Text(
            text = sectionLabel.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.8.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .let { if (enabled) it.clickable(onClick = onClick) else it },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.md,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isSet) primaryText!! else placeholder,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (isSet) FontWeight.Medium else FontWeight.Normal,
                        color = if (isSet) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                    )
                    secondaryText?.takeIf { it.isNotBlank() }?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                if (enabled) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        hint?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PickerSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable (close: () -> Unit) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    val close: () -> Unit = {
        scope.launch {
            sheetState.hide()
        }.invokeOnCompletion {
            if (!sheetState.isVisible) onDismiss()
        }
    }

    AvoqadoModalBottomSheet(
        conXPropia = true,
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = null,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(
            modifier = Modifier.fillMaxHeight(0.95f),
        ) {
            AvoqadoFullscreenHeader(
                title = title,
                onNav = close,
                showDivider = true,
            )
            // Sections own their own scroll (LazyColumn), so no wrapper here.
            Box(modifier = Modifier.fillMaxSize()) {
                content(close)
            }
        }
    }
}

// region — summaries

private fun customerSummary(draft: CreateReservationDraft): String? = when {
    draft.isGuest -> draft.guestName?.takeIf { it.isNotBlank() }
    else -> draft.customerName
}

private fun customerSubtitle(draft: CreateReservationDraft): String? {
    if (draft.isGuest) {
        return listOfNotNull(
            "Invitado",
            draft.guestPhone?.takeIf { it.isNotBlank() },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
    }
    return null
}

private fun dateTimeSummary(draft: CreateReservationDraft): String {
    val dateLabel = draft.date
        .format(DateTimeFormatter.ofPattern("EEE d 'de' MMM", Locale("es")))
        .replaceFirstChar { it.uppercase() }
    val timeLabel = draft.time.format(DateTimeFormatter.ofPattern("HH:mm"))
    return "$dateLabel · $timeLabel"
}

private fun detailsSummary(draft: CreateReservationDraft): String {
    val party = if (draft.partySize == 1) "1 persona" else "${draft.partySize} personas"
    return party
}

private fun detailsSecondary(draft: CreateReservationDraft): String? {
    val parts = buildList {
        draft.tableNumber?.let { add(etiquetaDeMesa(it)) }
        draft.assignedStaffName?.let { add(it) }
        if (!draft.specialRequests.isNullOrBlank() || !draft.internalNotes.isNullOrBlank()) {
            add("Con notas")
        }
    }
    return parts.joinToString(" · ").takeIf { it.isNotBlank() }
}

// endregion
