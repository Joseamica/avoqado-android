package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.TeclaDeAtajo
import com.avoqado.pos.designsystem.components.sinTeclasDeClic
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Info
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.UltimoPagoDeMesa
import com.avoqado.pos.printing.data.model.ReceiptData

internal fun montoEditable(disponible: Boolean, montoCents: Int, porPagarCents: Int): Boolean =
    disponible && porPagarCents > 0 && montoCents >= 0

internal fun montoValidoParaCobrar(montoCents: Int, porPagarCents: Int): Boolean =
    montoCents in 1..porPagarCents

@Composable
internal fun VistaDelPagoMixto(
    cabecera: @Composable (mostrarCuenta: Boolean) -> Unit,
    cuenta: @Composable () -> Unit,
    saldo: @Composable () -> Unit,
    cobro: @Composable (Modifier) -> Unit,
    pie: @Composable () -> Unit,
) {
    val espacio = AvoqadoTheme.spacing
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 701.dp) {
            Row(Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .weight(0.38f)
                        .fillMaxHeight()
                        .testTag("ResumenPagoMixto")
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = espacio.lg),
                ) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = espacio.lg)) {
                        cuenta()
                    }
                    saldo()
                }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier
                        .weight(0.62f)
                        .fillMaxHeight()
                        .testTag("EditorPagoMixto")
                        .padding(horizontal = espacio.lg),
                ) {
                    cabecera(false)
                    cobro(Modifier.weight(1f))
                    pie()
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(horizontal = espacio.lg)) {
                cabecera(true)
                cobro(Modifier.weight(1f).testTag("EditorPagoMixto"))
                pie()
                saldo()
            }
        }
    }
}

@Composable
internal fun PagosDelCobro(
    cuenta: EstadoDeLaCuenta,
    onPropina: (() -> Unit)?,
    tituloCuenta: String = "Cuenta",
    items: List<PaymentItem> = emptyList(),
    propinaPorCobrarCents: Int = 0,
    propinaHabilitada: Boolean = true,
    comprobantes: Map<String, String> = emptyMap(),
    onImprimirComprobante: ((String) -> Unit)? = null,
    habilitarImpresion: Boolean = true,
    mesero: String? = null,
) {
    val espacio = AvoqadoTheme.spacing
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(espacio.sm),
    ) {
        Text(tituloCuenta, style = MaterialTheme.typography.titleLarge)
        if (!mesero.isNullOrBlank()) {
            Text("Atiende $mesero", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (item in items) {
            RenglonDeImporte("${item.quantity} × ${item.name}", formatMoneyFromCents(item.lineTotal))
        }
        if (items.isNotEmpty()) HorizontalDivider()
        RenglonDeImporte("Cuenta", formatMoneyFromCents(cuenta.baseDeLaCuentaCents), destacado = true)
        val propinaCents = cuenta.propinaPagadaCents + propinaPorCobrarCents
        if (propinaCents > 0) RenglonDeImporte("Propina", formatMoneyFromCents(propinaCents))
        if (onPropina != null) {
            OutlinedButton(onClick = onPropina, enabled = propinaHabilitada, modifier = Modifier.fillMaxWidth()) {
                Text(if (propinaPorCobrarCents > 0) "Propina ✎" else "+ Agregar propina")
            }
        }
        if (propinaCents > 0) {
            RenglonDeImporte("Total", formatMoneyFromCents(cuenta.totalCents + propinaPorCobrarCents), destacado = true)
        }
        FilasDePagos(cuenta, comprobantes, onImprimirComprobante, habilitarImpresion)
    }
}

@Composable
internal fun SaldoDeMesa(
    porPagarCents: Int,
    pagadoCents: Int,
    incluyePropina: Boolean,
    finalizar: (() -> Unit)?,
    saldoPorConfirmar: Boolean = false,
) {
    val espacio = AvoqadoTheme.spacing
    Column(Modifier.fillMaxWidth().padding(bottom = espacio.sm), verticalArrangement = Arrangement.spacedBy(espacio.xxs)) {
        HorizontalDivider()
        RenglonDeImporte(
            when {
                saldoPorConfirmar -> "Último saldo consultado"
                incluyePropina -> "Por pagar (con propina)"
                else -> "Por pagar"
            },
            formatMoneyFromCents(porPagarCents),
            destacado = true,
            estiloMonto = MaterialTheme.typography.displaySmall,
        )
        if (pagadoCents > 0) {
            Text(
                "Ya pagado ${formatMoneyFromCents(pagadoCents)}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!saldoPorConfirmar) Button(
            onClick = { finalizar?.invoke() },
            enabled = finalizar != null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).sinTeclasDeClic(LocalEsEscritorio.current),
            shape = RoundedCornerShape(50),
        ) {
            Text("Finalizar cobro", style = MaterialTheme.typography.titleMedium)
            TeclaDeAtajo("F12", Modifier.padding(start = espacio.sm), color = androidx.compose.material3.LocalContentColor.current)
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.padding(start = espacio.sm))
        }
    }
}

