package com.avoqado.pos.estimates.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.designsystem.components.AvisoDeLecturaFallida
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.estimates.data.ListaPorPaginas
import com.avoqado.pos.estimates.data.PresupuestoSinConfirmar
import com.avoqado.pos.designsystem.components.TextosDeLecturaFallida
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.estimates.data.model.Estimate
import com.avoqado.pos.estimates.data.model.EstimateStatus
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.transactions.presentation.SubirAlInicioDeLaLista

// MARK: - Entry Point

@Composable
fun EstimatesScreen(
    isTablet: Boolean,
    onDismiss: () -> Unit,
    viewModel: EstimatesViewModel = hiltViewModel(),
) {
    // Cada vez que se abre: sólo se pedía la primera, y «Sin conexión» o una lista vieja se quedaban al volver la red.
    val sesion by viewModel.generacionDeSesion.collectAsState()
    LaunchedEffect(sesion) { viewModel.refresh() }
    DisposableEffect(Unit) { onDispose { viewModel.updateSearch("") } } // al volver a abrir se ven todos

    val falloAlCrear by viewModel.falloAlCrear.collectAsState()
    falloAlCrear?.let { fallo ->
        AvoqadoDialog(
            title = if (fallo is PresupuestoSinConfirmar) "No se pudo confirmar" else "No se pudo crear",
            description = fallo.message.orEmpty(),
            onDismiss = viewModel::cerrarFalloAlCrear,
            actionButton = { PrimaryButton(text = "Entendido", onClick = viewModel::cerrarFalloAlCrear) },
            content = {},
        )
    }

    if (isTablet) {
        TabletEstimatesLayout(
            viewModel = viewModel,
            onDismiss = onDismiss,
        )
    } else {
        PhoneEstimatesLayout(
            viewModel = viewModel,
            onDismiss = onDismiss,
        )
    }
}

// MARK: - Tablet Layout (Split View)

