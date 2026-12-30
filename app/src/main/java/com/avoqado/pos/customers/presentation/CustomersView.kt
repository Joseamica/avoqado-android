package com.avoqado.pos.customers.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.domain.ActionVisibility
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.domain.esAvisoSoloPorNombre
import com.avoqado.pos.customers.domain.tituloSinResultados
import com.avoqado.pos.designsystem.components.CloseButton
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

@Composable
fun CustomersView(
    viewModel: CustomersViewModel,
    onCustomerSelected: (Customer) -> Unit,
    onDismiss: () -> Unit,
    onCreateCustomer: (searchText: String) -> Unit,
    canCreateCustomer: Boolean = true,
    /**
     * hz:a3cf9914:D28: cómo sale «Crear». Con candado (`LOCKED`) pide el PIN de un gerente al tocar y, con él, abre el formulario.
     * Sólo Transacciones, Devolución a saldo y Cambio lo pasan; las demás siguen con [canCreateCustomer].
     */
    crearCliente: ActionVisibility = if (canCreateCustomer) ActionVisibility.ALLOWED else ActionVisibility.HIDDEN,
) {
    val customers by viewModel.customers.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val avisoDeGuardados by viewModel.avisoDeGuardados.collectAsState()
    val avisoDeMas by viewModel.avisoDeMasResultados.collectAsState()
    var searchText by remember { mutableStateOf("") }
    val estado = estadoDeLaListaDeClientes(cargando = isLoading, hayClientes = customers.isNotEmpty(), texto = searchText)

    // El texto vive en Compose (el teclado no se desfasa); QUÉ lista se ve lo decide el ViewModel.
    fun buscar(texto: String) {
        searchText = texto
        viewModel.onQueryChange(texto)
    }

    // Cada vez que se abre: texto vacío y los recientes. El ViewModel puede venir de la pantalla anfitriona
    // (Checkout lo conserva entre aperturas) y no debe arrastrar la búsqueda anterior.
    LaunchedEffect(Unit) {
        viewModel.abrirLista()
    }
    // La lista se cierra con el teclado del PIN a la vista: se retira (una apertura ya dada sigue con su formulario).
    DisposableEffect(Unit) { onDispose { viewModel.cancelarEspera() } }

    val puedeCrear = crearCliente != ActionVisibility.HIDDEN
    val conCandado = crearCliente == ActionVisibility.LOCKED
    fun crear() {
        if (conCandado) {
            viewModel.abrirAltaConPin { onCreateCustomer(searchText) }
        } else {
            viewModel.cerrarAlta()
            onCreateCustomer(searchText)
        }
    }

    val configuration = LocalConfiguration.current
    val adaptive = AvoqadoTheme.adaptive
    val lowDensityTabletFallback = configuration.densityDpi in 1..220 &&
        adaptive.sizeClass != AvoqadoAdaptiveSizeClass.Compact &&
        (!adaptive.isPortrait || configuration.screenWidthDp <= 900)
    val denseMode = adaptive.isAggressiveCompact || lowDensityTabletFallback

    val horizontalPadding = if (denseMode) AvoqadoTheme.spacing.lg else AvoqadoTheme.spacing.xl
    val sectionPadding = if (denseMode) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md
    val actionSlotWidth = if (denseMode) 132.dp else 148.dp
    val headerActionContainer = MaterialTheme.colorScheme.onSurface
    val headerActionContent = MaterialTheme.colorScheme.surface

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Clientes",
                textAlign = TextAlign.Center,
                fontWeight = FontWeight.SemiBold,
                style = if (denseMode) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CloseButton(onClick = onDismiss)
                Spacer(modifier = Modifier.weight(1f))

                Box(
                    modifier = Modifier.width(actionSlotWidth),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    if (puedeCrear) {
                        Button(
                            onClick = { crear() },
                            shape = RoundedCornerShape(50),
                            contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = headerActionContainer,
                                contentColor = headerActionContent,
                                disabledContainerColor = headerActionContainer.copy(alpha = 0.35f),
                                disabledContentColor = headerActionContent.copy(alpha = 0.75f),
                            ),
                        ) {
                            if (conCandado) {
                                Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xxs))
                            }
                            Text(
                                text = "Crear",
                                style = if (denseMode) {
                                    MaterialTheme.typography.titleSmall
                                } else {
                                    MaterialTheme.typography.titleMedium
                                },
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Spacer(modifier = Modifier.height(if (denseMode) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md))

        SearchPillField(
            query = searchText,
            onQueryChange = { buscar(it) },
            placeholder = "Buscar cliente",
            height = AvoqadoTheme.adaptive.listSearchFieldHeight,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = horizontalPadding),
        )

        // La búsqueda va en camino (en WiFi malo tarda): también encima de una lista ya a la vista.
        BarraDeCargaDeClientes(
            cargando = estado.barraDeCarga,
            modifier = Modifier
                .padding(horizontal = horizontalPadding)
                .padding(top = AvoqadoTheme.spacing.xs),
        )

        // Sin red o con el servidor fallando, la lista sale de lo guardado en la tablet: se dice.
        avisoDeGuardados?.let { aviso ->
            AvisoSinRedDeClientes(
                texto = aviso,
                modifier = Modifier
                    .padding(horizontal = horizontalPadding)
                    .padding(top = AvoqadoTheme.spacing.sm),
            )
        }

        // «2 de 120: escribe más para afinar» (auditoría A #10): hay más clientes con ese texto de los que se ven.
        avisoDeMas?.let { aviso ->
            Text(
                text = aviso,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = horizontalPadding)
                    .padding(top = AvoqadoTheme.spacing.sm),
            )
        }

        Spacer(modifier = Modifier.height(if (denseMode) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md))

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
                        .weight(1f)
                        .padding(horizontal = horizontalPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = tituloSinResultados(avisoDeGuardados),
                        style = if (denseMode) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    // El aviso ámbar ya dice por qué; ofrecer «Crear» aquí daría de alta otra vez a alguien que sí existe.
                    val soloPorNombre = esAvisoSoloPorNombre(avisoDeGuardados)
                    if (!soloPorNombre) {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                        Text(
                            text = if (puedeCrear) {
                                "Crea un nuevo cliente con esta información"
                            } else {
                                "No se encontraron resultados"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (puedeCrear && !soloPorNombre) {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                        Button(
                            onClick = { crear() },
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = headerActionContainer,
                                contentColor = headerActionContent,
                            ),
                        ) {
                            if (conCandado) {
                                Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xxs))
                            }
                            Text(
                                text = "Crear cliente",
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                    }
                }
            }

            ContenidoDeLaLista.LISTA -> {
                LazyColumn(modifier = Modifier.weight(1f)) {
                    // «Creados recientemente» sólo describe la lista SIN texto: con búsqueda son resultados.
                    if (customers.isNotEmpty() && searchText.isBlank()) {
                        item {
                            Text(
                                text = "Creados recientemente",
                                style = if (denseMode) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .padding(horizontal = horizontalPadding)
                                    .padding(vertical = sectionPadding),
                            )
                        }
                    }

                    items(customers, key = { it.id }) { customer ->
                        CustomerRow(
                            customer = customer,
                            denseMode = denseMode,
                            onClick = { onCustomerSelected(customer) },
                            horizontalPadding = horizontalPadding,
                        )
                    }
                }
            }
        }
    }
}

// MARK: - Customer Row

@Composable
private fun CustomerRow(
    customer: Customer,
    denseMode: Boolean,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
) {
    val adaptive = AvoqadoTheme.adaptive
    val avatarSize = if (denseMode) adaptive.listLeadingVisualSize else 44.dp
    val rowPadding = if (denseMode) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = rowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(avatarSize)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = customer.initials,
                style = if (denseMode) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        Spacer(modifier = Modifier.width(if (denseMode) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md))

        Column {
            Text(
                text = customer.fullName,
                style = if (denseMode) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            customer.displayContact?.let { contact ->
                Text(
                    text = contact,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AvisoDeNombreRepetido(customer)
        }
    }
}
