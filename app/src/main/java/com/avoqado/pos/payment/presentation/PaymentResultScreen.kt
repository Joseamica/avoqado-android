package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.layout.heightIn
import com.avoqado.pos.core.util.telefonoCompleto
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.avoqado.pos.R
import com.avoqado.pos.core.util.formatMoney

import com.avoqado.pos.customers.data.model.ContactoOculto
import com.avoqado.pos.designsystem.components.AtajoDeTeclado
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.TeclaDeAtajo
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.sinTeclasDeClic
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.components.AvoqadoErrorToast
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.loyalty.domain.RenglonDelSello
import com.avoqado.pos.loyalty.domain.TextosDelSello
import com.avoqado.pos.designsystem.components.AvoqadoPhoneInput
import com.avoqado.pos.designsystem.components.AvoqadoPillTextField
import com.avoqado.pos.designsystem.components.Countries
import com.avoqado.pos.designsystem.components.Country
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.data.model.PeticionDePinDeGerente
import com.avoqado.pos.payment.data.model.SincronizacionDelCobro
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.core.domain.PermissionLabels
import com.avoqado.pos.designsystem.components.ManagerOverrideSheet
import com.avoqado.pos.designsystem.components.campoQueManda
import com.avoqado.pos.designsystem.components.correoCompleto
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.payment.domain.CardChargeDecision

/** Un solo ancho para todo lo de esta pantalla (30-nov): antes cada bloque traía el suyo (400, 500 y 520) y nada alineaba. */
internal val ANCHO_DEL_RECIBO = 480.dp

