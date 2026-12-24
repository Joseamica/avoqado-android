package com.avoqado.pos.areatickets.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.repeatOnLifecycle
import com.avoqado.pos.areatickets.data.AreaTicketLine
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.scanner.BarcodeScannerView

/**
 * Qué tiene que entregar el empleado, en sus términos: producto y CUÁNTO.
 *
 * La lista mostraba sólo el nombre del producto y el importe, así que tres
 * vales de jamón de 0.1, 0.435 y 1.5 kg se veían casi idénticos y había que
 * despejar el peso dividiendo entre el precio por kilo. El peso es la
 * instrucción de trabajo de esta pantalla, no un detalle.
 */
internal fun areaTicketLinesSummary(lines: List<AreaTicketLine>): String =
    lines.joinToString("  •  ") { line ->
        val weight = line.weightKg?.takeIf { it.isNotBlank() }
        when {
            weight != null -> "${line.productNameSnapshot} · $weight kg"
            line.quantity != "1" -> "${line.productNameSnapshot} × ${line.quantity}"
            else -> line.productNameSnapshot
        }
    }

@Composable
fun AreaTicketDeliveryScreen(
    onDismiss: () -> Unit,
    viewModel: AreaTicketOperationsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    var scanning by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refresh(loadPendingDelivery = true)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AvoqadoTheme.spacing.lg),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            ) {
                CircleBackButton(onClick = onDismiss)
                Column(modifier = Modifier.weight(1f)) {
                    Text("Entregas por área", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        state.settings?.terminal?.fulfillmentArea?.name ?: "Terminal de entrega",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (state.canScanDeliveryReceipt) {
                    PrimaryButton(
                        text = "Escanear pagado",
                        onClick = { scanning = true },
                    )
                }
            }

            when {
                state.loading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                !state.deliveryWorkspace -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(AvoqadoTheme.spacing.xl),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "Esta terminal no está asignada para entregar vales. Configúrala desde Dashboard → Vales por área.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                state.pending.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            "No hay productos pagados pendientes de entrega.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(AvoqadoTheme.spacing.lg),
                        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                    ) {
                        items(state.pending, key = { it.id }) { ticket ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
                                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                "Vale ${ticket.code}",
                                                style = MaterialTheme.typography.titleMedium,
                                            )
                                            Text(
                                                areaTicketLinesSummary(ticket.lines),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                        }
                                        Text(
                                            ticket.total.toBigDecimalOrNull()?.let { formatMoney(it.toDouble()) } ?: "$${ticket.total}",
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                    }
                                    if (state.canConfirmDeliveryWithPaper) {
                                        Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
                                        PrimaryButton(
                                            text = "Revisé el papel y entregué",
                                            onClick = { viewModel.deliverWithPaper(ticket.id) },
                                            fullWidth = true,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (scanning && state.canScanDeliveryReceipt) {
            val alEscanear: (String) -> Unit = escanear@{ code ->
                // Cámara y pistola pueden leer el mismo comprobante casi a la vez: sólo el primero entrega.
                if (!scanning) return@escanear
                scanning = false
                viewModel.deliverByReceiptCode(code)
            }
            // La pistola (USB/Bluetooth) y el lector integrado de Sunmi entregan por `LectorHidBus`, no
            // por el campo: sin escucharlo aquí su código se perdía (sólo Cobrar escuchaba). Sólo con
            // esta pantalla RESUMED: al cambiar de pestaña conviviría ~700 ms con Cobrar (Codex d2 #1).
            val ciclo = androidx.lifecycle.compose.LocalLifecycleOwner.current
            LaunchedEffect(ciclo) {
                ciclo.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                    viewModel.codigosEscaneados.collect { alEscanear(it) }
                }
            }
            BarcodeScannerView(
                onBarcodeScanned = alEscanear,
                lectorIntegrado = remember { com.avoqado.pos.pos.data.LectorIntegradoSunmi.hay() },
                onDismiss = { scanning = false },
                cameraHint = "Apunta la cámara al código del comprobante pagado",
                manualTitle = "Escanea o escribe el comprobante pagado",
                manualLabel = "Código del comprobante pagado",
                actionText = "Comprobar pago",
            )
        }

        state.message?.let { message ->
            AvoqadoSuccessToast(
                message = message,
                onDismiss = viewModel::dismissMessage,
            )
        }

        state.error?.let { message ->
            AvoqadoDialog(
                title = "No se pudo completar",
                description = message,
                onDismiss = viewModel::dismissFeedback,
                actionButton = {
                    PrimaryButton(
                        text = "Entendido",
                        onClick = viewModel::dismissFeedback,
                        fullWidth = true,
                    )
                },
            ) {}
        }

        if (state.submitting) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.28f)),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        }
    }
}
