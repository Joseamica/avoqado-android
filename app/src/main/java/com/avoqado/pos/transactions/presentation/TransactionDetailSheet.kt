package com.avoqado.pos.transactions.presentation

import com.avoqado.pos.core.util.telefonoCompleto
import com.avoqado.pos.designsystem.components.AvoqadoDropdownMenu
import com.avoqado.pos.pos.domain.juntarExtrasRepetidos
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.material.icons.Icons
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.components.AvoqadoPhoneInput
import com.avoqado.pos.designsystem.components.AvoqadoPillTextField
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.transactions.data.model.TonoDelAviso
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.Countries
import com.avoqado.pos.designsystem.components.Country
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.campoQueManda
import com.avoqado.pos.designsystem.components.correoCompleto
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.PersonAddAlt1
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.core.domain.ActionVisibility
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.presentation.product.MiniaturaConIniciales
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.TransactionRefund
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.customers.presentation.HojaDeClientes
import com.avoqado.pos.customers.presentation.CustomersView
import com.avoqado.pos.customers.presentation.CreateCustomerView
import com.avoqado.pos.transactions.presentation.exchange.ExchangeEntry
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material3.DropdownMenuItem

// MARK: - Responsive metrics
//
// The detail panel renders in two contexts: phone fullscreen (~360-400dp) and
// tablet split (~500-700dp). Hardcoded 28sp/18sp/64dp values looked enormous
// in both. Metrics scale based on the panel's actual width.

private data class DetailMetrics(
    val sectionTitleSize: TextUnit,
    val bodySize: TextUnit,
    val smallSize: TextUnit,
    val totalBoldSize: TextUnit,
    val actionButtonHeight: Dp,
    val actionButtonTextSize: TextUnit,
    val horizontalPadding: Dp,
    val iconSize: Dp,
    val iconRowVerticalPadding: Dp,
    val sectionBottomSpacing: Dp,
    val sectionTopSpacing: Dp,
)

private val CompactMetrics = DetailMetrics(
    sectionTitleSize = 18.sp,
    bodySize = 14.sp,
    smallSize = 12.sp,
    totalBoldSize = 16.sp,
    actionButtonHeight = 44.dp,
    actionButtonTextSize = 14.sp,
    horizontalPadding = 16.dp,
    iconSize = 20.dp,
    iconRowVerticalPadding = 10.dp,
    sectionBottomSpacing = 24.dp,
    sectionTopSpacing = 24.dp,
)

private val RegularMetrics = DetailMetrics(
    sectionTitleSize = 20.sp,
    bodySize = 15.sp,
    smallSize = 13.sp,
    totalBoldSize = 17.sp,
    actionButtonHeight = 48.dp,
    actionButtonTextSize = 15.sp,
    horizontalPadding = 24.dp,
    iconSize = 22.dp,
    iconRowVerticalPadding = 12.dp,
    sectionBottomSpacing = 28.dp,
    sectionTopSpacing = 28.dp,
)

private val SpaciousMetrics = DetailMetrics(
    sectionTitleSize = 24.sp,
    bodySize = 17.sp,
    smallSize = 15.sp,
    totalBoldSize = 19.sp,
    actionButtonHeight = 56.dp,
    actionButtonTextSize = 16.sp,
    horizontalPadding = 32.dp,
    iconSize = 26.dp,
    iconRowVerticalPadding = 16.dp,
    sectionBottomSpacing = 36.dp,
    sectionTopSpacing = 36.dp,
)

private val LocalDetailMetrics = compositionLocalOf { RegularMetrics }

// MARK: - Transaction Detail Panel (matching iOS TransactionDetailView)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionDetailPanel(
    viewModel: TransactionsViewModel,
    showBackButton: Boolean = false,
    modifier: Modifier = Modifier,
    permiteCambioDeProductos: Boolean = true,
) {
    val transaction by viewModel.selectedTransaction.collectAsState()
    val isLoadingDetail by viewModel.isLoadingDetail.collectAsState()

    BoxWithConstraints(
        modifier = modifier.background(MaterialTheme.colorScheme.surface),
    ) {
        val metrics = when {
            maxWidth < 500.dp -> CompactMetrics
            maxWidth < 900.dp -> RegularMetrics
            else -> SpaciousMetrics
        }
        CompositionLocalProvider(LocalDetailMetrics provides metrics) {
            when {
                isLoadingDetail -> {
                    AvoqadoBrandLoader(
                        modifier = Modifier.align(Alignment.Center),
                        size = 72.dp,
                    )
                }
                transaction != null -> {
                    LoadedDetailView(
                        transaction = transaction!!,
                        showBackButton = showBackButton,
                        onBack = { viewModel.clearSelection() },
                        viewModel = viewModel,
                        permiteCambioDeProductos = permiteCambioDeProductos,
                    )
                }
                else -> {
                    // Empty state (iPad right panel)
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
                    ) {
                        Icon(
                            Icons.Filled.Description,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val noDisponible by viewModel.detalleNoDisponible.collectAsState()
                        Text(
                            text = noDisponible ?: "Selecciona una transacción",
                            style = if (noDisponible != null) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg),
                        )
                        // Lo pendiente vive en el aparato: se ve aunque la venta no haya abierto (D3).
                        Box(Modifier.padding(horizontal = AvoqadoTheme.spacing.lg)) { AvisoDeReembolsoPendiente(viewModel) }
                        if (noDisponible != null && showBackButton) {
                            TextButton(onClick = viewModel::clearSelection) { Text(TextosCambio.CERRAR) }
                        }
                    }
                }
            }
        }
    }

    // Refund bottom sheet disabled — see TODO above for risk details.
}