@Composable
private fun TabletEstimatesLayout(
    viewModel: EstimatesViewModel,
    onDismiss: () -> Unit,
) {
    val lista by viewModel.lista.collectAsState()
    val busqueda by viewModel.busqueda.collectAsState()
    val searchText by viewModel.searchQuery.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val falloDeCarga by viewModel.falloDeCarga.collectAsState()
    var selectedEstimate by remember { mutableStateOf<Estimate?>(null) }
    var showCreateSheet by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(errorMessage) {
        errorMessage?.let {
            snackbarHostState.showSnackbar(it)
        }
    }

    val vista = remember(searchText, lista, busqueda) { vistaDePresupuestos(lista, busqueda, searchText) }
    val estimates = vista.estimates
    val buscando = searchText.isNotBlank()
    val fallo = falloDeCarga.takeIf { lista.estimates.isEmpty() && estimates.isEmpty() }
    val creados by viewModel.creados.collectAsState()
    val posicion = posicionDeLaLista(vista, creados) // aquí arriba: en el teléfono, al volver de uno la lista sigue donde iba

    Box(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxSize()) {
            // Left Panel (~380dp) - Estimate List
            Column(
                modifier = Modifier
                    .width(380.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surface),
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AvoqadoTheme.spacing.lg,
                            vertical = AvoqadoTheme.spacing.md,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircleBackButton(onClick = onDismiss)
                    Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

                    Text(
                        text = "Presupuestos",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )

                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .background(
                                color = MaterialTheme.colorScheme.primary,
                                shape = RoundedCornerShape(50),
                            )
                            .clickable { showCreateSheet = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = "Crear presupuesto",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                // Search bar
                TextField(
                    value = searchText,
                    onValueChange = viewModel::updateSearch,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AvoqadoTheme.spacing.lg)
                        .padding(bottom = AvoqadoTheme.spacing.md),
                    placeholder = { Text("Buscar") },
                    leadingIcon = {
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    trailingIcon = {
                        if (searchText.isNotEmpty()) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "Limpiar",
                                modifier = Modifier.clickable { viewModel.updateSearch("") },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    singleLine = true,
                    // Relleno gris, como los demás buscadores: éste era el único con contorno (revisión visual, 30-oct).
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                AvisoDeListaVieja(
                    visible = !buscando && estimates.isNotEmpty(), fallo = falloDeCarga, isLoading = isLoading, onReintentar = viewModel::refresh,
                )
                ResumenDeLaLista(vista, onReintentar = viewModel::buscarOtraVez)

                // Estimate list
                when {
                    estimates.isEmpty() && (if (buscando) vista.buscando else isLoading) -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            AvoqadoBrandLoader(size = 72.dp)
                            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                            Text(
                                text = if (buscando) "Buscando…" else "Cargando presupuestos...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    estimates.isEmpty() -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                // Sin haberlos cargado no se dice que no hay (hz:00e03653:D16); el porqué y «Reintentar», a la derecha.
                                text = when {
                                    buscando && vista.falloAlBuscar != null -> "No se pudo buscar en todos"
                                    buscando -> "No se encontraron presupuestos"
                                    fallo != null -> "Presupuestos sin cargar"
                                    else -> "No hay presupuestos"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            // En tableta la invitación y el botón viven SÓLO en el panel derecho: repetirlos en los
                            // dos lados se veía doble (iPad, 31-oct; igual en iOS).
                        }
                    }

                    else -> {
                        LazyColumn(modifier = Modifier.weight(1f), state = posicion) {
                            items(estimates, key = { it.id }) { estimate ->
                                if (estimate.id == estimates.last().id) PedirLaSiguiente(vista.paginas, viewModel::cargarMas)
                                EstimateListRow(
                                    estimate = estimate,
                                    isSelected = estimate.id == selectedEstimate?.id,
                                    onClick = { selectedEstimate = estimate },
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                            siguientePagina(vista.paginas, viewModel::cargarMas)
                        }
                    }
                }
            }

            // Vertical divider
            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Right Panel - Detail or Empty State
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surface),
            ) {
                if (selectedEstimate != null) {
                    EstimateDetailView(estimate = selectedEstimate!!)
                } else if (fallo != null && !isLoading) {
                    PresupuestosSinCargar(fallo, onReintentar = viewModel::refresh)
                } else if (!(isLoading && lista.estimates.isEmpty() && estimates.isEmpty())) {
                    // Si hay presupuestos (aunque la búsqueda no encuentre), «Selecciona uno»; si no hay ninguno, la
                    // invitación con su botón. Antes decía «Crea tu primer presupuesto» al buscar algo que no estaba.
                    EstimateEmptyState(
                        hayPresupuestos = lista.estimates.isNotEmpty() || estimates.isNotEmpty(),
                        onCreate = { showCreateSheet = true },
                    )
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    // Create sheet
    if (showCreateSheet) {
        CreateEstimateSheet(
            viewModel = viewModel,
            onDismiss = { showCreateSheet = false },
        )
    }
}

// MARK: - Phone Layout

@Composable
private fun PhoneEstimatesLayout(
    viewModel: EstimatesViewModel,
    onDismiss: () -> Unit,
) {
    val lista by viewModel.lista.collectAsState()
    val busqueda by viewModel.busqueda.collectAsState()
    val searchText by viewModel.searchQuery.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val falloDeCarga by viewModel.falloDeCarga.collectAsState()
    var selectedEstimate by remember { mutableStateOf<Estimate?>(null) }
    var showCreateSheet by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(errorMessage) {
        errorMessage?.let {
            snackbarHostState.showSnackbar(it)
        }
    }

    val vista = remember(searchText, lista, busqueda) { vistaDePresupuestos(lista, busqueda, searchText) }
    val estimates = vista.estimates
    val buscando = searchText.isNotBlank()
    val fallo = falloDeCarga.takeIf { lista.estimates.isEmpty() && estimates.isEmpty() }
    val creados by viewModel.creados.collectAsState()
    val posicion = posicionDeLaLista(vista, creados) // aquí arriba: en el teléfono, al volver de uno la lista sigue donde iba

    // If an estimate is selected, show detail
    if (selectedEstimate != null) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleBackButton(onClick = { selectedEstimate = null })
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                Text(
                    text = selectedEstimate!!.displayNumber,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            EstimateDetailView(estimate = selectedEstimate!!)
        }
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface),
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleBackButton(onClick = onDismiss)
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                Text(
                    text = "Presupuestos",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(
                            color = MaterialTheme.colorScheme.primary,
                            shape = RoundedCornerShape(50),
                        )
                        .clickable { showCreateSheet = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = "Crear presupuesto",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Search bar
            TextField(
                value = searchText,
                onValueChange = viewModel::updateSearch,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AvoqadoTheme.spacing.lg)
                    .padding(bottom = AvoqadoTheme.spacing.md),
                placeholder = { Text("Buscar") },
                leadingIcon = {
                    Icon(
                        Icons.Filled.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingIcon = {
                    if (searchText.isNotEmpty()) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "Limpiar",
                            modifier = Modifier.clickable { viewModel.updateSearch("") },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                singleLine = true,
                // Relleno gris, como los demás buscadores: éste era el único con contorno (revisión visual, 30-oct).
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            AvisoDeListaVieja(
                visible = !buscando && estimates.isNotEmpty(), fallo = falloDeCarga, isLoading = isLoading, onReintentar = viewModel::refresh,
            )
            ResumenDeLaLista(vista, onReintentar = viewModel::buscarOtraVez)

            // List content
            when {
                estimates.isEmpty() && (if (buscando) vista.buscando else isLoading) -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        AvoqadoBrandLoader(size = 72.dp)
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                        Text(
                            text = if (buscando) "Buscando…" else "Cargando presupuestos...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                fallo != null && !buscando -> Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    PresupuestosSinCargar(fallo, onReintentar = viewModel::refresh)
                }

                estimates.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = when {
                                buscando && vista.falloAlBuscar != null -> "No se pudo buscar en todos"
                                buscando -> "No se encontraron presupuestos"
                                else -> "Sin presupuestos"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }

                else -> {
                    LazyColumn(modifier = Modifier.weight(1f), state = posicion) {
                        items(estimates, key = { it.id }) { estimate ->
                            if (estimate.id == estimates.last().id) PedirLaSiguiente(vista.paginas, viewModel::cargarMas)
                            EstimateListRow(
                                estimate = estimate,
                                isSelected = false,
                                onClick = { selectedEstimate = estimate },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        siguientePagina(vista.paginas, viewModel::cargarMas)
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    // Create sheet
    if (showCreateSheet) {
        CreateEstimateSheet(
            viewModel = viewModel,
            onDismiss = { showCreateSheet = false },
        )
    }
}

// MARK: - Estimate List Row

@Composable
private fun EstimateListRow(
    estimate: Estimate,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val backgroundColor = if (isSelected) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(backgroundColor)
            .clickable(onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            ) {
                Text(
                    text = estimate.nombreDelCliente ?: "Sin cliente",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                StatusBadge(status = estimate.estimateStatus)
            }
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
            Text(
                text = "${estimate.displayNumber} · ${estimate.displayDate}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Text(
            text = estimate.displayTotal,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

// MARK: - Status Badge

@Composable
private fun StatusBadge(status: EstimateStatus) {
    val (bgColor, textColor) = when (status) {
        EstimateStatus.DRAFT, EstimateStatus.CANCELLED, EstimateStatus.OTRO ->
            MaterialTheme.colorScheme.surfaceContainerHigh to MaterialTheme.colorScheme.onSurfaceVariant
        EstimateStatus.SENT -> Color(0xFF2196F3).copy(alpha = 0.12f) to Color(0xFF1565C0)
        EstimateStatus.ACCEPTED -> Color(0xFF4CAF50).copy(alpha = 0.12f) to Color(0xFF2E7D32)
        EstimateStatus.REJECTED -> Color(0xFFF44336).copy(alpha = 0.12f) to Color(0xFFC62828)
        EstimateStatus.EXPIRED -> Color(0xFFFF9800).copy(alpha = 0.12f) to Color(0xFFE65100)
        EstimateStatus.CONVERTED -> Color(0xFF9C27B0).copy(alpha = 0.12f) to Color(0xFF6A1B9A)
    }

    Text(
        text = status.label,
        style = MaterialTheme.typography.labelSmall,
        color = textColor,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .background(bgColor, RoundedCornerShape(50))
            .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = AvoqadoTheme.spacing.xxs),
    )
}

// MARK: - Sin cargar

@Composable
private fun AvisoDeListaVieja(visible: Boolean, fallo: FalloDeLectura?, isLoading: Boolean, onReintentar: () -> Unit) {
    if (!visible || (fallo == null && !isLoading)) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (isLoading) "Actualizando…" else "No se pudo actualizar: puede faltar algún presupuesto.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (!isLoading) TextButton(onClick = onReintentar) { Text("Reintentar") }
    }
}

/**
 * Al buscar otra cosa o al crear uno se empieza desde arriba: si no, la lista se quedaba a la mitad y el recién creado no se veía. Uno que llega
 * de otro aparato sólo la sube si ya estaba arriba, como en Ventas y Cuentas.
 */
@Composable
private fun posicionDeLaLista(vista: VistaDePresupuestos, creados: Int): LazyListState {
    val posicion = rememberLazyListState()
    LaunchedEffect(vista.paginas.texto, creados) { posicion.scrollToItem(0) }
    SubirAlInicioDeLaLista(posicion, primeraLlave = vista.estimates.firstOrNull()?.id)
    return posicion
}

/** Cuántos hay, o hasta dónde se pudo buscar (hz:0ee8cafa:D4). */
@Composable
private fun ResumenDeLaLista(vista: VistaDePresupuestos, onReintentar: () -> Unit) {
    val resumen = vista.resumen ?: return
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = resumen,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (vista.falloAlBuscar != null) TextButton(onClick = onReintentar) { Text("Reintentar") }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

/**
 * Va en el último presupuesto, como en Cuentas: al llegar a él se pide la página que sigue, y en cuanto llega deja de ser el último. Puesto en
 * el «cargando» de abajo, cada página pedía la otra y se bajaban todas en cadena.
 */
@Composable
private fun PedirLaSiguiente(paginas: ListaPorPaginas, onCargarMas: () -> Unit) {
    if (!paginas.hayMas || paginas.falloAlCargarMas) return
    // `lectura` también es llave: si la lista se volvió a leer a media carga, esa página se tiró y hay que pedirla otra vez.
    LaunchedEffect(paginas.texto, paginas.pagina, paginas.lectura) { onCargarMas() }
}

/** Debajo del último: «cargando», o que no se pudo y «Reintentar». */
private fun LazyListScope.siguientePagina(paginas: ListaPorPaginas, onCargarMas: () -> Unit) {
    if (!paginas.hayMas) return
    item(key = "siguiente_pagina") {
        if (paginas.falloAlCargarMas) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "No se pudieron cargar más presupuestos",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCargarMas) { Text("Reintentar") }
            }
        } else {
            Box(modifier = Modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.lg), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
            }
        }
    }
}

@Composable
private fun PresupuestosSinCargar(fallo: FalloDeLectura, onReintentar: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
        AvisoDeLecturaFallida(
            fallo = fallo,
            textos = when (fallo) {
                FalloDeLectura.SIN_RED -> TextosDeLecturaFallida(
                    "Sin conexión", "No se pudieron cargar los presupuestos. Toca «Reintentar» cuando vuelva la conexión.")
                FalloDeLectura.SERVIDOR -> TextosDeLecturaFallida(
                    "No se pudieron cargar los presupuestos", "El servidor no respondió bien. Toca «Reintentar» en un momento.")
            },
            onReintentar = onReintentar,
        )
    }
}

// MARK: - Empty State

/**
 * @param hayPresupuestos si la lista de al lado tiene algo que seleccionar.
 *   Sin esto pedía "Selecciona un presupuesto" con la lista VACÍA — mandaba a
 *   elegir algo que no existe.
 */
@Composable
private fun EstimateEmptyState(hayPresupuestos: Boolean, onCreate: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Description,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        Text(
            text = if (hayPresupuestos) "Selecciona un presupuesto" else "Crea tu primer presupuesto",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (!hayPresupuestos) {
            // Un estado vacío que pide una acción trae el botón de esa acción (mismo texto que iOS).
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            Text(
                text = "Los presupuestos te permiten enviar cotizaciones a tus clientes antes de realizar una venta",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 300.dp),
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
            PrimaryButton(text = "Nuevo presupuesto", onClick = onCreate)
        }
    }
}
