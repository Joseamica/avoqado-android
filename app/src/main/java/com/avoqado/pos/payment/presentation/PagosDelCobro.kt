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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.sinTeclasDeClic
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.printing.data.model.ReceiptData

internal fun montoEditable(disponible: Boolean, montoCents: Int, porPagarCents: Int): Boolean =
    disponible && porPagarCents > 0 && montoCents >= 0

internal fun montoValidoParaCobrar(montoCents: Int, porPagarCents: Int): Boolean =
    montoCents in 1..porPagarCents

@Composable
internal fun VistaDelPagoMixto(
    cabecera: @Composable () -> Unit,
    cuenta: @Composable (mostrarRenglones: Boolean) -> Unit,
    cobro: @Composable (pantallaAncha: Boolean) -> Unit,
) {
    val espacio = AvoqadoTheme.spacing
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth >= 840.dp) {
            Row(Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .weight(0.38f)
                        .fillMaxHeight()
                        .testTag("ResumenPagoMixto")
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .verticalScroll(rememberScrollState())
                        .padding(espacio.lg),
                ) { cuenta(true) }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    modifier = Modifier
                        .weight(0.62f)
                        .fillMaxHeight()
                        .testTag("EditorPagoMixto")
                        .verticalScroll(rememberScrollState())
                        .padding(espacio.xl),
                    verticalArrangement = Arrangement.spacedBy(espacio.md),
                ) {
                    cabecera()
                    cobro(true)
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(espacio.lg),
                verticalArrangement = Arrangement.spacedBy(espacio.md),
            ) {
                cabecera()
                Column(Modifier.testTag("EditorPagoMixto")) { cobro(false) }
                Column(Modifier.testTag("ResumenPagoMixto")) { cuenta(false) }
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
        HorizontalDivider()
        RenglonDeImporte("Por pagar", formatMoneyFromCents(cuenta.faltaCents + propinaPorCobrarCents), destacado = true)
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
        for (pago in cuenta.pagos) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Column(Modifier.padding(horizontal = espacio.sm, vertical = espacio.xs)) {
                    RenglonDeImporte("✓ ${pago.etiqueta}", formatMoneyFromCents(pago.montoCents))
                    if (pago.redondeoCents != 0) {
                        RenglonDeImporte("Redondeo", com.avoqado.pos.payment.domain.importeDeRedondeo(pago.redondeoCents))
                    }
                    pago.recibidoCents?.let { RenglonDeImporte("Recibió", formatMoneyFromCents(it)) }
                    pago.cambioCents?.takeIf { it > 0 }?.let { RenglonDeImporte("Cambio", formatMoneyFromCents(it)) }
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
    liquidaEnEfectivo: Boolean = false,
) {
    val espacio = AvoqadoTheme.spacing
    val enWindows = LocalEsEscritorio.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(espacio.sm),
    ) {
        Text("Monto", style = MaterialTheme.typography.titleSmall)
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Box(
                modifier = Modifier.padding(horizontal = espacio.xxl, vertical = espacio.xs),
                contentAlignment = Alignment.Center,
            ) {
                val estiloMonto = MaterialTheme.typography.headlineSmall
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
        // Conservar el lugar de las teclas al pasar del total sugerido al primer dígito.
        Text(
            text = if (montoCents in 1 until porPagarCents) {
                val falta = formatMoneyFromCents(porPagarCents - montoCents)
                if (liquidaEnEfectivo) "Con tarjeta u otro método faltan $falta" else "Quedarán $falta por pagar"
            } else " ",
            minLines = 1,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Column(
            modifier = Modifier.widthIn(max = 320.dp),
            verticalArrangement = Arrangement.spacedBy(espacio.xxs),
        ) {
            val filas = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"),
                listOf("7", "8", "9"), listOf("00", "0", ""))
            for (fila in filas) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(espacio.sm)) {
                    for (tecla in fila) {
                        OutlinedButton(
                            onClick = { if (tecla.isEmpty()) onBorrar() else onDigitos(tecla) },
                            enabled = editable,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).sinTeclasDeClic(enWindows),
                            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                        ) {
                            if (tecla.isEmpty()) Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Borrar un dígito")
                            else Text(tecla)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RenglonDeImporte(etiqueta: String, monto: String, destacado: Boolean = false) {
    val estilo = MaterialTheme.typography.bodyMedium
    val peso = if (destacado) FontWeight.SemiBold else null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(etiqueta, modifier = Modifier.weight(1f), style = estilo, fontWeight = peso)
        Spacer(Modifier.padding(horizontal = AvoqadoTheme.spacing.xs))
        Text(monto, style = estilo, fontWeight = peso)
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
)