/** El reembolso sin confirmar de la venta abierta y el último aviso de su envío. */
@Composable
private fun AvisoDeReembolsoPendiente(viewModel: TransactionsViewModel) {
    val reembolsoPendiente by viewModel.reembolsoPendiente.collectAsState()
    val avisoDeReembolso by viewModel.avisoDeReembolso.collectAsState()
    Column {
        reembolsoPendiente?.let { pendiente ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(bottom = AvoqadoTheme.spacing.sm)) {
                Text(com.avoqado.pos.transactions.data.avisoDelPendiente(pendiente), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = viewModel::confirmarReembolsoPendiente) { Text(TextosCambio.CONFIRMAR_ESTADO) }
            }
        }
        avisoDeReembolso?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm))
        }
    }
}

@Composable
private fun LoadedDetailView(
    transaction: Transaction,
    showBackButton: Boolean,
    onBack: () -> Unit,
    viewModel: TransactionsViewModel,
    permiteCambioDeProductos: Boolean,
) {
    // Receipt dialog states
    var showReceiptMethodDialog by remember { mutableStateOf(false) }
    var showMoreActions by remember(transaction.id) { mutableStateOf(false) }
    val exchangeMessage by viewModel.exchangeMessage.collectAsState()

    // 🔴 Quién abre este formulario vive en el ViewModel, no aquí: con el candado
    // hay que pedir el PIN ANTES de abrirlo, y esa decisión tiene que poder
    // probarse. Ver `TransactionsViewModel.onIssueRefundTapped`.
    val showRefundSheet by viewModel.issueRefundSheetVisible.collectAsState()

    // Espejo del refundFlowActive de iOS (guard §4.5): este sheet local del detalle
    // también debe bloquear autoRefresh/manualRefresh mientras está abierto.
    LaunchedEffect(showRefundSheet) { viewModel.setRefundFlowActive(showRefundSheet) }
    DisposableEffect(Unit) { onDispose { viewModel.setRefundFlowActive(false) } }

    var showEmailInput by remember { mutableStateOf(false) }
    var showWhatsAppInput by remember { mutableStateOf(false) }
    var emailAddress by remember { mutableStateOf("") }
    var whatsAppPhone by remember { mutableStateOf("") }
    var whatsAppCountry by remember { mutableStateOf<Country>(Countries.byIso("MX")) }
    var successToastChannel by remember { mutableStateOf<String?>(null) }

    val isSendingReceipt by viewModel.isSendingReceipt.collectAsState()
    val receiptResultMessage by viewModel.receiptResultMessage.collectAsState()
    val metrics = LocalDetailMetrics.current

    // Success → dismiss input dialog + show celebratory toast.
    androidx.compose.runtime.LaunchedEffect(receiptResultMessage) {
        val msg = receiptResultMessage ?: return@LaunchedEffect
        val channel = when (msg) {
            "Ticket enviado por correo" -> "correo"
            "Ticket enviado por WhatsApp" -> "WhatsApp"
            else -> null
        }
        if (channel != null) {
            showEmailInput = false
            showWhatsAppInput = false
            successToastChannel = channel
            viewModel.clearReceiptResult()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Back button (phone only)
        if (showBackButton) {
            CircleBackButton(
                onClick = onBack,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )
        }

        // Fixed header
        Text(
            text = transaction.tituloDelDetalle,
            fontSize = metrics.bodySize,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = if (showBackButton) 0.dp else 20.dp, bottom = 10.dp),
        )

        if (transaction.regaladaCompleta) {
            Text(
                text = "• Cortesía •",
                fontSize = metrics.smallSize,
                fontWeight = FontWeight.Medium,
                color = Color(0xFF10B981),
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
            )
        }

        ThinDivider()

        // Scrollable content
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = metrics.horizontalPadding),
        ) {
            Spacer(modifier = Modifier.height(metrics.sectionTopSpacing))

            // Action buttons (text-only, tall, matching iOS)
            // TODO [HIGH RISK - DISABLED]: "Devolver o cambiar" button hidden.
            // See TransactionsScreen.kt for the full risk breakdown. Tapping this would
            // open the same UnassociatedRefundSheet flow which currently corrupts sales
            // reports, cash closeout, settlement, and available balance because the
            // backend aggregation queries don't handle Payments with negative amounts +
            // status='REFUNDED'. Re-enable only after the 5 server bugs are fixed.
            val isPrintingReceipt by viewModel.isPrintingReceipt.collectAsState()
            val printReceiptResult by viewModel.printReceiptResult.collectAsState()
            val overrideEnabled by viewModel.tpvSettingsRepository.managerPinOverrideEnabled.collectAsState()
            val exchangesEnabled by viewModel.tpvSettingsRepository.exchangesEnabled.collectAsState()
            val connected by viewModel.customerConnection.collectAsState()
            val reachable by viewModel.customerServerReachable.collectAsState()
            val canRefund = viewModel.roleManager.canIssueRefund
            val exchangeEntry = ExchangeEntry.decide(transaction, exchangesEnabled && permiteCambioDeProductos, connected && reachable, canRefund, overrideEnabled)
            if (permiteCambioDeProductos) {
                com.avoqado.pos.transactions.presentation.exchange.ExchangeRecoveryNotice(transaction) {
                    viewModel.resumePendingExchange(transaction)
                }
            }
            // Reembolso sin confirmar (A3): sólo «Confirmar estado» lo reenvía (Opción A); mientras siga, no se empieza otro.
            val reembolsoBloqueado by viewModel.reembolsoBloqueado.collectAsState()
            AvisoDeReembolsoPendiente(viewModel)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 🔴 Sin el candado, el PIN de gerente es inalcanzable aquí: un
                // botón que no existe nunca produce el 403 que abre el teclado.
                // Con el switch OFF se esconde exactamente como hoy.
                when (viewModel.roleManager.visibilityOf(canRefund, overrideEnabled)) {
                    ActionVisibility.HIDDEN -> Unit
                    ActionVisibility.ALLOWED, ActionVisibility.LOCKED -> {
                        ActionButton(
                            label = TextosCambio.EMITIR_REEMBOLSO,
                            modifier = Modifier.weight(1f),
                            enabled = transaction.remainingRefundable > 0.001 && !reembolsoBloqueado,
                            // hz:bdaccc8f:D2: lo pagado en línea al reservar se devuelve desde la reservación: apagado y con su motivo.
                            locked = !canRefund && transaction.motivoDelReembolsoApagado == null,
                            blockedReason = transaction.motivoDelReembolsoApagado,
                            // Con candado esto pide el PIN PRIMERO y sólo abre el
                            // formulario si alguien autoriza. Sin candado, abre
                            // directo — y el 403 del server sigue siendo la red.
                            onClick = { viewModel.onIssueRefundTapped() },
                        )
                    }
                }
                if (exchangeEntry.visible) {
                    ActionButton(label = TextosCambio.CAMBIO, modifier = Modifier.weight(1f),
                        locked = exchangeEntry.requiresPin,
                        // hz:801a9cf9:D2: el reembolso sin confirmar ya pudo devolver ese producto; el renglón de arriba dice cómo se resuelve.
                        blockedReason = exchangeEntry.blockedReason ?: TextosCambio.REEMBOLSO_SIN_CONFIRMAR.takeIf { reembolsoBloqueado },
                        onClick = viewModel::onExchangeTapped)
                }
                Box {
                    IconButton(onClick = { showMoreActions = true }) {
                        Icon(Icons.Filled.MoreHoriz, contentDescription = TextosCambio.MAS_OPCIONES)
                    }
                    AvoqadoDropdownMenu(expanded = showMoreActions, onDismissRequest = { showMoreActions = false }) {
                        DropdownMenuItem(text = { Text(TextosCambio.IMPRIMIR) }, enabled = !isPrintingReceipt,
                            onClick = { showMoreActions = false; viewModel.printTransactionReceipt(transaction) })
                        DropdownMenuItem(text = { Text(TextosCambio.RECIBO_NUEVO) }, onClick = {
                            showMoreActions = false
                            viewModel.clearReceiptResult()
                            showReceiptMethodDialog = true
                        })
                    }
                }
            }
            (transaction.motivoDelReembolsoApagado ?: exchangeEntry.blockedReason)?.let { reason ->
                Text(reason, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm))
            }

            // Print status
            if (isPrintingReceipt || printReceiptResult != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (isPrintingReceipt) "Imprimiendo ticket…" else printReceiptResult?.mensaje.orEmpty(),
                    fontSize = metrics.smallSize,
                    // 🔴 El color sale del TONO, nunca comparando el texto: comparar contra
                    // "Recibo impreso" pintaba de rojo un ticket que SÍ salió cuando el aviso
                    // añadía "— sin QR de facturación (sin conexión)" (QA Sunmi, 12-sep-2026).
                    // Sin red es un estado normal: ámbar, nunca rojo.
                    color = when {
                        isPrintingReceipt -> MaterialTheme.colorScheme.onSurfaceVariant
                        printReceiptResult?.tono == TonoDelAviso.EXITO -> Color(0xFF10B981)
                        printReceiptResult?.tono == TonoDelAviso.AVISO -> Warning
                        else -> MaterialTheme.colorScheme.error
                    },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(modifier = Modifier.height(metrics.sectionTopSpacing))

            if (transaction.refunds.isNotEmpty()) {
                RefundHistorySection(
                    refunds = transaction.refunds,
                    remainingRefundable = transaction.remainingRefundableDisplay,
                    sigueEnOtroCobro = transaction.hasOtherPayments == true && transaction.remainingRefundable <= 0.001 &&
                        transaction.items.any { !it.fullyRefunded },
                )
                Spacer(modifier = Modifier.height(metrics.sectionTopSpacing))
            }

            // MARK: - Cliente Section
            val exchangeLinks = ExchangeEntry.links(transaction)
            if (exchangeLinks.isNotEmpty()) {
                Text(TextosCambio.CAMBIOS, style = MaterialTheme.typography.titleLarge)
                ThinDivider()
                exchangeLinks.forEach { link ->
                    Text(link.label, style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.fillMaxWidth().clickable { viewModel.openExchangeOrder(link.orderId) }
                            .padding(vertical = AvoqadoTheme.spacing.lg))
                }
                Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
            }
            CustomerAssignmentSection(transaction, viewModel)

            // MARK: - Pago Section
            PaymentSection(transaction)

            // MARK: - Artículos Section
            if (transaction.items.isNotEmpty()) {
                ItemsSection(transaction)
            }

            // MARK: - Total Section
            TotalSection(transaction)

            Spacer(modifier = Modifier.height(metrics.sectionTopSpacing))
        }
    }

    exchangeMessage?.let { reason ->
        AvoqadoDialog(title = TextosCambio.CAMBIO, description = reason,
            onDismiss = viewModel::clearExchangeMessage, content = {})
    }

    // Receipt method chooser dialog
    if (showReceiptMethodDialog) {
        AvoqadoDialog(
            title = "Enviar ticket",
            description = "Elige cómo enviar el ticket al cliente",
            onDismiss = { showReceiptMethodDialog = false },
        ) {
            PrimaryButton(
                text = "Correo",
                onClick = {
                    showReceiptMethodDialog = false
                    emailAddress = ""
                    showEmailInput = true
                },
                fullWidth = true,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            PrimaryButton(
                text = "WhatsApp",
                onClick = {
                    showReceiptMethodDialog = false
                    whatsAppPhone = ""
                    showWhatsAppInput = true
                },
                fullWidth = true,
            )
        }
    }

    // hz:e255fb63:D1: el contacto del cliente de la venta que esta persona no ve; sólo se averigua con el envío abierto.
    val contactoOculto = if (showEmailInput || showWhatsAppInput) {
        com.avoqado.pos.customers.presentation.contactoOcultoDelCliente(
            hiltViewModel<CustomersViewModel>(), transaction.customerId, transaction.customerName,
        )
    } else {
        null
    }

    // Email input dialog
    if (showEmailInput) {
        ReceiptInputDialog(
            title = "Enviar ticket por correo",
            description = "Ingresa el correo electrónico del cliente",
            placeholder = "cliente@ejemplo.com",
            value = emailAddress,
            onValueChange = { emailAddress = it },
            isSending = isSendingReceipt,
            resultMessage = receiptResultMessage,
            onConfirm = {
                val email = emailAddress.trim()
                if (email.isNotEmpty()) {
                    viewModel.sendReceiptEmail(transaction.id, email)
                }
            },
            onAlCliente = { viewModel.sendReceiptEmail(transaction.id, null, transaction.customerId) }
                .takeIf { contactoOculto?.correo == true },
            onDismiss = {
                if (!isSendingReceipt) {
                    showEmailInput = false
                    viewModel.clearReceiptResult()
                }
            },
            confirmEnabled = emailAddress.trim().isNotEmpty() && !isSendingReceipt,
            dismissEnabled = !isSendingReceipt,
            keyboardType = KeyboardType.Email,
        )
    }

    // WhatsApp phone input dialog (with country selector)
    if (showWhatsAppInput) {
        PhoneReceiptDialog(
            country = whatsAppCountry,
            onCountryChange = { whatsAppCountry = it },
            digits = whatsAppPhone,
            onDigitsChange = { whatsAppPhone = it },
            isSending = isSendingReceipt,
            resultMessage = receiptResultMessage,
            onConfirm = {
                val digits = whatsAppPhone.trim()
                if (telefonoCompleto(digits, whatsAppCountry.dialCode)) {
                    viewModel.sendReceiptWhatsApp(transaction.id, "+${whatsAppCountry.dialCode}$digits")
                }
            },
            onAlCliente = { viewModel.sendReceiptWhatsApp(transaction.id, null, transaction.customerId) }
                .takeIf { contactoOculto?.telefono == true },
            onDismiss = {
                if (!isSendingReceipt) {
                    showWhatsAppInput = false
                    viewModel.clearReceiptResult()
                }
            },
            dismissEnabled = !isSendingReceipt,
        )
    }

    // Refund sheet (Square-style: items or amount)
    if (showRefundSheet) {
        val codigoDeEncargadoActivo by viewModel.tpvSettingsRepository.managerPinOverrideEnabled.collectAsState()
        IssueRefundSheet(
            transaction = transaction,
            maxRefundable = transaction.remainingRefundable,
            refundRepository = viewModel.refundRepository,
            terminalPaymentService = viewModel.terminalPaymentService,
            puedeDevolverEnEfectivo = viewModel.roleManager.canRefundToCash,
            codigoDeEncargadoActivo = codigoDeEncargadoActivo,
            onDismiss = { viewModel.dismissIssueRefundSheet() },
            releerVenta = viewModel::releerVenta,
            // El envío lo lleva el detalle, para que sobreviva a la hoja (I2): la cierra él y él dice cómo acabó.
            enviar = viewModel::enviarReembolso,
            antesDeReembolsar = { viewModel.motivoParaNoReembolsar(transaction.id) },
        )
    }

    // Success celebration toast (auto-dismisses after ~1.6s)
    successToastChannel?.let { channel ->
        AvoqadoSuccessToast(
            message = "¡Ticket enviado!",
            subtitle = "Enviado por $channel",
            onDismiss = { successToastChannel = null },
        )
    }
}

