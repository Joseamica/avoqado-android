package com.avoqado.pos.inventory.presentation.purchaseorders

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.PurchaseOrderItem
import com.avoqado.pos.inventory.data.model.cantidadLegible
import com.avoqado.pos.inventory.data.model.textoDeLaFicha
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.inventory.presentation.LecturaDeLaFicha

// MARK: - Purchase Order Detail

@Composable
fun PurchaseOrderDetailView(
    order: PurchaseOrder,
    viewModel: InventoryViewModel,
    onBack: () -> Unit,
) {
    var showReceiveSheet by remember { mutableStateOf(false) }
    val isSaving by viewModel.isSaving.collectAsState()
    // Con una recepción en camino no se abre otra hoja: su respuesta es de la captura que la mandó (Codex r20 #1).
    val recibiendo by viewModel.recibiendo.collectAsState()
    val error by viewModel.errorMessage.collectAsState()
    val repetida by viewModel.recepcionRepetida.collectAsState()
    val veCostos = viewModel.veCostos
    val correoPorMandar by viewModel.correoPorMandar.collectAsState()
    val lectura by viewModel.lecturaDeLaFicha.collectAsState()

    // Receive stock bottom sheet
    if (showReceiveSheet) {
        ReceiveStockSheet(
            order = order,
            viewModel = viewModel,
            onDismiss = { showReceiveSheet = false },
        )
    } else if (correoPorMandar?.poId == order.id) {
        correoPorMandar?.let { c ->
            DialogoDelCorreo(c, onMandar = { viewModel.mandarCorreo() }, onCerrar = { viewModel.cerrarCorreo() })
        }
    } else if (repetida?.poId == order.id) {
        // La hoja se cerró a medio envío y el SERVIDOR contestó «¿Son otras?»: aquí ya no hay captura que confirmar, así que se dice
        // que la entrega NO se registró y cómo volver a capturarla (Codex r22 #2). Antes el rechazo llegaba sin aviso.
        AvisoDeLaFicha(
            titulo = "No se registró la entrega",
            texto = repetida?.texto.orEmpty() + "\n\n" + SI_SON_OTRAS_CAPTURA_DE_NUEVO,
            onCerrar = { viewModel.cerrarRepetida() },
        )
    } else if (error != null) {
        // Con la hoja cerrada, la respuesta se enseña aquí (hz:b269897f:D1, Codex r9 #5).
        AvisoDeLaFicha(titulo = "No se pudo completar", texto = error ?: "", onCerrar = { viewModel.clearErrorMessage() })
    }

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
            CircleBackButton(onClick = onBack)
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = order.supplierName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusBadge(status = order.status, label = order.statusDisplay)
                    // Sin nombre no se pinta: la palabra "por" colgando sola se lee
                    // como un texto a medio cargar. Visto en pantalla sobre una
                    // orden cuyo `createdById` venía vacío del server.
                    if (order.createdByName.isNotBlank()) {
                    Text(
                        text = "por ${order.createdByName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Info cards
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.lg),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            InfoCard(
                label = "Productos e insumos",
                value = "${order.items.size}",
                modifier = Modifier.weight(1f),
            )
            InfoCard(
                label = "Pedidos",
                value = cantidadLegible(order.totalItems),
                modifier = Modifier.weight(1f),
            )
            InfoCard(
                label = "Recibidos",
                value = cantidadLegible(order.totalReceived),
                modifier = Modifier.weight(1f),
            )
        }

        // Subtotal, IVA y total como los guardó el SERVIDOR (hz:99a60f18:D1). Una versión vieja no los trae: no se inventan.
        totalesDelServidor(order)?.takeIf { veCostos }?.let { t ->
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.lg)) {
                FilaDeTotal("Subtotal", t.subtotal)
                FilaDeTotal("IVA", t.iva)
                // Codex r8 #11: sin esta línea, subtotal + IVA no daba el total de una orden con comisión.
                if (t.comision > 0.0) FilaDeTotal("Comisión", t.comision)
                FilaDeTotal("Total", t.total, fuerte = true)
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            }
        }

        // hz:99a60f18:D1 (founder, «A»): el correo al proveedor es un paso aparte; aquí se ve cómo terminó el último y se manda otra vez.
        order.correoAlProveedor?.let { info ->
            LineaDelCorreo(
                info = info,
                // En borrador ya está «Enviar orden» abajo: su «Primero toca…» sobra.
                mostrarMotivo = order.status != "DRAFT",
                puedeMandar = info.puedeMandar && order.updatedAt != null && viewModel.puedeMandarCorreo,
                onMandar = { viewModel.ofrecerCorreo(order) },
            )
        }
        viewModel.avisoDeLectura(order, lectura)?.let { texto ->
            FilaConBoton(texto, "Reintentar".takeIf { lectura == LecturaDeLaFicha.FALLO }, viewModel::volverALeerLaFicha)
        }

        // Notes (if any)
        order.notes?.let { notes ->
            if (notes.isNotBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AvoqadoTheme.spacing.lg),
                ) {
                    Text(
                        text = "Notas",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                    Text(
                        text = notes,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                }
            }
        }

        // Items table header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(
                    horizontal = AvoqadoTheme.spacing.lg,
                    vertical = AvoqadoTheme.spacing.sm,
                ),
        ) {
            Text(
                text = "Producto o insumo",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "Pedido",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
            )
            Text(
                text = "Recibido",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
            )
            if (veCostos) {
                Text(
                    text = "Costo",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
                )
            }
        }

        // Items list
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = AvoqadoTheme.spacing.lg),
        ) {
            items(order.items, key = { it.id }) { item ->
                PurchaseOrderItemRow(item = item, veCostos = veCostos)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }

        // Action buttons (parity with iOS flow states)
        if (order.canBeSent || order.canReceiveStock) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AvoqadoTheme.spacing.lg),
                contentAlignment = Alignment.CenterEnd,
            ) {
                when {
                    order.canBeSent && !veCostos -> Text(
                        text = "La envía quien ve los costos.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    order.canBeSent -> {
                        PrimaryButton(
                            text = "Enviar orden",
                            onClick = {
                                viewModel.updatePurchaseOrderStatus(
                                    poId = order.id,
                                    status = "SENT",
                                )
                            },
                            isLoading = isSaving,
                        )
                    }
                    order.canReceiveStock -> {
                        PrimaryButton(
                            text = "Recibir mercancía",
                            onClick = { showReceiveSheet = true },
                            isLoading = isSaving || recibiendo,
                        )
                    }
                }
            }
        }
    }
}