@Composable
internal fun RevisionDelUltimoPagoDeMesa(
    pago: UltimoPagoDeMesa,
    terminalDisponible: Boolean,
    onCambiar: () -> Unit,
    modifier: Modifier = Modifier,
    registrando: Boolean = false,
    sinRed: Boolean = false,
    textoDelRegistro: String? = null,
    saldoPorConfirmar: Boolean = false,
) {
    val espacio = AvoqadoTheme.spacing
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = espacio.lg),
        verticalArrangement = Arrangement.spacedBy(espacio.md),
    ) {
        Text(
            when {
                saldoPorConfirmar -> "Pago registrado"
                registrando -> "Registrando pago…"
                else -> "Último pago por confirmar"
            },
            style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.semantics {
                heading()
                liveRegion = LiveRegionMode.Polite
            },
        )
        textoDelRegistro?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column(Modifier.padding(espacio.lg), verticalArrangement = Arrangement.spacedBy(espacio.sm)) {
                RenglonDeImporte(pago.etiqueta, formatMoneyFromCents(pago.montoCents), true, MaterialTheme.typography.displayMedium)
                HorizontalDivider()
                pago.nombreTerminal?.let { RenglonDeImporte("Terminal", it) }
                pago.recibidoCents?.let { RenglonDeImporte("Efectivo recibido", formatMoneyFromCents(it)) }
                if (pago.redondeoCents != 0) {
                    RenglonDeImporte("Redondeo", com.avoqado.pos.payment.domain.importeDeRedondeo(pago.redondeoCents))
                }
                pago.cambioCents?.takeIf { it > 0 }?.let {
                    AvisoDeCambioEnMesa("Cambio a devolver", formatMoneyFromCents(it))
                }
                if (!registrando) TextButton(onClick = onCambiar) {
                    Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(
                        "Cambiar último pago",
                        modifier = Modifier.padding(start = espacio.xs),
                        textDecoration = TextDecoration.Underline,
                    )
                }
            }
        }
        if (!registrando) {
            val texto = when {
                pago.nombreTerminal == null && sinRed -> "Al finalizar, el POS puede guardar el pago sin conexión y te mostrará el estado de la cuenta."
                pago.nombreTerminal == null -> "Al finalizar, el POS procesará este pago y te mostrará el estado de la cuenta."
                terminalDisponible -> "Al finalizar, se enviarán ${formatMoneyFromCents(pago.montoCents)} a la terminal ${pago.nombreTerminal}."
                else -> "La terminal ${pago.nombreTerminal} se desconectó. Puedes cambiar el último pago."
            }
            Text(texto, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun AvisoDeRechazoDelUltimoPago(
    motivo: String,
    onEntendido: () -> Unit,
) {
    val espacio = AvoqadoTheme.spacing
    val colores = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
        color = colores.errorContainer,
        contentColor = colores.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(start = espacio.md, end = espacio.xs),
            horizontalArrangement = Arrangement.spacedBy(espacio.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                motivo,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = onEntendido) {
                Text("Entendido", color = colores.onErrorContainer)
            }
        }
    }
}