// MARK: - Action Button (iOS style: text-only, tall, gray bg)

@Composable
private fun ActionButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /**
     * Candado del PIN de autorización de gerente. NO deshabilita nada: el botón
     * se toca igual, la llamada sale igual y el server decide. El candado sólo
     * avisa que va a pedir el código de un encargado.
     */
    locked: Boolean = false,
    blockedReason: String? = null,
    onClick: () -> Unit,
) {
    val metrics = LocalDetailMetrics.current
    var showBlockedReason by remember(blockedReason) { mutableStateOf(false) }
    val available = enabled && blockedReason == null
    if (showBlockedReason) {
        AvoqadoDialog(title = label, description = blockedReason,
            onDismiss = { showBlockedReason = false }, content = {})
    }
    Box(
        modifier = modifier
            .height(metrics.actionButtonHeight)
            .clip(RoundedCornerShape(50))
            .background(
                if (available) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer,
            )
            .clickable(enabled = enabled || blockedReason != null) {
                if (blockedReason != null) showBlockedReason = true else onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        val contentColor = if (available) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (locked) {
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = "Necesita autorización",
                    tint = contentColor,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = label,
                fontSize = metrics.actionButtonTextSize,
                fontWeight = FontWeight.Medium,
                color = contentColor,
            )
        }
    }
}