// MARK: - Purchase Order Item Row

@Composable
private fun PurchaseOrderItemRow(item: PurchaseOrderItem, veCostos: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = item.productName ?: "—",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = cantidadConPresentacion(item.orderedQuantity, item),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
        )
        Text(
            text = cantidadLegible(item.receivedQuantity),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (item.isComplete) FontWeight.SemiBold else FontWeight.Normal,
            color = if (item.isComplete) Success else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
        )
        if (veCostos) {
            Text(
                text = item.displayCost,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(AvoqadoTheme.spacing.xxxl * 2),
            )
        }
    }
}

// MARK: - Info Card

@Composable
private fun InfoCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(AvoqadoTheme.spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}


/**
 * Un aviso de la ficha con la hoja ya cerrada. Su texto cede espacio y se desplaza; «Entendido» queda fijo y a la vista aunque el
 * texto sea largo o la letra grande (Codex r23 #2 y r24 #1). Todo aviso de esta ficha sale por aquí.
 */
@Composable
internal fun AvisoDeLaFicha(titulo: String, texto: String, onCerrar: () -> Unit) {
    AvoqadoDialog(
        title = titulo,
        onDismiss = onCerrar,
        actionButton = { PrimaryButton(text = "Entendido", fullWidth = true, onClick = onCerrar) },
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.verticalScroll(rememberScrollState()),
        )
    }
}

@Composable
private fun FilaDeTotal(etiqueta: String, monto: Double, fuerte: Boolean = false) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = etiqueta,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (fuerte) FontWeight.SemiBold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = com.avoqado.pos.core.util.formatMoney(monto),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (fuerte) FontWeight.SemiBold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** hz:99a60f18:D1: «¿Mandar el pedido a … por correo?» y cómo terminó. «Reintentar» va con la misma llave: no le llega dos veces. */
@Composable
private fun DialogoDelCorreo(c: com.avoqado.pos.inventory.presentation.CorreoPorMandar, onMandar: () -> Unit, onCerrar: () -> Unit) {
    AvoqadoDialog(
        // Si pudo salir, el título no dice que no; y «no se pudo» habla de ESTE toque, no de uno anterior en duda (eso lo dice la ficha).
        title = when {
            c.error == null -> "¿Mandar el pedido a ${c.proveedor} por correo?"
            c.enDuda -> "El correo no se confirmó"
            else -> "No se pudo mandar el correo"
        },
        onDismiss = onCerrar,
        dismissOnClickOutside = !c.enviando,
        actionButton = {
            Column {
                if (c.error == null || c.reintentar) {
                    PrimaryButton(
                        text = if (c.error == null) "Mandar" else "Reintentar",
                        onClick = onMandar,
                        isLoading = c.enviando,
                        fullWidth = true,
                    )
                    androidx.compose.material3.TextButton(
                        onClick = onCerrar,
                        enabled = !c.enviando,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (c.error == null) "Ahora no" else "Cerrar") }
                } else {
                    PrimaryButton(text = "Entendido", onClick = onCerrar, fullWidth = true)
                }
            }
        },
    ) {
        Text(
            text = c.error ?: "Se lo mandamos a ${c.correo} con los productos y precios de esta orden.",
            style = MaterialTheme.typography.bodyMedium,
            color = if (c.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.verticalScroll(rememberScrollState()),
        )
    }
}

@Composable
private fun LineaDelCorreo(
    info: com.avoqado.pos.inventory.data.model.CorreoAlProveedor,
    mostrarMotivo: Boolean,
    puedeMandar: Boolean,
    onMandar: () -> Unit,
) {
    // Sin intentos registrados no se afirma «todavía no se le manda» (Codex r9 #3): un correo del panel de antes de esta versión no
    // dejó registro. Sólo queda el botón, como Square.
    // Codex r11: lo que pasó con el correo Y, si ya no se puede mandar, por qué.
    val texto = listOfNotNull(info.textoDeLaFicha(), info.motivo?.takeIf { !info.puedeMandar && mostrarMotivo })
        .joinToString("\n").ifEmpty { null }
    if (texto == null && !puedeMandar) return
    FilaConBoton(texto.orEmpty(), "Mandar por correo".takeIf { puedeMandar }, onMandar)
}

@Composable
private fun FilaConBoton(texto: String, boton: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (boton != null) {
            androidx.compose.material3.TextButton(onClick = onClick) { Text(boton) }
        }
    }
}