@Composable
internal fun AvisoDeCambioEnMesa(etiqueta: String, monto: String) {
    val espacio = AvoqadoTheme.spacing
    Surface(shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md), color = Info.copy(alpha = 0.12f)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = espacio.md, vertical = espacio.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Payments, contentDescription = null, modifier = Modifier.padding(end = espacio.sm), tint = MaterialTheme.colorScheme.onSurface)
            RenglonDeImporte(etiqueta, monto, true, MaterialTheme.typography.displaySmall)
        }
    }
}

@Composable
internal fun FilasDePagos(
    cuenta: EstadoDeLaCuenta,
    comprobantes: Map<String, String>,
    onImprimirComprobante: ((String) -> Unit)?,
    habilitarImpresion: Boolean = true,
    mostrarAjuste: Boolean = false,
) {
    val espacio = AvoqadoTheme.spacing
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(espacio.xs),
    ) {
        Text("Pagos", style = MaterialTheme.typography.titleSmall)
        if (cuenta.pagos.isEmpty()) {
            Text("Aún no hay pagos.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (pago in cuenta.pagos) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = espacio.xs), horizontalArrangement = Arrangement.spacedBy(espacio.sm)) {
                Box(
                    Modifier.size(24.dp).background(Success.copy(alpha = 0.20f), RoundedCornerShape(50)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Check, contentDescription = "Pago registrado", tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(16.dp))
                }
                Column(Modifier.weight(1f)) {
                    RenglonDeImporte(pago.etiqueta, formatMoneyFromCents(pago.montoCents))
                    if (pago.redondeoCents != 0) {
                        RenglonDeImporte("Redondeo", com.avoqado.pos.payment.domain.importeDeRedondeo(pago.redondeoCents))
                    }
                    pago.recibidoCents?.let { recibido ->
                        val cambio = pago.cambioCents?.takeIf { it > 0 }?.let { " · Cambio ${formatMoneyFromCents(it)}" }.orEmpty()
                        Text("Recibido ${formatMoneyFromCents(recibido)}$cambio", style = MaterialTheme.typography.bodySmall)
                    }
                    val ultimos4 = comprobantes[pago.paymentId]
                    if (onImprimirComprobante != null && ultimos4 != null) {
                        BotonDeComprobanteDeTarjeta(ultimos4, habilitarImpresion) { onImprimirComprobante(pago.paymentId) }
                    }
                }
            }
        }
        if (mostrarAjuste) {
            val ajuste = cuenta.totalCents.toLong() - cuenta.pagos.sumOf { it.montoCents.toLong() }
            if (ajuste != 0L) RenglonDeImporte("Ajustes", formatMoney(ajuste / 100.0))
        }
    }
}

@Composable
internal fun BotonDeComprobanteDeTarjeta(ultimos4: String, habilitado: Boolean, onImprimir: () -> Unit) {
    TextButton(onClick = onImprimir, enabled = habilitado) {
        Text(if (ultimos4.isBlank()) "Imprimir comprobante de la tarjeta"
            else "Imprimir comprobante de la tarjeta ····$ultimos4")
    }
}