@Composable
private fun RefundHistorySection(
    refunds: List<TransactionRefund>,
    remainingRefundable: String,
    /** Este cobro ya se devolvió todo y la cuenta tiene otros: lo que falte de un producto se sigue desde ellos (hz:801a9cf9:D2). */
    sigueEnOtroCobro: Boolean,
) {
    val metrics = LocalDetailMetrics.current
    Column(modifier = Modifier.padding(bottom = metrics.sectionBottomSpacing)) {
        Text(
            text = "Reembolsos",
            fontSize = metrics.sectionTitleSize,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "Disponible para reembolsar: $remainingRefundable",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (sigueEnOtroCobro) {
            Text(
                text = "Si falta reembolsar un producto, sigue desde el otro cobro de esta cuenta.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        refunds.forEach { refund ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = refund.reasonDisplay,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = refund.formattedAmount,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                refund.dateShortDisplay?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

// MARK: - Pago Section

@Composable
private fun PaymentSection(transaction: Transaction) {
    val metrics = LocalDetailMetrics.current
    Column(modifier = Modifier.padding(bottom = metrics.sectionBottomSpacing)) {
        // Section header with date
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                text = "Pago",
                fontSize = metrics.sectionTitleSize,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            transaction.dateShortDisplay?.let {
                Text(
                    text = it,
                    fontSize = metrics.smallSize,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
        ThinDivider()

        // Payment method row
        val methodIcon = when (transaction.method) {
            "CASH" -> Icons.Filled.Payments
            else -> Icons.Filled.CreditCard
        }
        IconRow(
            icon = methodIcon,
            text = transaction.methodDescription,
        )
        ThinDivider()

        // Reference number
        transaction.referenceNumber?.let { ref ->
            if (ref.length >= 4) {
                val last4 = ref.takeLast(4).uppercase()
                IconRow(
                    icon = Icons.AutoMirrored.Filled.ReceiptLong,
                    text = "Recibo #$last4",
                )
                ThinDivider()
            }
        }

        // Staff name
        transaction.staffName?.let { staff ->
            if (staff.isNotEmpty()) {
                IconRow(
                    icon = Icons.Filled.Person,
                    text = staff,
                )
                ThinDivider()
            }
        }
    }
}

// MARK: - Items Section

@Composable
private fun ItemsSection(transaction: Transaction) {
    val metrics = LocalDetailMetrics.current
    Column(modifier = Modifier.padding(bottom = metrics.sectionBottomSpacing)) {
        Text(
            text = "Productos",
            fontSize = metrics.sectionTitleSize,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(12.dp))

        // Items
        // «Ventas» (founder, 5-dic): con tiempos, los productos van agrupados en el orden del negocio («Inmediato», «Aperitivos»…).
        // Sin tiempos (mostrador, SERVIDOR viejo) la lista queda como antes.
        val grupos = transaction.productosPorTiempo ?: listOf(null to transaction.items)
        grupos.forEach { (tiempo, suyos) ->
            if (tiempo != null) {
                Text(
                    text = tiempo,
                    fontSize = metrics.smallSize,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            suyos.forEach { item ->
                // Lo que la app de reparto retiró (hz:14c40593:D19) se ve tachado y dicho, como en el DASHBOARD.
                val retirado = item.retirado == true
                val isItemComped = !retirado && transaction.esCortesia(item)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // D16 (3-nov): la miniatura en todo renglón, como Square. Sin foto, o si no carga (sin red), salen las
                    // iniciales de lo que dice el renglón; antes sólo se dibujaba con foto y los renglones quedaban chuecos.
                    MiniaturaConIniciales(
                        url = item.productImageUrl,
                        nombre = item.productName,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(6.dp)),
                    )

                    // Name + modifiers
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = item.productName,
                                fontSize = metrics.bodySize,
                                color = MaterialTheme.colorScheme.onSurface,
                                // Un nombre largo no saca «Cortesía» del renglón.
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (isItemComped) {
                                Text(
                                    text = "Cortesía",
                                    fontSize = metrics.smallSize,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFF10B981),
                                    modifier = Modifier
                                        .border(1.dp, Color(0xFF10B981).copy(alpha = 0.4f), RoundedCornerShape(999.dp))
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (retirado) {
                            Text(
                                text = RETIRADO_POR_LA_APP,
                                fontSize = metrics.smallSize,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (item.modifiers.isNotEmpty()) {
                            Text(
                                text = juntarExtrasRepetidos(item.modifiers.mapNotNull { it.name }.filter { it.isNotBlank() }).joinToString(", "),
                                fontSize = metrics.smallSize,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // Price
                    val precio = transaction.precioEnElDetalle(item)
                    if (isItemComped) {
                        Column(horizontalAlignment = Alignment.End) {
                            // La pieza de combo regalada, o una mesa sin desglose, llega en $0.00: no hay precio que tachar.
                            if (precio != "$0.00") {
                                Text(
                                    text = precio,
                                    fontSize = metrics.smallSize,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textDecoration = TextDecoration.LineThrough,
                                )
                            }
                            Text(
                                text = "$0.00",
                                fontSize = metrics.bodySize,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF10B981),
                            )
                        }
                    } else {
                        Text(
                            text = precio,
                            fontSize = metrics.bodySize,
                            color = if (retirado) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            textDecoration = TextDecoration.LineThrough.takeIf { retirado },
                        )
                    }
                }

                ThinDivider()
            }
        }
    }
}

// MARK: - Total Section

@Composable
private fun TotalSection(transaction: Transaction) {
    val metrics = LocalDetailMetrics.current
    Column {
        Text(
            text = "Total",
            fontSize = metrics.sectionTitleSize,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(20.dp))
        ThinDivider()

        // hz:14c40593:D15: con descuento o cargo por servicio, los renglones del ticket; si no suman el Total, lo cobrado y la propina.
        transaction.renglonesDelTotal().forEach { (label, value) ->
            TotalRow(label = label, value = value)
            ThinDivider()
        }

        TotalRow(label = "Total", value = transaction.totalDisplay, isBold = true)
        ThinDivider()

        // Redondeo de efectivo: el total de arriba es la venta exacta; aquí, el ajuste y lo que entró al cajón.
        transaction.renglonesDeRedondeo.forEach { (label, value) ->
            TotalRow(label = label, value = value)
            ThinDivider()
        }
    }
}

// MARK: - Reusable Components

@Composable
private fun IconRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
) {
    val metrics = LocalDetailMetrics.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = metrics.iconRowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(metrics.iconSize),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = text,
            fontSize = metrics.bodySize,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun TotalRow(
    label: String,
    value: String,
    isBold: Boolean = false,
) {
    val metrics = LocalDetailMetrics.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
    ) {
        Text(
            text = label,
            fontSize = if (isBold) metrics.totalBoldSize else metrics.bodySize,
            fontWeight = if (isBold) FontWeight.Bold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            fontSize = if (isBold) metrics.totalBoldSize else metrics.bodySize,
            fontWeight = if (isBold) FontWeight.Bold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ThinDivider() {
    HorizontalDivider(thickness = 0.5.dp)
}

// MARK: - Receipt Input Dialog

@Composable
private fun ReceiptInputDialog(
    title: String,
    description: String,
    placeholder: String,
    value: String,
    onValueChange: (String) -> Unit,
    isSending: Boolean,
    resultMessage: String?,
    onConfirm: () -> Unit,
    onAlCliente: (() -> Unit)?,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean,
    dismissEnabled: Boolean,
    keyboardType: KeyboardType,
) {
    val isSuccess = resultMessage == "Ticket enviado por correo" ||
        resultMessage == "Ticket enviado por WhatsApp"

    AvoqadoDialog(
        title = title,
        description = description,
        onDismiss = onDismiss,
        dismissOnClickOutside = dismissEnabled,
        actionButton = {
            PrimaryButton(
                text = when {
                    isSuccess -> "Cerrar"
                    isSending -> "Enviando..."
                    else -> "Enviar"
                },
                onClick = if (isSuccess) onDismiss else onConfirm,
                enabled = isSuccess || confirmEnabled,
                isLoading = isSending,
                fullWidth = true,
            )
        },
    ) {
        com.avoqado.pos.payment.presentation.BotonAlContactoDelCliente(
            com.avoqado.pos.payment.presentation.TEXTO_AL_CORREO_DEL_CLIENTE, onAlCliente, enabled = !isSending && !isSuccess,
        )
        AvoqadoPillTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            modifier = Modifier.campoQueManda(editable = !isSending && !isSuccess, listo = confirmEnabled && !isSuccess && correoCompleto(value), enviar = onConfirm),
            enabled = !isSending && !isSuccess,
            keyboardType = keyboardType,
        )

        if (resultMessage != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            Text(
                text = resultMessage,
                style = MaterialTheme.typography.bodySmall,
                color = if (isSuccess) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
        }
    }
}

@Composable
private fun PhoneReceiptDialog(
    country: Country,
    onCountryChange: (Country) -> Unit,
    digits: String,
    onDigitsChange: (String) -> Unit,
    isSending: Boolean,
    resultMessage: String?,
    onConfirm: () -> Unit,
    onAlCliente: (() -> Unit)?,
    onDismiss: () -> Unit,
    dismissEnabled: Boolean,
) {
    val isSuccess = resultMessage == "Ticket enviado por WhatsApp"
    // Sólo un número completo de su país (hz:nube0000:na519219); el campo dice debajo qué le falta.
    val confirmEnabled = telefonoCompleto(digits.trim(), country.dialCode) && !isSending

    AvoqadoDialog(
        title = "Enviar ticket por WhatsApp",
        description = "Selecciona el país y escribe el número",
        onDismiss = onDismiss,
        dismissOnClickOutside = dismissEnabled,
        actionButton = {
            PrimaryButton(
                text = when {
                    isSuccess -> "Cerrar"
                    isSending -> "Enviando..."
                    else -> "Enviar"
                },
                onClick = if (isSuccess) onDismiss else onConfirm,
                enabled = isSuccess || confirmEnabled,
                isLoading = isSending,
                fullWidth = true,
            )
        },
    ) {
        com.avoqado.pos.payment.presentation.BotonAlContactoDelCliente(
            com.avoqado.pos.payment.presentation.TEXTO_AL_TELEFONO_DEL_CLIENTE, onAlCliente, enabled = !isSending && !isSuccess,
        )
        AvoqadoPhoneInput(
            country = country,
            onCountryChange = onCountryChange,
            digits = digits,
            onDigitsChange = onDigitsChange,
            enabled = !isSending && !isSuccess,
            placeholder = "Número",
            campo = Modifier.campoQueManda(editable = !isSending && !isSuccess, listo = confirmEnabled && !isSuccess, enviar = onConfirm),
        )

        if (resultMessage != null && !isSuccess) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            Text(
                text = resultMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomerAssignmentSection(transaction: Transaction, viewModel: TransactionsViewModel) {
    val candidate by viewModel.customerCandidate.collectAsState()
    val picker by viewModel.customerPickerVisible.collectAsState()
    val busy by viewModel.isAssigningCustomer.collectAsState()
    val message by viewModel.customerAssignmentMessage.collectAsState()
    val succeeded by viewModel.customerAssignmentSucceeded.collectAsState()
    val connected by viewModel.customerConnection.collectAsState()
    val reachable by viewModel.customerServerReachable.collectAsState()
    val online = connected && reachable
    var createSearch by remember(transaction.id) { mutableStateOf<String?>(null) }
    // El alta que pidió el formulario abierto: misma persistencia que su bandera, y se borra al abrir otro (Codex apps r5).
    var altaDelFormulario by remember(transaction.id) { mutableStateOf<Long?>(null) }

    // Misma forma que «Pago» y «Artículos»: título, línea y un renglón con ícono. Sin cliente y con
    // permiso, el renglón ES el botón (como «Agregar cliente» del carrito); con cliente, sólo lo muestra.
    val metrics = LocalDetailMetrics.current
    val hasCustomer = transaction.customerId != null || transaction.storeCredit?.customerName?.isNotBlank() == true
    val canTap = !hasCustomer && viewModel.canAssignCustomer
    val enabled = canTap && online && !busy
    Column(modifier = Modifier.padding(bottom = metrics.sectionBottomSpacing)) {
        Text("Cliente", fontSize = metrics.sectionTitleSize, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(12.dp))
        ThinDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (canTap) Modifier.clickable(enabled = enabled, onClick = viewModel::openCustomerPicker) else Modifier)
                .padding(vertical = metrics.iconRowVerticalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val tint = if (canTap && !enabled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                else MaterialTheme.colorScheme.onSurfaceVariant
            Icon(if (canTap) Icons.Filled.PersonAddAlt1 else Icons.Filled.AccountCircle, contentDescription = null,
                modifier = Modifier.size(metrics.iconSize), tint = tint)
            Text(
                text = when {
                    hasCustomer -> transaction.clienteVisible ?: "Cliente asignado"
                    canTap -> "Agregar cliente"
                    else -> "Sin cliente"
                },
                fontSize = metrics.bodySize,
                fontWeight = if (canTap) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    canTap && !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                    hasCustomer -> MaterialTheme.colorScheme.onSurface
                    canTap -> MaterialTheme.colorScheme.onSurface
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.weight(1f),
            )
            if (canTap) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null,
                modifier = Modifier.size(metrics.iconSize), tint = tint)
        }
        ThinDivider()
        val nota = message ?: if (canTap && !online) "Necesitas conexión para asignar un cliente a esta venta" else null
        nota?.let {
            Text(it, fontSize = metrics.smallSize, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm))
        }
    }

    if (picker && viewModel.canAssignCustomer) {
        val customers: CustomersViewModel = hiltViewModel()
        val cerrarHoja: () -> Unit = { createSearch = null; viewModel.cancelCustomerAssignment() }
        HojaDeClientes(onCerrar = cerrarHoja) {
            // hz:a3cf9914:D28: con candado el formulario también se abre (después del PIN).
            if (createSearch != null && viewModel.crearClienteParaAsignar != ActionVisibility.HIDDEN) {
                val search = createSearch.orEmpty()
                CreateCustomerView(
                    viewModel = customers,
                    initialPhone = search.takeIf { it.any(Char::isDigit) },
                    initialName = search.takeUnless { it.any(Char::isDigit) },
                    onCustomerCreated = { createSearch = null; viewModel.chooseCustomer(it) },
                    onBack = { createSearch = null },
                    alta = altaDelFormulario,
                    onAlta = { altaDelFormulario = it },
                )
            } else {
                CustomersView(
                    viewModel = customers,
                    onCustomerSelected = viewModel::chooseCustomer,
                    onDismiss = viewModel::cancelCustomerAssignment,
                    onCreateCustomer = { altaDelFormulario = null; createSearch = it },
                    crearCliente = if (online) viewModel.crearClienteParaAsignar else ActionVisibility.HIDDEN,
                )
            }
        }
    }
    if (candidate != null && viewModel.canAssignCustomer) {
        AvoqadoDialog(
            title = "Confirmar cliente",
            description = "El cliente quedará asociado a esta venta. No se puede reemplazar después.",
            onDismiss = viewModel::cancelCustomerAssignment,
            dismissOnClickOutside = !busy,
            actionButton = {
                PrimaryButton(
                    text = if (message != null) "Reintentar" else "Agregar cliente",
                    onClick = viewModel::confirmCustomerAssignment,
                    enabled = online && !busy,
                    isLoading = busy,
                    fullWidth = true,
                )
            },
        ) {
            Text("Agregar a ${candidate!!.fullName}", style = MaterialTheme.typography.titleMedium)
            if (!online) Text("Necesitas conexión para asignar un cliente a esta venta",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    if (succeeded) {
        AvoqadoSuccessToast(message = "Cliente asignado", onDismiss = viewModel::clearCustomerAssignmentSuccess)
    }
}