@Composable
fun PaymentResultScreen(
    totalCents: Int,
    method: PaymentMethod,
    /**
     * Etiqueta real cuando el cobro se registró a mano (terminal ajena,
     * transferencia). Sin esto la pantalla decía "Efectivo" en un cobro con
     * tarjeta — la misma mentira que descuadra el corte.
     */
    methodLabel: String? = null,
    changeCents: Int = 0,
    /**
     * Mesas (opción B y «un solo aviso», 29-nov): el aviso «Entrega el cambio» de cada efectivo hasta su «Listo». Con él, la
     * pantalla no dice «Cambio:» por su cuenta (lo que ya se entregó no vuelve a salir).
     */
    avisoDeCambioDeMesa: (@Composable () -> Unit)? = null,
    /** Lo que dice ese aviso ahora: sus filas no lo repiten. */
    cambiosDelAviso: List<PaymentFlowViewModel.CambioDeMesa> = emptyList(),
    /** Redondeo de efectivo: «Venta $39.92 · Redondeo +$0.08» en gris bajo lo cobrado ([totalCents]). null = sin redondeo. */
    lineaDeRedondeo: String? = null,
    isQueued: Boolean = false,
    /**
     * Lo que la cola dice HOY de este cobro. Sin esto el aviso «Se sincronizará…» se quedaba pegado
     * después de que la venta subió (30-sep-2026) y el cajero la volvía a cobrar.
     */
    sincronizacion: SincronizacionDelCobro =
        if (isQueued) SincronizacionDelCobro.PENDIENTE else SincronizacionDelCobro.NINGUNA,
    paymentId: String? = null,
    canSendReceipt: Boolean = paymentId != null,
    isSendingWhatsApp: Boolean = false,
    whatsAppResultMessage: String? = null,
    onSendWhatsApp: ((String) -> Unit)? = null,
    onClearWhatsAppResult: (() -> Unit)? = null,
    isSendingEmail: Boolean = false,
    emailResultMessage: String? = null,
    onSendEmail: ((String) -> Unit)? = null,
    onClearEmailResult: (() -> Unit)? = null,
    /** hz:e255fb63:D1: qué contacto tiene el cliente que quien cobra no ve (se averigua al abrir el envío): se manda «al del cliente». */
    contactoOcultoDelCliente: @Composable () -> ContactoOculto? = { null },
    onSendWhatsAppAlCliente: () -> Unit = {},
    onSendEmailAlCliente: () -> Unit = {},
    isPrintingReceipt: Boolean = false,
    printResultMessage: String? = null,
    onPrintReceipt: (() -> Unit)? = null,
    canPrintOnTerminal: Boolean = false,
    onPrintOnTerminalReceipt: (() -> Unit)? = null,
    onClearPrintResult: (() -> Unit)? = null,
    /**
     * D2 (founder, 28-oct): sin impresora de recibos la fila lo dice ANTES de tocarla («Sin impresora · Configurar») y al
     * tocarla ofrece imprimir en la terminal (si hay) y «Configurar impresora», que abre «Impresoras y cajón».
     */
    hayImpresoraDeRecibos: Boolean = true,
    onConfigurarImpresora: (() -> Unit)? = null,
    /** Se revisa al entrar a la pantalla: la impresora pudo agregarse o quitarse desde la venta anterior. */
    onRevisarImpresora: (() -> Unit)? = null,
    customerName: String? = null,
    customerResultMessage: String? = null,
    onClearCustomerResult: (() -> Unit)? = null,
    onAddCustomer: (() -> Unit)? = null,
    /** Sellos tardíos: qué pasó con el sello de esta venta. null = nada que decir. */
    renglonDelSello: RenglonDelSello? = null,
    /**
     * «Ofrecer recibo» (`showReceiptScreen`) de la copia del cobro. Apagado no se componen «Enviar por correo» ni «Enviar
     * por WhatsApp»; «Imprimir recibo» y «Venta nueva» no cambian, ni el ticket impreso. Igual que iOS (`PaymentSuccessView`).
     */
    offerReceipt: Boolean = true,
    onDone: () -> Unit,
    saldoPagado: com.avoqado.pos.giftcards.data.CobroConSaldo? = null,
    accionesDeRedHabilitadas: Boolean = true,
    /**
     * Venta de tarjetas de regalo ya cobrada: este recibo es sólo la constancia del pago y la tarjeta sale en el siguiente
     * paso (`onDone`). En vez de «Venta nueva», que no lo sugiere, va un botón que lo dice.
     */
    entregarTarjeta: Boolean = false,
    /**
     * E1 (recorrido real de la máquina, el FAIL): lo que la máquina le quedó a deber al cliente, con su folio («Te debemos $X de cambio…» o
     * «Revisar en el panel»). Sin esto la pantalla sólo decía «$280.00 Efectivo» y, sin papel, el cliente se iba sin saberlo.
     */
    avisoDeLaMaquina: String? = null,
    cuentaMixta: com.avoqado.pos.payment.domain.EstadoDeLaCuenta? = null,
    comprobantes: Map<String, String> = emptyMap(),
    onImprimirComprobante: ((String) -> Unit)? = null,
) {
    var showWhatsAppInput by remember { mutableStateOf(false) }
    var whatsAppPhoneDigits by remember { mutableStateOf("") }
    var whatsAppCountry by remember { mutableStateOf<Country>(Countries.byIso("MX")) }
    var showEmailInput by remember { mutableStateOf(false) }
    var emailAddress by remember { mutableStateOf("") }
    var showNoPrinterDialog by remember { mutableStateOf(false) }
    var showTerminalPrintDialog by remember { mutableStateOf(false) }

    // Combine result messages for display (customer/whatsApp/email/print)
    val visiblePrintResult = printResultMessage?.takeUnless { it == LOCAL_PRINTER_UNAVAILABLE }
    val resultMessage = customerResultMessage ?: whatsAppResultMessage ?: emailResultMessage ?: visiblePrintResult
    val isResultSuccess = resultMessage == "Ticket enviado por WhatsApp" ||
        resultMessage == "Ticket enviado por correo" ||
        resultMessage == "Ticket impreso" ||
        resultMessage == "Ticket impreso en la terminal" ||
        resultMessage?.startsWith("Cliente agregado") == true

    androidx.compose.runtime.LaunchedEffect(Unit) { onRevisarImpresora?.invoke() }

    androidx.compose.runtime.LaunchedEffect(printResultMessage, canPrintOnTerminal) {
        if (printResultMessage == LOCAL_PRINTER_UNAVAILABLE && canPrintOnTerminal) {
            showTerminalPrintDialog = true
        }
    }

    // POS de Windows (founder, 19-oct): Esc = «Venta nueva». Con un diálogo de recibo abierto, Esc es del diálogo.
    AtajoDeTeclado(Key.Escape) { onDone() }

    androidx.compose.material3.Scaffold(
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.xl,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!entregarTarjeta) {
                    Text(
                        text = "Venta nueva",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        textDecoration = TextDecoration.Underline,
                        modifier = Modifier
                            .salidaConDobleClic(LocalEsEscritorio.current, onClick = onDone)
                            .padding(vertical = AvoqadoTheme.spacing.xs),
                    )
                    TeclaDeAtajo("Esc", Modifier.padding(start = AvoqadoTheme.spacing.sm))
                    }
                }
                if (onAddCustomer != null) {
                    // Con cliente ya puesto esto es una ETIQUETA, no un botón:
                    // subrayarlo e invitar al toque hacía pensar que faltaba
                    // algo. Mismo criterio que iOS (PaymentResultViews.swift).
                    val hasCustomer = customerName != null
                    Text(
                        text = customerName ?: "Agregar cliente",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        textDecoration = if (hasCustomer) null else TextDecoration.Underline,
                        modifier = Modifier
                            .then(
                                if (hasCustomer) Modifier else Modifier.clickable(onClick = onAddCustomer),
                            )
                            .padding(vertical = AvoqadoTheme.spacing.xs),
                    )
                }
            }
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .padding(vertical = AvoqadoTheme.spacing.lg)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!accionesDeRedHabilitadas) Text(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SIN_RED)

            // Cobro hecho sin red: lo que la cola dice de él AHORA, no lo que decía al cobrar.
            val avisoDeCola = when (sincronizacion) {
                SincronizacionDelCobro.NINGUNA -> null
                SincronizacionDelCobro.PENDIENTE ->
                    Triple(Icons.Filled.CloudOff, Warning, "Se sincronizará cuando haya conexión")
                SincronizacionDelCobro.REGISTRANDO ->
                    Triple(Icons.Filled.Info, com.avoqado.pos.designsystem.theme.Info, "Registrando la venta…")
                SincronizacionDelCobro.SINCRONIZADA ->
                    Triple(Icons.Filled.CheckCircle, com.avoqado.pos.designsystem.theme.Success, "Venta sincronizada")
                SincronizacionDelCobro.RECHAZADA ->
                    Triple(
                        Icons.Filled.Error,
                        com.avoqado.pos.designsystem.theme.Error,
                        "No se pudo sincronizar esta venta. Revísala en Pendientes.",
                    )
            }
            if (avisoDeCola != null) {
                val (icono, color, texto) = avisoDeCola
                Surface(
                    color = color.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    modifier = Modifier
                        .widthIn(max = ANCHO_DEL_RECIBO)
                        .fillMaxWidth()
                        .padding(bottom = AvoqadoTheme.spacing.lg),
                ) {
                    Row(
                        modifier = Modifier.padding(AvoqadoTheme.spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    ) {
                        Icon(
                            icono,
                            contentDescription = null,
                            tint = color,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = texto,
                            style = MaterialTheme.typography.bodySmall,
                            color = color,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

            Text(
                text = formatMoney(totalCents / 100.0),
                style = MaterialTheme.typography.displayMedium,
                fontWeight = FontWeight.SemiBold,
            )

            if (cuentaMixta == null) {
                lineaDeRedondeo?.let {
                    Text(text = it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    text = methodLabel ?: method.displayName,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // 30-nov (founder: «este UI está horrible»): lo urgente va primero. El cambio por entregar sale arriba de los pagos,
            // y los pagos ya no repiten «Cambio $X» (lo dice el aviso).
            if (avisoDeCambioDeMesa != null) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                Box(Modifier.widthIn(max = ANCHO_DEL_RECIBO).fillMaxWidth()) { avisoDeCambioDeMesa() }
            }

            // Codex recibo r2 #2: lo que el aviso ya dijo en esta pantalla, aunque «Listo» lo haya quitado. Tras entregarlo, el
            // cambio no reaparece en la fila.
            var avisados by remember { mutableStateOf(emptyList<PaymentFlowViewModel.CambioDeMesa>()) }
            val yaAvisados = juntarAvisados(avisados, cambiosDelAviso)
            SideEffect { avisados = yaAvisados }
            if (cuentaMixta != null) {
                Column(Modifier.widthIn(max = ANCHO_DEL_RECIBO).fillMaxWidth().padding(top = AvoqadoTheme.spacing.lg, bottom = AvoqadoTheme.spacing.md)) {
                    FilasDePagos(
                        cuentaMixta, comprobantes, onImprimirComprobante,
                        habilitarImpresion = accionesDeRedHabilitadas && !isPrintingReceipt,
                        mostrarAjuste = true,
                        cambiosYaAvisados = yaAvisados,
                    )
                }
            }

            saldoPagado?.let { saldo ->
                if (saldo.orderRemaining > 0) Text(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.cobroConfirmadoFaltan(kotlin.math.round(saldo.orderRemaining * 100).toInt()))
                saldo.redeemed.forEach { tarjeta ->
                    Text("•••• ${tarjeta.last4} · ${com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SALDO_DISPONIBLE}: ${formatMoney(tarjeta.balanceAfter)}",
                        style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (avisoDeCambioDeMesa == null && method == PaymentMethod.CASH && methodLabel == null && changeCents > 0) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = "Cambio: ${formatMoney(changeCents / 100.0)}",
                    style = MaterialTheme.typography.titleLarge,
                    color = Success,
                )
            }

            avisoDeLaMaquina?.let { com.avoqado.pos.maquina.ui.AvisoDeLaDeuda(it) }

            if (entregarTarjeta) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                com.avoqado.pos.designsystem.components.PrimaryButton(
                    text = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.ENTREGAR_TARJETA,
                    onClick = onDone,
                    modifier = Modifier.widthIn(max = ANCHO_DEL_RECIBO),
                    fullWidth = true,
                    tecla = "Esc",
                )
            }

            // Success receipt-send confirmation (errors are shown via AvoqadoErrorToast below)
            if (resultMessage != null && isResultSuccess) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Surface(
                    color = Success.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    modifier = Modifier
                        .widthIn(max = ANCHO_DEL_RECIBO)
                        .fillMaxWidth(),
                ) {
                    Text(
                        text = resultMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = Success,
                        modifier = Modifier.padding(AvoqadoTheme.spacing.md),
                    )
                }
            }

            // Renglón del sello (sellos tardíos). Va APARTE del aviso de arriba: «Imprimir» o «Enviar» lo reemplazan,
            // y el cajero tiene que seguir viendo si la venta sumó. Verde sólo si SÍ sumó; un motivo («Ya recibió su
            // sello de hoy») es información, no éxito.
            if (renglonDelSello != null) {
                Spacer(
                    modifier = Modifier.height(
                        if (resultMessage != null && isResultSuccess) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.md,
                    ),
                )
                // Si SÍ sumó: la tarjetita (sellos llenos, los que faltan y el premio). Los motivos siguen en texto.
                val tarjeta = renglonDelSello.tarjeta
                if (tarjeta != null) {
                    TarjetaDeSellos(
                        tarjeta = tarjeta,
                        modifier = Modifier
                            .widthIn(max = ANCHO_DEL_RECIBO)
                            .fillMaxWidth(),
                    )
                } else {
                    Surface(
                        color = if (renglonDelSello.positivo) Success.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                        modifier = Modifier
                            .widthIn(max = ANCHO_DEL_RECIBO)
                            .fillMaxWidth(),
                    ) {
                        Text(
                            text = renglonDelSello.texto,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (renglonDelSello.positivo) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(AvoqadoTheme.spacing.md),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

            Column(
                modifier = Modifier
                    .widthIn(max = ANCHO_DEL_RECIBO)
                    .fillMaxWidth(),
            ) {
                // D39 (Flautas, 21-nov): con sólo el enlace «Venta nueva» la cajera creía que tenía que imprimir. «Sin
                // recibo» va PRIMERO, como el «No receipt» de Toast, y hace lo mismo que «Venta nueva». En la venta de
                // tarjetas de regalo no: ahí la salida es «Entregar tarjeta».
                if (!entregarTarjeta) {
                    ReceiptOptionRow(
                        icon = rememberVectorPainter(Icons.Filled.Block),
                        title = "Sin ticket",
                        onClick = onDone,
                        esSalida = true,
                    )
                    HorizontalDivider(modifier = Modifier.padding(start = 48.dp))
                }

                ReceiptOptionRow(
                    icon = rememberVectorPainter(Icons.Filled.Print),
                    title = if (isPrintingReceipt) "Imprimiendo..." else "Imprimir ticket",
                    detalle = if (!hayImpresoraDeRecibos && !isPrintingReceipt) "Sin impresora · Configurar" else null,
                    enabled = !isPrintingReceipt,
                    onClick = {
                        if (!hayImpresoraDeRecibos && onConfigurarImpresora != null) {
                            showNoPrinterDialog = true
                        } else if (onPrintReceipt != null) {
                            onClearCustomerResult?.invoke()
                            onClearPrintResult?.invoke()
                            onClearWhatsAppResult?.invoke()
                            onClearEmailResult?.invoke()
                            onPrintReceipt.invoke()
                        } else {
                            showNoPrinterDialog = true
                        }
                    },
                )
                HorizontalDivider(modifier = Modifier.padding(start = 48.dp))

                // «Ofrecer recibo» apagado: sin envío. «Sin recibo», imprimir y «Venta nueva» siguen (igual que iOS).
                if (offerReceipt) {
                    // Cobro en cola: por qué todavía no se manda, o dónde sí (sincronizada, pero este aparato ya no sabe qué pago es).
                    val porQueNoSeManda = if (canSendReceipt) null else when (sincronizacion) {
                        SincronizacionDelCobro.PENDIENTE, SincronizacionDelCobro.REGISTRANDO -> "Al sincronizar"
                        SincronizacionDelCobro.SINCRONIZADA -> "Desde Ventas"
                        SincronizacionDelCobro.NINGUNA, SincronizacionDelCobro.RECHAZADA -> null
                    }
                    ReceiptOptionRow(
                        detalle = porQueNoSeManda,
                        icon = rememberVectorPainter(Icons.Filled.Email),
                        title = when {
                            isSendingEmail -> "Enviando ticket por correo..."
                            cuentaMixta == null -> "Enviar por correo"
                            else -> "Enviar último pago por correo"
                        },
                        enCurso = isSendingEmail,
                        enabled = accionesDeRedHabilitadas && canSendReceipt && onSendEmail != null,
                        onClick = {
                            onClearCustomerResult?.invoke()
                            onClearEmailResult?.invoke()
                            onClearWhatsAppResult?.invoke()
                            emailAddress = ""
                            showEmailInput = true
                        },
                    )
                    HorizontalDivider(modifier = Modifier.padding(start = 48.dp))

                    ReceiptOptionRow(
                        detalle = porQueNoSeManda,
                        icon = painterResource(R.drawable.ic_whatsapp),
                        title = when {
                            isSendingWhatsApp -> "Enviando ticket por WhatsApp..."
                            cuentaMixta == null -> "Enviar por WhatsApp"
                            else -> "Enviar último pago por WhatsApp"
                        },
                        enCurso = isSendingWhatsApp,
                        enabled = accionesDeRedHabilitadas && canSendReceipt && onSendWhatsApp != null,
                        onClick = {
                            onClearCustomerResult?.invoke()
                            onClearWhatsAppResult?.invoke()
                            onClearEmailResult?.invoke()
                            whatsAppPhoneDigits = ""
                            showWhatsAppInput = true
                        },
                    )
                    HorizontalDivider(modifier = Modifier.padding(start = 48.dp))
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
        }
    }

    val contactoOculto = if (showWhatsAppInput || showEmailInput) contactoOcultoDelCliente() else null

    // WhatsApp phone input dialog
    if (showWhatsAppInput) {
        WhatsAppReceiptDialog(
            title = if (cuentaMixta == null) "Enviar ticket por WhatsApp" else "Enviar ticket del último pago",
            description = if (!accionesDeRedHabilitadas) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SIN_RED else "Selecciona el país y escribe el número del cliente",
            country = whatsAppCountry,
            onCountryChange = { whatsAppCountry = it },
            digits = whatsAppPhoneDigits,
            onDigitsChange = { whatsAppPhoneDigits = it },
            isSending = isSendingWhatsApp,
            onConfirm = {
                val digits = whatsAppPhoneDigits.trim()
                // Sólo un número completo de su país (hz:nube0000:na519219): antes «55918739221» salía a «+5255918739221».
                if (accionesDeRedHabilitadas && telefonoCompleto(digits, whatsAppCountry.dialCode)) {
                    onSendWhatsApp?.invoke("+${whatsAppCountry.dialCode}$digits")
                    if (cerrarDialogoDeRecibo(true)) showWhatsAppInput = false
                }
            },
            onAlCliente = {
                onSendWhatsAppAlCliente()
                if (cerrarDialogoDeRecibo(true)) showWhatsAppInput = false
            }.takeIf { accionesDeRedHabilitadas && contactoOculto?.telefono == true },
            onDismiss = { if (!isSendingWhatsApp) showWhatsAppInput = false },
            confirmEnabled = accionesDeRedHabilitadas && telefonoCompleto(whatsAppPhoneDigits.trim(), whatsAppCountry.dialCode) && !isSendingWhatsApp,
            dismissEnabled = !isSendingWhatsApp,
        )
    }

    // Email input dialog
    if (showEmailInput) {
        ReceiptInputDialog(
            title = if (cuentaMixta == null) "Enviar ticket por correo" else "Enviar ticket del último pago",
            description = if (!accionesDeRedHabilitadas) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SIN_RED else "Ingresa el correo electrónico del cliente",
            placeholder = "cliente@ejemplo.com",
            value = emailAddress,
            onValueChange = { emailAddress = it },
            isSending = isSendingEmail,
            onConfirm = {
                val email = emailAddress.trim()
                if (accionesDeRedHabilitadas && email.isNotEmpty()) {
                    onSendEmail?.invoke(email)
                    if (cerrarDialogoDeRecibo(true)) showEmailInput = false
                }
            },
            onAlCliente = {
                onSendEmailAlCliente()
                if (cerrarDialogoDeRecibo(true)) showEmailInput = false
            }.takeIf { accionesDeRedHabilitadas && contactoOculto?.correo == true },
            onDismiss = { if (!isSendingEmail) showEmailInput = false },
            confirmEnabled = accionesDeRedHabilitadas && emailAddress.trim().isNotEmpty() && !isSendingEmail,
            dismissEnabled = !isSendingEmail,
            keyboardType = KeyboardType.Email,
        )
    }

    // Sin red (o venta aún sin sincronizar) al agregar cliente: ÁMBAR, no rojo — es un estado, no una falla.
    val esAvisoSinRed = resultMessage == TextosDelSello.SIN_RED_AL_AGREGAR_CLIENTE ||
        resultMessage == TextosDelSello.VENTA_SIN_SINCRONIZAR
    if (resultMessage != null && esAvisoSinRed) {
        AvoqadoWarningToast(
            message = resultMessage,
            durationMs = 5_000L,
            onDismiss = { onClearCustomerResult?.invoke() },
        )
    }

    // Error feedback (printer/email/WhatsApp failures) — reusable red toast
    if (resultMessage != null && !isResultSuccess && !esAvisoSinRed) {
        AvoqadoErrorToast(
            message = resultMessage,
            durationMs = 6_000L, // «El ticket no salió: la terminal está cobrando con tarjeta. Inténtalo otra vez…» no se lee en 2.2 s (hz:16b4e757:D8)
            onDismiss = {
                onClearCustomerResult?.invoke()
                onClearPrintResult?.invoke()
                onClearEmailResult?.invoke()
                onClearWhatsAppResult?.invoke()
            },
        )
    }

    // No printer configured dialog
    if (showNoPrinterDialog) {
        val enTerminal = canPrintOnTerminal && onPrintOnTerminalReceipt != null
        AvoqadoDialog(
            title = "Sin impresora de tickets",
            description = if (enTerminal) {
                "Esta caja no tiene impresora de tickets. Imprímelo en la terminal o configura una impresora."
            } else {
                "Esta caja no tiene impresora de tickets. Configura una para imprimir tickets y abrir el cajón."
            },
            onDismiss = { showNoPrinterDialog = false },
            actionButton = {
                Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    if (enTerminal) {
                        PrimaryButton(
                            text = if (isPrintingReceipt) "Imprimiendo..." else "Imprimir en la terminal",
                            onClick = {
                                showNoPrinterDialog = false
                                onClearPrintResult?.invoke()
                                onPrintOnTerminalReceipt?.invoke()
                            },
                            enabled = !isPrintingReceipt,
                            fullWidth = true,
                        )
                    }
                    if (onConfigurarImpresora != null) {
                        val configurar = {
                            showNoPrinterDialog = false
                            onConfigurarImpresora()
                        }
                        if (enTerminal) {
                            OutlinedButton(onClick = configurar, modifier = Modifier.fillMaxWidth()) { Text("Configurar impresora") }
                        } else {
                            PrimaryButton(text = "Configurar impresora", onClick = configurar, fullWidth = true)
                        }
                    } else {
                        PrimaryButton(text = "Entendido", onClick = { showNoPrinterDialog = false }, fullWidth = true)
                    }
                }
            },
        ) {
            Icon(
                imageVector = Icons.Filled.Print,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }

    if (showTerminalPrintDialog) {
        AvoqadoDialog(
            title = "Sin impresora local",
            description = if (!accionesDeRedHabilitadas) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SIN_RED else "No hay una impresora de tickets disponible en este dispositivo.",
            onDismiss = {
                showTerminalPrintDialog = false
                onClearPrintResult?.invoke()
            },
            actionButton = {
                PrimaryButton(
                    text = if (isPrintingReceipt) "Imprimiendo..." else "Imprimir en TPV",
                    onClick = {
                        if (!accionesDeRedHabilitadas) return@PrimaryButton
                        if (cerrarDialogoDeRecibo(true)) showTerminalPrintDialog = false
                        onClearPrintResult?.invoke()
                        onPrintOnTerminalReceipt?.invoke()
                    },
                    enabled = accionesDeRedHabilitadas && !isPrintingReceipt && onPrintOnTerminalReceipt != null,
                    fullWidth = true,
                )
            },
        ) {
            Icon(
                imageVector = Icons.Filled.Print,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

// MARK: - Reusable Input Dialogs

@Composable
private fun ReceiptInputDialog(
    title: String,
    description: String,
    placeholder: String,
    value: String,
    onValueChange: (String) -> Unit,
    isSending: Boolean,
    onConfirm: () -> Unit,
    onAlCliente: (() -> Unit)?,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean,
    dismissEnabled: Boolean,
    keyboardType: KeyboardType,
) {
    AvoqadoDialog(
        title = title,
        description = description,
        onDismiss = onDismiss,
        dismissOnClickOutside = dismissEnabled,
        actionButton = {
            PrimaryButton(
                text = if (isSending) "Enviando..." else "Enviar",
                onClick = onConfirm,
                enabled = confirmEnabled,
                isLoading = isSending,
                fullWidth = true,
            )
        },
    ) {
        BotonAlContactoDelCliente(TEXTO_AL_CORREO_DEL_CLIENTE, onAlCliente, enabled = !isSending)
        AvoqadoPillTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            modifier = Modifier.campoQueManda(editable = !isSending, listo = confirmEnabled && correoCompleto(value), mandar = onConfirm),
            enabled = !isSending,
            keyboardType = keyboardType,
        )
    }
}

internal const val TEXTO_AL_CORREO_DEL_CLIENTE = "Enviar al correo del cliente"
internal const val TEXTO_AL_TELEFONO_DEL_CLIENTE = "Enviar al teléfono del cliente"

/** Arriba del campo del recibo, en «Cobro exitoso» y en Transacciones: manda al contacto que quien cobra no ve. Sin [onClick] no sale. */
@Composable
internal fun BotonAlContactoDelCliente(texto: String, onClick: (() -> Unit)?, enabled: Boolean) {
    if (onClick == null) return
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        // El borde de siempre no se distingue sobre la ventana en oscuro, y parecía un letrero.
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurfaceVariant),
        modifier = Modifier.fillMaxWidth().heightIn(min = AvoqadoTheme.dimensions.buttonLarge),
    ) { Text(texto, style = MaterialTheme.typography.titleMedium) }
    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
}

@Composable
private fun WhatsAppReceiptDialog(
    title: String,
    description: String,
    country: Country,
    onCountryChange: (Country) -> Unit,
    digits: String,
    onDigitsChange: (String) -> Unit,
    isSending: Boolean,
    onConfirm: () -> Unit,
    onAlCliente: (() -> Unit)?,
    onDismiss: () -> Unit,
    confirmEnabled: Boolean,
    dismissEnabled: Boolean,
) {
    AvoqadoDialog(
        title = title,
        description = description,
        onDismiss = onDismiss,
        dismissOnClickOutside = dismissEnabled,
        actionButton = {
            PrimaryButton(
                text = if (isSending) "Enviando..." else "Enviar",
                onClick = onConfirm,
                enabled = confirmEnabled,
                isLoading = isSending,
                fullWidth = true,
            )
        },
    ) {
        BotonAlContactoDelCliente(TEXTO_AL_TELEFONO_DEL_CLIENTE, onAlCliente, enabled = !isSending)
        AvoqadoPhoneInput(
            country = country,
            onCountryChange = onCountryChange,
            digits = digits,
            onDigitsChange = onDigitsChange,
            enabled = !isSending,
            placeholder = "Número",
            campo = Modifier.campoQueManda(editable = !isSending, listo = confirmEnabled, mandar = onConfirm),
        )
    }
}

/**
 * D20 (WINDOWS): «Sin recibo» y «Venta nueva» cierran esta pantalla al primer clic, y el 2.º clic de un doble clic caía en la
 * venta nueva («+ Nota» del Teclado abría «Agregar nota»). En Windows el botón se queda el doble clic y sale una vez; el clic
 * suelto espera lo que dura un doble clic (~0.3 s). En Android, el clic de siempre.
 */
@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.salidaConDobleClic(enWindows: Boolean, enabled: Boolean = true, onClick: () -> Unit): Modifier =
    if (enWindows) combinedClickable(enabled = enabled, onDoubleClick = onClick, onClick = onClick)
    else clickable(enabled = enabled, onClick = onClick)

// MARK: - Receipt Option Row (matching iOS)

@Composable
private fun ReceiptOptionRow(
    icon: Painter,
    title: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    /** D2: a la derecha, en ámbar (p. ej. «Sin impresora · Configurar»). */
    detalle: String? = null,
    /** D20: cierra esta pantalla («Sin recibo»): en Windows se queda con el doble clic. */
    esSalida: Boolean = false,
    /** hz:20bf198f:D6: trabajando (con internet malo tarda ~25 s): gira a la derecha, se lee completo y no se puede tocar otra vez. */
    enCurso: Boolean = false,
) {
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    }
    val titleColor = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (esSalida) Modifier.salidaConDobleClic(LocalEsEscritorio.current, enabled, onClick)
                else Modifier.clickable(enabled = enabled && !enCurso, onClick = onClick),
            )
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        Icon(
            painter = icon,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = contentColor,
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = titleColor,
            modifier = Modifier.weight(1f),
        )
        if (detalle != null) {
            Text(text = detalle, style = MaterialTheme.typography.bodySmall, color = Warning)
        }
        if (enCurso) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        } else Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = contentColor,
        )
    }
}

// MARK: - Payment Processing View

/** Lo que «Cancelar» tarda en aceptar toques al aparecer (Chrome espera lo mismo: precedente «Toques impacientes al cobrar», 23-dic). */
private const val PAUSA_TOQUE_REPETIDO_MS = 500L

@Composable
fun PaymentProcessingView(
    /** Sólo con el cobro ya en la terminal. Un efectivo o una orden que se registra no espera a ninguna (iOS: «Procesando…»). */
    esperandoTerminal: Boolean,
    onCancel: (() -> Unit)? = null,
    title: String? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AvoqadoBrandLoader(size = 96.dp)

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Text(
            text = title ?: "Procesando pago...",
            style = MaterialTheme.typography.headlineMedium,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        if (esperandoTerminal) {
            Text(
                text = "Esperando respuesta de la terminal",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (onCancel != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))

            // hz:afea9bc6:D3: sale justo donde estaba «Reintentar»; el segundo toque de quien toca dos veces no cancela la venta.
            var yaResponde by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(PAUSA_TOQUE_REPETIDO_MS)
                yaResponde = true
            }
            TextButton(onClick = { if (yaResponde) onCancel() }) {
                Text(
                    text = "Cancelar",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

// MARK: - Payment Error View

@Composable
fun PaymentErrorView(
    message: String,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    /**
     * Falta de red, no un fallo del cobro: se dice «Sin conexión» con el ícono de wifi, como el
     * selector de terminal. Sin red es un estado normal (regla «todo funciona sin red»), no un error.
     */
    sinRed: Boolean = false,
    /** D58: no se cobró y nadie rechazó (p. ej. se canceló en la terminal): «No se cobró» en gris, no «Error en el pago». */
    noSeCobro: Boolean = false,
    /**
     * D14 (hz:87f4b879:D14): la venta necesita a un gerente (su PIN o su sesión). Tampoco es una falla del cobro: gris, «Lo autoriza un
     * gerente». Con [retryLabel] `null` no hay nada que reintentar y la salida ([cancelLabel]) es el botón principal.
     */
    pideGerente: Boolean = false,
    /**
     * C1 (22-oct): «Revisar ese cobro» — la terminal (o la venta) la ocupa otro cobro y se puede consultar cómo quedó.
     * `null` ⇒ no se ofrece (cualquier otro error, o el servidor no dijo cuál es).
     */
    onRevisarCobro: (() -> Unit)? = null,
    retryLabel: String? = "Reintentar",
    cancelLabel: String = "Cancelar",
    titleLabel: String? = null,
    accionesDeRedHabilitadas: Boolean = true,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (!accionesDeRedHabilitadas) Text(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SIN_RED)
        Icon(
            when {
                sinRed -> Icons.Filled.WifiOff
                pideGerente -> Icons.Filled.Lock
                noSeCobro -> Icons.Filled.Info
                else -> Icons.Filled.Error
            },
            contentDescription = titleLabel ?: when {
                sinRed -> "Sin conexión"
                pideGerente -> "Lo autoriza un gerente"
                noSeCobro -> "No se cobró"
                else -> "Error"
            },
            tint = if (sinRed || pideGerente || noSeCobro) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(80.dp),
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Text(
            text = titleLabel ?: when {
                sinRed -> "Sin conexión"
                pideGerente -> "Lo autoriza un gerente"
                noSeCobro -> "No se cobró"
                else -> "Error en el pago"
            },
            style = MaterialTheme.typography.headlineLarge,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))

        if (retryLabel != null) {
            PrimaryButton(
                text = retryLabel,
                onClick = onRetry,
                enabled = accionesDeRedHabilitadas,
                modifier = Modifier.sinTeclasDeClic(LocalEsEscritorio.current),
            )
        } else {
            // D14: sin nada que reintentar, la única salida es el botón principal (no cobra: puede responder al teclado).
            PrimaryButton(text = cancelLabel, onClick = onCancel)
        }

        // C1: la salida de «Terminal ocupada». Sólo consulta (nunca cobra): abre «Cobro sin confirmar» sobre el cobro
        // que ocupa, con «Volver a consultar» y «Ya revisé la terminal: no se cobró».
        if (onRevisarCobro != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            OutlinedButton(
                onClick = onRevisarCobro,
                // Acotado como el resto de la pantalla: en una tablet de 1920 px una píldora de lado a lado se pierde.
                modifier = Modifier.widthIn(max = 400.dp),
            ) {
                Text(CardChargeDecision.REVISAR_ESE_COBRO)
            }
        }

        if (retryLabel != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            TextButton(onClick = onCancel) {
                Text(cancelLabel)
            }
        }
    }
}

// MARK: - Cobro no confirmado (ni éxito ni fracaso)

/**
 * 🔴 El tercer desenlace. Se muestra cuando NO se pudo determinar si la tarjeta se cobró:
 * fallo de transporte, plazo de espera vencido o server inalcanzable justo donde la terminal
 * ya pudo haber cobrado.
 *
 * Reglas de esta pantalla:
 *  - NO dice "Error": no consta que haya fallado (y decirlo produjo un doble cobro real).
 *  - La acción destacada es la SEGURA: volver a consultar, que jamás cobra.
 *  - "Cobrar de nuevo" existe —el negocio no se puede quedar parado— pero SÓLO tras una
 *    advertencia explícita del riesgo, confirmada por el cajero.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun PaymentUndeterminedView(
    message: String,
    isChecking: Boolean,
    onRecheck: () -> Unit,
    onChargeAgain: () -> Unit,
    /** «Salir (queda pendiente)»: el cajero se va y NO se borra nada. */
    onSalir: () -> Unit,
    /** D10: «Volver a esta venta» cuando salir regresa a la que se estaba cobrando. */
    botonSalir: String = CancelacionDeCobro.BOTON_SALIR_PENDIENTE,
    /**
     * «Cancelar la venta»: cancela el cobro y, cuando conste que no se cobró, la venta.
     *
     * `null` cuando el cobro sin confirmar es de OTRA venta: esa orden no la creó este flujo y
     * cancelarla desde aquí borraría una cuenta que nadie pidió cancelar.
     */
    onCancelarVenta: (() -> Unit)? = null,
    /** El cobro sin confirmar quedó de otra venta: confirmarlo no paga la actual. */
    fromPreviousSale: Boolean = false,
    /** El servidor rechazó la declaración: su motivo se pinta en ÁMBAR para que se vea que contestó. */
    declaracionRechazada: Boolean = false,
    /**
     * «Ya revisé la terminal: no se cobró». `null` ⇒ el botón no se ofrece y la pantalla es
     * exactamente la de siempre (un APK nuevo contra un servidor que todavía no lo soporta).
     */
    onDeclararNoCobrado: (() -> Unit)? = null,
    /**
     * El monto DEL COBRO PENDIENTE (no el de la venta en curso), para que el diálogo diga sobre
     * cuál se está declarando. `null` cuando no consta: el texto dice «ese cobro».
     */
    montoDelCobro: String? = null,
    terminalLibreVentaEnDuda: Boolean = false,
    recheckLabel: String? = null,
    accionesDeRedHabilitadas: Boolean = true,
    /**
     * D11: quien la usa ya vuelve a preguntar solo cada 5 s (el cobro de la venta). Entonces «Volver a consultar» sobra: la
     * pantalla hace una sola pregunta y su botón es «No se cobró». El Cambio no consulta solo y conserva su botón.
     */
    consultaSola: Boolean = false,
) {
    var showLeaveWarning by remember { mutableStateOf(false) }
    var pedirConfirmacionDeclaracion by remember { mutableStateOf(false) }

    // 🔴 Sin esto, un "atrás" desmonta la pantalla y toda la ceremonia de la advertencia
    // desaparece en silencio. La llave vive en disco, así que salir NO pierde el cobro —
    // pero el cajero tiene que enterarse de que sigue sin confirmarse.
    androidx.activity.compose.BackHandler(enabled = !isChecking) {
        showLeaveWarning = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (!accionesDeRedHabilitadas) Text(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SIN_RED)
        Icon(
            Icons.Filled.HelpOutline,
            contentDescription = null,
            tint = Warning,
            modifier = Modifier.size(if (consultaSola) 56.dp else 80.dp),
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Text(
            text = when {
                CancelacionDeCobro.hablaDeTerminalLibre(terminalLibreVentaEnDuda, fromPreviousSale) -> CancelacionDeCobro.TERMINAL_LIBRE_VENTA_EN_DUDA
                consultaSola -> CancelacionDeCobro.tituloSinConfirmar(montoDelCobro, fromPreviousSale)
                fromPreviousSale -> "Cobro anterior sin confirmar"
                else -> "Cobro sin confirmar"
            },
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            // 🔴 El motivo de un RECHAZO va en ámbar: con el gris de siempre, la pantalla quedaba
            // idéntica tras tocar el botón y parecía que no había pasado nada (founder, 21-sep).
            color = if (declaracionRechazada) Warning else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 400.dp),
        )

        val preguntaSola = consultaSola && onDeclararNoCobrado != null
        if (preguntaSola) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
            QueHacerSegunLaTerminal()
            if (accionesDeRedHabilitadas) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = CancelacionDeCobro.CONSULTA_AUTOMATICA,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))

        // Acción segura: sólo pregunta, nunca cobra. Si ya se pregunta sola, no compite con la decisión del cajero.
        if (!preguntaSola) {
            PrimaryButton(
                text = if (isChecking) "Consultando..." else recheckLabel ?: "Volver a consultar",
                onClick = onRecheck,
                enabled = accionesDeRedHabilitadas && !isChecking,
                isLoading = isChecking,
            )
        }

        // 🔴 La salida que faltaba: el cajero MIRA la terminal y lo declara. No cobra — libera.
        if (onDeclararNoCobrado != null) {
            if (!preguntaSola) Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            BotonDeclararNoCobrado(
                enabled = accionesDeRedHabilitadas && !isChecking,
                onClick = { pedirConfirmacionDeclaracion = true },
                texto = if (CancelacionDeCobro.hablaDeTerminalLibre(terminalLibreVentaEnDuda, fromPreviousSale)) {
                    CancelacionDeCobro.NO_SE_COBRO_COBRAR_OTRA_VEZ
                } else {
                    CancelacionDeCobro.BOTON_DECLARAR_NO_COBRADO
                },
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        // 🔴 Dos salidas DISTINTAS, y confundirlas es lo que dejaba órdenes huérfanas: salir no
        // toca nada; cancelar la venta pide detener el cobro y sólo después cancela la cuenta.
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md, Alignment.CenterHorizontally)) {
            TextButton(onClick = onSalir, enabled = !isChecking) {
                Text(botonSalir, textAlign = TextAlign.Center)
            }

            if (onCancelarVenta != null) {
                TextButton(onClick = onCancelarVenta, enabled = !isChecking) {
                    Text(CancelacionDeCobro.BOTON_CANCELAR_VENTA, textAlign = TextAlign.Center)
                }
            }
        }
    }

    if (pedirConfirmacionDeclaracion && onDeclararNoCobrado != null) {
        DialogoDeclararNoCobrado(
            montoDelCobro = montoDelCobro,
            onConfirmar = onDeclararNoCobrado,
            onCerrar = { pedirConfirmacionDeclaracion = false },
            accionesDeRedHabilitadas = accionesDeRedHabilitadas,
            confirmarHabilitado = !isChecking,
        )
    }

    // Salir está permitido (bloquear la caja sería peor), pero nunca en silencio: se dice
    // que el cobro sigue sin confirmarse y que va a volver a aparecer.
    if (showLeaveWarning) {
        AvoqadoDialog(
            title = "El cobro sigue sin confirmarse",
            description = "Si sales ahora, este cobro queda pendiente y te lo volveremos a " +
                "mostrar la próxima vez que cobres. Revisa la terminal para saber si pasó.",
            onDismiss = { showLeaveWarning = false },
            actionButton = {
                PrimaryButton(
                    text = "Volver a consultar",
                    onClick = {
                        showLeaveWarning = false
                        onRecheck()
                    },
                    fullWidth = true,
                )
            },
        ) {
            Icon(
                imageVector = Icons.Filled.HelpOutline,
                contentDescription = null,
                tint = Warning,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/**
 * «Ya revisé la terminal: no se cobró». C2 (22-oct): lo comparten «Cobro sin confirmar» y «Cancelación pendiente», para
 * que se vea igual en las dos.
 *
 * Va en segundo plano visual (contorno ámbar, no botón primario) porque la acción recomendada sigue siendo consultar:
 * preguntar nunca se equivoca.
 */
@Composable
private fun BotonDeclararNoCobrado(
    enabled: Boolean,
    onClick: () -> Unit,
    texto: String = CancelacionDeCobro.BOTON_DECLARAR_NO_COBRADO,
) {
    // 🔴 Nada de pantalla completa: en una tablet de 1920 px dejaba una píldora de lado a lado con el
    // texto diminuto en el centro (founder, 21-sep, viéndolo en la D3). Se acota para alinear la columna.
    Box(modifier = Modifier.widthIn(max = 320.dp)) {
        PrimaryButton(text = texto, onClick = onClick, enabled = enabled, fullWidth = true)
    }
}

/** D11: qué hacer según lo que el cajero ve en la terminal. Lo que se pregunta, se contesta aquí mismo. */
@Composable
private fun QueHacerSegunLaTerminal() {
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs), modifier = Modifier.widthIn(max = 400.dp)) {
        listOf(
            CancelacionDeCobro.SI_DICE_APROBADO to CancelacionDeCobro.SI_DICE_APROBADO_QUE_HACER,
            CancelacionDeCobro.SI_NO_SE_COBRO to CancelacionDeCobro.SI_NO_SE_COBRO_QUE_HACER,
        ).forEach { (caso, queHacer) ->
            Text(
                text = androidx.compose.ui.text.buildAnnotatedString {
                    pushStyle(androidx.compose.ui.text.SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
                    append(caso)
                    pop()
                    append(" ")
                    append(queHacer)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/**
 * La confirmación de «Ya revisé la terminal: no se cobró». C2 (22-oct): sacada de [PaymentUndeterminedView] sin cambiar un
 * solo texto, para que «Cancelación pendiente» pida exactamente lo mismo.
 *
 * Declarar mueve el estado de una venta, así que nunca en un solo toque: se repite con todas sus letras QUÉ se está
 * afirmando y que queda firmado con su nombre.
 *
 * @param montoDelCobro el importe DEL COBRO que se declara; `null` ⇒ el texto dice «ese cobro».
 */
@Composable
internal fun DialogoDeclararNoCobrado(
    montoDelCobro: String?,
    onConfirmar: () -> Unit,
    onCerrar: () -> Unit,
    accionesDeRedHabilitadas: Boolean = true,
    confirmarHabilitado: Boolean = true,
) {
    AvoqadoDialog(
        title = CancelacionDeCobro.DECLARACION_TITULO,
        description = if (!accionesDeRedHabilitadas) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SIN_RED else CancelacionDeCobro.cuerpoDeLaDeclaracion(montoDelCobro),
        onDismiss = onCerrar,
        actionButton = {
            // Los dos botones en la MISMA ranura: `AvoqadoDialog` no tiene una secundaria, y
            // «Mejor no» tiene que estar a la vista — la X de la esquina no es una salida
            // evidente cuando lo que se pide es confirmar algo sobre dinero.
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                PrimaryButton(
                    text = CancelacionDeCobro.DECLARACION_CONFIRMAR,
                    enabled = accionesDeRedHabilitadas && confirmarHabilitado,
                    onClick = {
                        if (!accionesDeRedHabilitadas || !confirmarHabilitado) return@PrimaryButton
                        if (cerrarDialogoDeRecibo(true)) onCerrar()
                        onConfirmar()
                    },
                    fullWidth = true,
                )
                TextButton(onClick = onCerrar) {
                    Text(CancelacionDeCobro.DECLARACION_CANCELAR)
                }
            }
        },
    ) {
        Icon(
            imageVector = Icons.Filled.HelpOutline,
            contentDescription = null,
            tint = Warning,
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * C4 (22-oct, P4): el teclado donde un gerente teclea su PIN para que el mesero —sin `payments:reconcile-uncharged`—
 * declare «no se cobró». Lo pide el SERVIDOR (`SUPERVISOR_AUTHORIZATION_REQUIRED`); la tablet nunca decide quién puede.
 *
 * Reusa [ManagerOverrideSheet]: el mismo teclado, los mismos textos de error en línea, el mismo «tocar fuera no cancela».
 * Pero NO pasa por `ManagerOverrideCoordinator`: aquí no hay token de un solo uso. El PIN viaja en el CUERPO de la misma
 * declaración, que es lo que espera el servidor. Cerrarlo = la declaración falla como antes, con el motivo del servidor.
 */
@Composable
fun TecladoDelPinDeGerente(
    peticion: PeticionDePinDeGerente,
    onEnviar: suspend (String) -> OverrideResult,
    onCerrar: () -> Unit,
) {
    ManagerOverrideSheet(
        prompt = ManagerOverrideCoordinator.Prompt(
            id = peticion.id,
            permission = CancelacionDeCobro.PERMISO_DECLARAR_NO_COBRADO,
            actionLabel = PermissionLabels.of(CancelacionDeCobro.PERMISO_DECLARAR_NO_COBRADO),
        ),
        onSubmit = onEnviar,
        onDismiss = onCerrar,
        title = CancelacionDeCobro.PIN_DE_GERENTE_TITULO,
    )
}

// MARK: - Cancelación del cobro (§C.4)

/**
 * «Cancelando el cobro…»: la intención ya está guardada en el aparato y va camino a la terminal.
 *
 * Lleva salida a propósito: si la terminal tarda, el cajero no se puede quedar atrapado mirando un
 * loader con fila enfrente — la cancelación sigue sola aunque él se vaya.
 */
@Composable
fun CancelandoCobroView(onSalir: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AvoqadoBrandLoader(size = 96.dp)

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Text(
            text = CancelacionDeCobro.TEXTO_CANCELANDO,
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))

        TextButton(onClick = onSalir) {
            Text(CancelacionDeCobro.BOTON_SALIR_PENDIENTE)
        }
    }
}

/**
 * 🔴 «Cancelación pendiente» — ÁMBAR, nunca rojo: no falló nada, falta que CONSTE.
 *
 * La venta se cancela sola en cuanto el desenlace llegue (la intención vive en disco y se
 * reproduce sola), así que salir de aquí no pierde nada.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun CancelacionPendienteView(
    sinRed: Boolean,
    isChecking: Boolean,
    onVolverAConsultar: () -> Unit,
    onSalir: () -> Unit,
    /**
     * C2 (22-oct): «Ya revisé la terminal: no se cobró» sobre el cobro que se pidió cancelar. `null` ⇒ no se ofrece (la
     * intención es sólo de la orden: no hubo cobro que declarar) y la pantalla es la de siempre.
     */
    onDeclararNoCobrado: (() -> Unit)? = null,
    /** El importe DEL COBRO que se declara, para el diálogo; `null` ⇒ el texto dice «ese cobro». */
    montoDelCobro: String? = null,
    /** Lo que contestó la declaración cuando no liberó (motivo del servidor, sin red, sesión renovada); va en ámbar. */
    avisoDeDeclaracion: String? = null,
    /**
     * C2 (fix 1, I1): la declaración va en vuelo. Es lo ÚNICO que apaga el botón de declarar: que el coordinador esté
     * consultando ([isChecking]) no lo apaga, para que su consulta de fondo no deje el botón muerto.
     */
    declarando: Boolean = false,
    accionesDeRedHabilitadas: Boolean = true,
    /** D6: la terminal ya se soltó y la venta sigue en duda. Sólo cambia las palabras, y sólo si hay a qué declarar. */
    terminalLibre: Boolean = false,
) {
    var pedirConfirmacionDeclaracion by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (!accionesDeRedHabilitadas) Text(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.SIN_RED)
        Icon(
            Icons.Filled.HelpOutline,
            contentDescription = null,
            tint = Warning,
            modifier = Modifier.size(80.dp),
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Text(
            text = CancelacionDeCobro.TITULO_PENDIENTE,
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        Text(
            text = when {
                sinRed -> CancelacionDeCobro.CUERPO_SIN_RED
                terminalLibre && onDeclararNoCobrado != null -> CancelacionDeCobro.CUERPO_TERMINAL_LIBRE
                else -> CancelacionDeCobro.CUERPO_PENDIENTE
            },
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 400.dp),
        )

        // 🔴 La respuesta de la declaración, en ámbar: sin esto la pantalla quedaba idéntica tras el toque y el botón
        // parecía muerto (founder, 21-sep, en «Cobro sin confirmar»).
        if (avisoDeDeclaracion != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
            Text(
                text = avisoDeDeclaracion,
                style = MaterialTheme.typography.bodyLarge,
                color = Warning,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 400.dp),
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))

        // C2: la salida de Amaena (20-oct). El cajero mira la terminal y lo declara; si el servidor libera, la venta se
        // cancela sola por el camino de siempre (el coordinador), nunca desde aquí.
        // D11: igual que «Cobro sin confirmar», una sola decisión en grande. Aquí la consulta de fondo espera más entre
        // intentos, así que «Volver a consultar» se queda, pero en chico. Sin nada que declarar, es lo único que hay.
        if (onDeclararNoCobrado != null) {
            BotonDeclararNoCobrado(enabled = accionesDeRedHabilitadas && !declarando, onClick = { pedirConfirmacionDeclaracion = true })
        } else {
            PrimaryButton(
                text = CancelacionDeCobro.BOTON_VOLVER_A_CONSULTAR,
                onClick = onVolverAConsultar,
                enabled = accionesDeRedHabilitadas && !isChecking,
                isLoading = isChecking,
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md, Alignment.CenterHorizontally)) {
            if (onDeclararNoCobrado != null) {
                TextButton(onClick = onVolverAConsultar, enabled = accionesDeRedHabilitadas && !isChecking) {
                    Text(CancelacionDeCobro.BOTON_VOLVER_A_CONSULTAR, textAlign = TextAlign.Center)
                }
            }
            TextButton(onClick = onSalir, enabled = !isChecking) {
                Text(CancelacionDeCobro.BOTON_SALIR_PENDIENTE, textAlign = TextAlign.Center)
            }
        }
    }

    if (pedirConfirmacionDeclaracion && onDeclararNoCobrado != null) {
        DialogoDeclararNoCobrado(
            montoDelCobro = montoDelCobro,
            onConfirmar = onDeclararNoCobrado,
            onCerrar = { pedirConfirmacionDeclaracion = false },
            accionesDeRedHabilitadas = accionesDeRedHabilitadas,
            confirmarHabilitado = !declarando,
        )
    }
}

// MARK: - Payment Loading View

@Composable
fun PaymentLoadingView() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AvoqadoBrandLoader(size = 72.dp)

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

        Text(
            text = "Preparando pago...",
            style = MaterialTheme.typography.headlineMedium,
        )
    }
}

internal fun controlDeReciboDeTarjeta(cuenta: Boolean, conectado: Boolean, servidor: Boolean, disponible: Boolean): Boolean = disponible && (!cuenta || conectado && servidor)
internal fun cerrarDialogoDeRecibo(peticionDespachada: Boolean): Boolean = peticionDespachada

/** Lo que el aviso dijo antes más lo que dice ahora, una vez por pago. */
internal fun juntarAvisados(
    antes: List<PaymentFlowViewModel.CambioDeMesa>,
    ahora: List<PaymentFlowViewModel.CambioDeMesa>,
): List<PaymentFlowViewModel.CambioDeMesa> = (antes + ahora).distinctBy { it.paymentId }