@Composable
internal fun EditorDeMontoMixto(
    montoCents: Int,
    porPagarCents: Int,
    editable: Boolean,
    onDigitos: (String) -> Unit,
    onBorrar: () -> Unit,
    modifier: Modifier = Modifier,
    onUsarSaldo: (() -> Unit)? = null,
    aviso: (@Composable () -> Unit)? = null,
    sinRed: Boolean = false,
) {
    val espacio = AvoqadoTheme.spacing
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val compacto = maxHeight < 340.dp
        val altoDelMonto = if (compacto) 76.dp else 132.dp
        val altoTecla = ((maxHeight - altoDelMonto) / 4).coerceIn(48.dp, 112.dp)
        val valor: @Composable () -> Unit = {
            Box(contentAlignment = Alignment.Center) {
                val estiloMonto = if (compacto) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.displayLarge
                // Si el saldo ocupa dos líneas con letra grande, conserva su altura al teclear.
                if (montoCents != porPagarCents) {
                    Text(
                        text = formatMoneyFromCents(porPagarCents),
                        style = estiloMonto,
                        color = Color.Transparent,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                Text(formatMoneyFromCents(montoCents), style = estiloMonto)
            }
        }
        val usarSaldo: @Composable () -> Unit = {
            if (montoCents != porPagarCents && onUsarSaldo != null) {
                TextButton(onClick = onUsarSaldo, enabled = editable, modifier = if (compacto) Modifier.height(44.dp) else Modifier) {
                    Text("Usar todo el saldo", style = MaterialTheme.typography.bodySmall, textDecoration = TextDecoration.Underline)
                }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(espacio.xxs),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = when {
                    onUsarSaldo == null -> 0.dp
                    compacto -> 44.dp
                    else -> 48.dp
                }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Monto de este pago", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                if (compacto) valor()
                if (onUsarSaldo != null) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        usarSaldo()
                    }
                }
            }
            if (!compacto) valor()
            val instruccion = when {
                sinRed -> "Sin conexión: cobra el saldo completo con una sola forma."
                montoCents > porPagarCents -> "Puedes aplicar hasta ${formatMoneyFromCents(porPagarCents)} a la cuenta."
                montoCents == porPagarCents -> "Elige el método del último pago para finalizar."
                montoCents == 0 -> "Ingresa cuánto paga esta persona."
                else -> "Quedarán ${formatMoneyFromCents(porPagarCents - montoCents)} por pagar"
            }
            Text(instruccion, minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            aviso?.invoke()
            TecladoDePago(editable, onDigitos, onBorrar, altoTecla)
        }
    }
}

@Composable
internal fun TecladoDePago(editable: Boolean, onDigitos: (String) -> Unit, onBorrar: () -> Unit, altoTecla: Dp = 48.dp) {
    val espacio = AvoqadoTheme.spacing
    val enWindows = LocalEsEscritorio.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(espacio.xxs)) {
        val filas = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("00", "0", ""))
        for (fila in filas) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(espacio.xxs)) {
                for (tecla in fila) {
                    OutlinedButton(
                        onClick = { if (tecla.isEmpty()) onBorrar() else onDigitos(tecla) },
                        enabled = editable,
                        modifier = Modifier.weight(1f).height(altoTecla).sinTeclasDeClic(enWindows),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = espacio.xxs),
                        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    ) {
                        if (tecla.isEmpty()) Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Borrar un dígito")
                        else Text(tecla, style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RenglonDeImporte(
    etiqueta: String,
    monto: String,
    destacado: Boolean = false,
    estiloMonto: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
) {
    val estilo = MaterialTheme.typography.bodyMedium
    val peso = if (destacado) FontWeight.SemiBold else null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(etiqueta, modifier = Modifier.weight(1f), style = estilo, fontWeight = peso)
        Spacer(Modifier.padding(horizontal = AvoqadoTheme.spacing.xs))
        Text(monto, style = estiloMonto, fontWeight = peso)
    }
}

data class ComprobanteDeTarjeta(
    val paymentId: String,
    val terminalId: String,
    val recibo: ReceiptData,
    val ultimos4: String,
    val llaveDelRecibo: String? = null,
)

class PagoMixtoVisible(
    val cuenta: EstadoDeLaCuenta,
    val apertura: String?,
    val titulo: String,
    val montoRecibido: Int?,
    val comprobantes: Map<String, String>,
    val onImprimirComprobante: (String) -> Unit,
    val onTarjeta: (Int) -> Unit,
    val onEfectivo: (montoCents: Int, tecleado: Boolean) -> Unit,
    val onOtros: (ManualPaymentChoice, Int) -> Unit,
    val onCerrarRecepcion: () -> Unit,
    val imprimiendo: Boolean,
    val mensajeDeImpresion: String?,
    val mesero: String? = null,
    val recibidoInicialCents: Int? = null,
    val ultimoPago: UltimoPagoDeMesa? = null,
    val onFinalizar: (UltimoPagoDeMesa) -> Unit = {},
    val onCambiarUltimo: (UltimoPagoDeMesa) -> Unit = {},
    val onEfectivoExacto: (Int) -> Unit = {},
    val terminalDelUltimoPagoDisponible: Boolean = true,
    val recepcionMixtaEsUltima: Boolean = false,
    val registrando: Boolean = false,
) {
    internal fun porPagarCon(propinaCents: Int): Int = cuenta.faltaCents + propinaCents
}
