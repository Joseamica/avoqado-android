package com.avoqado.pos.customers.presentation

import androidx.activity.compose.BackHandler
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.designsystem.components.AvoqadoDropdownMenu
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.domain.tituloSinResultados
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import java.util.Locale
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.Repeat

// MARK: - Entry Point

@Composable
fun CustomersScreen(
    isTablet: Boolean,
    onDismiss: () -> Unit,
    viewModel: CustomersViewModel = hiltViewModel(),
) {
    // El texto del buscador vive AQUÍ, arriba de los dos layouts: si el ancho cruza el corte tablet/teléfono el layout
    // nace de nuevo y, si el texto viviera en él, la caja vería el buscador en blanco con la lista todavía filtrada.
    // Nace vacío cada vez que se abre la pantalla, igual que el ViewModel en `abrirLista()`: el ViewModel sobrevive
    // entre aperturas, así que un texto sembrado de su `query` enseñaría la búsqueda anterior sobre los recientes.
    var searchText by remember { mutableStateOf("") }

    // El texto vive en Compose (el teclado no se desfasa); QUÉ lista se ve lo decide el ViewModel.
    val buscar: (String) -> Unit = { texto ->
        searchText = texto
        viewModel.onQueryChange(texto)
    }

    LaunchedEffect(Unit) {
        viewModel.abrirLista()
    }

    // Quien no puede editar y el PIN de gerente está apagado: por qué no y qué hacer (nunca un botón que no hace nada).
    val avisoSinPermiso by viewModel.avisoSinPermiso.collectAsState()
    avisoSinPermiso?.let { aviso ->
        AvoqadoDialog(
            title = "No puedes editar clientes",
            onDismiss = viewModel::cerrarAvisoSinPermiso,
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = viewModel::cerrarAvisoSinPermiso, fullWidth = true)
            },
        ) {
            Text(text = aviso, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (isTablet) {
        TabletCustomersLayout(
            viewModel = viewModel,
            searchText = searchText,
            onSearchTextChange = buscar,
            onDismiss = onDismiss,
        )
    } else {
        PhoneCustomersLayout(
            viewModel = viewModel,
            searchText = searchText,
            onSearchTextChange = buscar,
            onDismiss = onDismiss,
        )
    }
}

// MARK: - Tablet Layout (Split View)

@Composable
private fun TabletCustomersLayout(
    viewModel: CustomersViewModel,
    searchText: String,
    onSearchTextChange: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val customers by viewModel.customers.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val avisoDeGuardados by viewModel.avisoDeGuardados.collectAsState()
    val avisoDeMas by viewModel.avisoDeMasResultados.collectAsState()
    val estado = estadoDeLaListaDeClientes(cargando = isLoading, hayClientes = customers.isNotEmpty(), texto = searchText)
    var selectedCustomer by remember { mutableStateOf<Customer?>(null) }
    val clienteEliminado by viewModel.clienteEliminado.collectAsState()
    LaunchedEffect(clienteEliminado) { if (clienteEliminado != null && selectedCustomer?.id == clienteEliminado) selectedCustomer = null }
    var showMenu by remember { mutableStateOf(false) }
    var showCreateCustomer by viewModel::formularioAbierto
    // El alta que pidió el formulario abierto: misma persistencia que su bandera, y se borra al abrir otro (Codex apps r5).
    var altaDelFormulario by viewModel::altaDelFormulario
    val clienteEnEdicion by viewModel.clienteEnEdicion.collectAsState()
    var clienteActualizado by viewModel::clienteActualizado

    // «Atrás» del aparato hace lo que la flecha (o la X) de lo que se ve (hz:94a235df:D10). Va antes de los formularios: el suyo gana.
    BackHandler { if (showCreateCustomer) viewModel.cerrarFormulario() else onDismiss() }

    // Edit Customer overlay
    clienteEnEdicion?.let { cliente ->
        EditCustomerView(
            viewModel = viewModel,
            cliente = cliente,
            onGuardado = { actualizado ->
                selectedCustomer = actualizado
                clienteActualizado = true
            },
            onBack = viewModel::cerrarEdicion,
        )
        return
    }
    if (clienteActualizado) AvoqadoSuccessToast(message = "¡Cliente actualizado!", onDismiss = { clienteActualizado = false })

    // Create Customer overlay
    if (showCreateCustomer) {
        CreateCustomerView(
            viewModel = viewModel,
            initialPhone = null,
            initialName = null,
            onCustomerCreated = { customer ->
                viewModel.cerrarFormulario()
                selectedCustomer = customer
            },
            onBack = { viewModel.cerrarFormulario() },
            borrador = viewModel.borrador,
            alta = altaDelFormulario,
            onAlta = { altaDelFormulario = it },
        )
        return
    }

    Row(modifier = Modifier.fillMaxSize()) {
        // Left Panel (~380dp) - Customer List
        Column(
            modifier = Modifier
                .width(380.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surface),
        ) {
            // Header: CircleBackButton + "Clientes" title + "..." menu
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

                Spacer(modifier = Modifier.weight(1f))

                Text(
                    text = "Clientes",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                Spacer(modifier = Modifier.weight(1f))

                // "..." menu button
                Box {
                    IconButton(onClick = { showMenu = true }) {
                        Icon(
                            Icons.Filled.MoreVert,
                            contentDescription = "Opciones",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    AvoqadoDropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false },
                    ) {
                        if (viewModel.canManageCustomers) {
                            DropdownMenuItem(
                                text = { Text("Crear cliente") },
                                onClick = {
                                    showMenu = false
                                    altaDelFormulario = null
                                    showCreateCustomer = true
                                },
                            )
                        }
                        // "Actualizar" existe también para que el menú NUNCA quede
                        // vacío: "Crear cliente" está detrás de un permiso, así que a
                        // un mesero el botón "..." le abría la nada y parecía roto.
                        // iOS ya lo tenía; esto es la paridad que faltaba.
                        DropdownMenuItem(
                            text = { Text("Actualizar") },
                            onClick = {
                                showMenu = false
                                viewModel.fetchCustomers()
                            },
                        )
                    }
                }
            }

            // Search bar: relleno gris, igual que Pedidos (`OrderSearchBar`). Era el único buscador con contorno (revisión
            // visual del 30-oct, en iOS y aquí).
            TextField(
                value = searchText,
                onValueChange = { onSearchTextChange(it) },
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
                            modifier = Modifier.clickable { onSearchTextChange("") },
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // La búsqueda va en camino (en WiFi malo tarda): también encima de una lista ya a la vista.
            BarraDeCargaDeClientes(cargando = estado.barraDeCarga)

            // Sin red o con el servidor fallando, la lista sale de lo guardado en la tablet: se dice.
            avisoDeGuardados?.let { aviso ->
                AvisoSinRedDeClientes(
                    texto = aviso,
                    modifier = Modifier.padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.sm,
                    ),
                )
            }
            // «2 de 120: escribe más para afinar» (auditoría A #10): hay más clientes con ese texto de los que se ven.
            avisoDeMas?.let { aviso ->
                Text(
                    text = aviso,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.xs),
                )
            }

            // Customer list
            when (estado.contenido) {
                ContenidoDeLaLista.CARGANDO -> {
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
                            text = "Cargando clientes...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                ContenidoDeLaLista.SIN_RESULTADOS -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = tituloSinResultados(avisoDeGuardados),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }

                ContenidoDeLaLista.LISTA -> {
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(customers, key = { it.id }) { customer ->
                            CustomerListRow(
                                customer = customer,
                                isSelected = customer.id == selectedCustomer?.id,
                                onClick = { selectedCustomer = customer },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }

        // Vertical divider between panels
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Right Panel - Detail or Empty State
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surface),
        ) {
            if (selectedCustomer != null) {
                CustomerDetailPanel(
                    customer = selectedCustomer!!,
                    onEditar = { viewModel.onEditarTocado(selectedCustomer!!) },
                )
            } else {
                CustomerEmptyState()
            }
        }
    }
}

// MARK: - Phone Layout

@Composable
private fun PhoneCustomersLayout(
    viewModel: CustomersViewModel,
    searchText: String,
    onSearchTextChange: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val customers by viewModel.customers.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val avisoDeGuardados by viewModel.avisoDeGuardados.collectAsState()
    val avisoDeMas by viewModel.avisoDeMasResultados.collectAsState()
    val estado = estadoDeLaListaDeClientes(cargando = isLoading, hayClientes = customers.isNotEmpty(), texto = searchText)
    var selectedCustomer by remember { mutableStateOf<Customer?>(null) }
    val clienteEliminado by viewModel.clienteEliminado.collectAsState()
    LaunchedEffect(clienteEliminado) { if (clienteEliminado != null && selectedCustomer?.id == clienteEliminado) selectedCustomer = null }
    var showMenu by remember { mutableStateOf(false) }
    var showCreateCustomer by viewModel::formularioAbierto
    // El alta que pidió el formulario abierto: misma persistencia que su bandera, y se borra al abrir otro (Codex apps r5).
    var altaDelFormulario by viewModel::altaDelFormulario
    val clienteEnEdicion by viewModel.clienteEnEdicion.collectAsState()
    var clienteActualizado by viewModel::clienteActualizado

    // «Atrás» del aparato hace lo que la flecha (o la X) de lo que se ve (hz:94a235df:D10). Va antes de los formularios: el suyo gana.
    BackHandler {
        when {
            showCreateCustomer -> viewModel.cerrarFormulario()
            selectedCustomer != null -> selectedCustomer = null
            else -> onDismiss()
        }
    }

    // Edit Customer overlay
    clienteEnEdicion?.let { cliente ->
        EditCustomerView(
            viewModel = viewModel,
            cliente = cliente,
            onGuardado = { actualizado ->
                selectedCustomer = actualizado
                clienteActualizado = true
            },
            onBack = viewModel::cerrarEdicion,
        )
        return
    }
    if (clienteActualizado) AvoqadoSuccessToast(message = "¡Cliente actualizado!", onDismiss = { clienteActualizado = false })

    // Create Customer overlay
    if (showCreateCustomer) {
        CreateCustomerView(
            viewModel = viewModel,
            initialPhone = null,
            initialName = null,
            onCustomerCreated = { customer ->
                viewModel.cerrarFormulario()
                selectedCustomer = customer
            },
            onBack = { viewModel.cerrarFormulario() },
            borrador = viewModel.borrador,
            alta = altaDelFormulario,
            onAlta = { altaDelFormulario = it },
        )
        return
    }

    // If a customer is selected, show detail
    if (selectedCustomer != null) {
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
                CircleBackButton(onClick = { selectedCustomer = null })
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                Text(
                    text = selectedCustomer!!.fullName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            CustomerDetailPanel(
                customer = selectedCustomer!!,
                onEditar = { viewModel.onEditarTocado(selectedCustomer!!) },
            )
        }
        return
    }

    // Customer list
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

            Spacer(modifier = Modifier.weight(1f))

            Text(
                text = "Clientes",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(modifier = Modifier.weight(1f))

            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(
                        Icons.Filled.MoreVert,
                        contentDescription = "Opciones",
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                AvoqadoDropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                ) {
                    if (viewModel.canManageCustomers) {
                        DropdownMenuItem(
                            text = { Text("Crear cliente") },
                            onClick = {
                                altaDelFormulario = null
                                showMenu = false
                                showCreateCustomer = true
                            },
                        )
                    }
                }
            }
        }

        // Search bar: relleno gris, igual que en tableta y que Pedidos (Codex r1 #4: el teléfono seguía con contorno).
        TextField(
            value = searchText,
            onValueChange = { onSearchTextChange(it) },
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
                        modifier = Modifier.clickable { onSearchTextChange("") },
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // La búsqueda va en camino (en WiFi malo tarda): también encima de una lista ya a la vista.
        BarraDeCargaDeClientes(cargando = estado.barraDeCarga)

        // Sin red o con el servidor fallando, la lista sale de lo guardado en la tablet: se dice.
        avisoDeGuardados?.let { aviso ->
            AvisoSinRedDeClientes(
                texto = aviso,
                modifier = Modifier.padding(
                    horizontal = AvoqadoTheme.spacing.lg,
                    vertical = AvoqadoTheme.spacing.sm,
                ),
            )
        }
        // «2 de 120: escribe más para afinar» (auditoría A #10): hay más clientes con ese texto de los que se ven.
        avisoDeMas?.let { aviso ->
            Text(
                text = aviso,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.xs),
            )
        }

        // Customer list content
        when (estado.contenido) {
            ContenidoDeLaLista.CARGANDO -> {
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
                        text = "Cargando clientes...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            ContenidoDeLaLista.SIN_RESULTADOS -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = tituloSinResultados(avisoDeGuardados),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            ContenidoDeLaLista.LISTA -> {
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(customers, key = { it.id }) { customer ->
                        CustomerListRow(
                            customer = customer,
                            isSelected = false,
                            onClick = { selectedCustomer = customer },
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}

// MARK: - Customer List Row (Square style)

@Composable
private fun CustomerListRow(
    customer: Customer,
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
        // Circle avatar with initials (36dp, gray background)
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = customer.initials,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        // Name + contact info
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = customer.fullName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val contactLine = buildContactLine(customer)
            if (contactLine != null) {
                Text(
                    text = contactLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AvisoDeNombreRepetido(customer)
        }
    }
}

// MARK: - Customer Detail Panel

@Composable
private fun CustomerDetailPanel(
    customer: Customer,
    onEditar: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(AvoqadoTheme.spacing.xl),
    ) {
        // Header: Large avatar + name + edit button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            // Large avatar
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = customer.initials,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.lg))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = customer.fullName,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (customer.createdAt != null) {
                    Text(
                        text = "Cliente desde ${formatDate(customer.createdAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Siempre visible (founder, 26-oct): quien no es gerente+ teclea el PIN de un gerente al tocarlo.
            OutlinedButton(onClick = onEditar, shape = RoundedCornerShape(50)) {
                Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xs))
                Text("Editar", style = MaterialTheme.typography.labelLarge)
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        // Contact section
        DetailSectionCard(title = "Contacto") {
            val telefono = customer.telefonoVisible
            val correo = customer.correoVisible
            if (telefono != null) {
                DetailRow(
                    icon = Icons.Filled.Phone,
                    label = "Teléfono",
                    value = telefono,
                    oculto = customer.phone == null,
                )
            }
            if (telefono != null && correo != null) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.padding(start = 48.dp),
                )
            }
            if (correo != null) {
                DetailRow(
                    icon = Icons.Filled.Email,
                    label = "Correo",
                    value = correo,
                    oculto = customer.email == null,
                )
            }
            if (telefono == null && correo == null) {
                Text(
                    text = "Sin información de contacto",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
                )
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        // Saldo a favor (A4): sólo si el cliente tiene sobre; sin él no se pinta nada, ni «$0.00».
        lineaSaldoAFavorDeLaFicha(customer)?.let { linea ->
            // O-4 (A5): el renglón ya dice «Saldo a favor: $X»; sin título encima que lo repita.
            DetailSectionCard(title = null) {
                Text(
                    text = linea,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
                )
            }
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
        }

        // Activity section
        DetailSectionCard(title = "Actividad") {
            DetailRow(
                icon = Icons.Filled.Repeat,
                label = "Visitas totales",
                value = "${customer.totalVisits ?: 0}",
            )
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(start = 48.dp),
            )
            // Total gastado: es el dato duro del cliente y no estaba a la vista.
            DetailRow(
                icon = Icons.Filled.Payments,
                label = "Total gastado",
                value = formatMoney(customer.totalSpent ?: 0.0),
            )
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.padding(start = 48.dp),
            )
            DetailRow(
                icon = Icons.Filled.TrendingUp,
                label = "Gasto promedio",
                value = formatMoney(customer.averageOrderValue ?: 0.0),
            )
            if (customer.lastVisit != null) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.padding(start = 48.dp),
                )
                DetailRow(
                    icon = Icons.Filled.Person,
                    label = "Última visita",
                    value = formatDate(customer.lastVisit),
                )
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        // Tarjeta de sellos (ajuste a mano; online-only)
        CustomerStampsSection(customerId = customer.id)

        // Prepaid credit packs / memberships (sell in person + redeem)
        CustomerCreditsSection(customer = customer)
    }
}

// MARK: - Empty State

@Composable
private fun CustomerEmptyState() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Person icon in a rounded square background
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Person,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        Text(
            text = "Selecciona un cliente",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

// MARK: - Detail Section Card

@Composable
private fun DetailSectionCard(
    title: String?,
    content: @Composable () -> Unit,
) {
    if (title != null) Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
    ) {
        content()
    }
}

// MARK: - Detail Row

@Composable
private fun DetailRow(
    icon: ImageVector,
    label: String,
    value: String,
    /** El dato existe pero esta persona no lo ve: en gris. */
    oculto: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = if (oculto) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

// MARK: - Helpers

/**
 * Builds a contact line like "phone | email" for the list row
 */
private fun buildContactLine(customer: Customer): String? {
    return listOfNotNull(customer.telefonoVisible, customer.correoVisible).joinToString(" | ").ifEmpty { null }
}

/**
 * Formats an ISO date string to a short display format in the active venue's timezone.
 */
private fun formatDate(isoDate: String?): String {
    if (isoDate.isNullOrBlank()) return ""
    val zoned = com.avoqado.pos.core.util.VenueDateTimeFormatter.parseIso(isoDate)
        ?.let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
    return zoned?.format(
        java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"),
    ) ?: isoDate.take(10)
}
