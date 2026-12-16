package com.avoqado.pos.giftcards.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.*
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*

@Composable fun MontoConSaldoSheet(tarjeta: TarjetaIdentificada, oferta: MontoOfrecido, ocupado: Boolean,
    resultado: DesenlaceDeCobro?, puedeReintentar: Boolean, onPagar: (Int) -> Unit,
    onReintentar: () -> Unit, onCerrar: () -> Unit, conectado: Boolean, servidor: Boolean,
    soloClicEnWindows: Boolean = false) {
    var texto by remember(tarjeta, oferta.montoCents) { mutableStateOf(java.math.BigDecimal.valueOf(oferta.montoCents.toLong(), 2).toPlainString()) }
    val cents = runCatching { texto.toBigDecimal().movePointRight(2).intValueExact() }.getOrNull()
    val comprobando = resultado is DesenlaceDeCobro.Incierto || resultado is DesenlaceDeCobro.Reintentable
    // En ANDROID, nunca con Enter: en el mostrador esta hoja va en la ventana principal, que deja pasar uno suelto (hz:f28a005c:D9).
    val protegerTeclasDeCobro = soloClicEnWindows || !LocalEsEscritorio.current
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        AvoqadoFullscreenHeader(title = TextosDeTarjetas.MONTO_CON_SALDO, onNav = { if (!ocupado) onCerrar() },
            primaryActionText = TextosDeTarjetas.PAGAR_CON_SALDO,
            primaryActionEnUnRenglon = true,
            primaryActionModifier = Modifier.sinTeclasDeClic(protegerTeclasDeCobro),
            primaryActionEnabled = controlDeMontoConSaldo(conectado, servidor, !ocupado && !comprobando && cents != null && montoValido(cents, oferta)),
            primaryActionDisabledReason = if (!conectado || !servidor) TextosDeTarjetas.SIN_RED else null,
            onPrimaryAction = { cents?.takeIf { montoValido(it, oferta) }?.let(onPagar) })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).imePadding().padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg)) {
            Text("•••• ${tarjeta.tarjeta.last4}", style = MaterialTheme.typography.titleMedium)
            Text("${TextosDeTarjetas.SALDO_DISPONIBLE}: ${formatMoneyFromCents(kotlin.math.round(saldoMostrado(tarjeta, resultado) * 100).toInt())}")
            oferta.aviso?.let { Text(it) }
            if (oferta.propinaCents > 0) Text("Propina: ${formatMoneyFromCents(oferta.propinaCents)}")
            AvoqadoPillTextField(value = texto, onValueChange = { texto = it }, placeholder = TextosDeTarjetas.MONTO_CON_SALDO,
                enabled = !ocupado && !comprobando && !oferta.exacto, keyboardType = KeyboardType.Decimal)
            if (ocupado) AvoqadoBrandLoader()
            avisoDeLaHoja(resultado, sinRed = !conectado || !servidor)?.let { Text(it) }
            if (comprobando) {
                PrimaryButton(
                    text = TextosDeTarjetas.REINTENTAR,
                    enabled = controlDeMontoConSaldo(conectado, servidor, puedeReintentar && !ocupado),
                    onClick = onReintentar,
                    modifier = Modifier.sinTeclasDeClic(protegerTeclasDeCobro),
                )
                TextButton(onClick = onCerrar, enabled = !ocupado) { Text(TextosDeTarjetas.LO_REVISO_DESPUES) }
            }
        }
    }
}

/** Fase 2: con [MontoOfrecido.exacto] sólo la deuda completa; si no, cualquier abono hasta lo ofrecido (como hoy). */
internal fun montoValido(cents: Int, oferta: MontoOfrecido): Boolean =
    if (oferta.exacto) oferta.montoCents > 0 && cents == oferta.montoCents else cents in 1..oferta.montoCents

/** El aviso bajo el monto. Sin red, «Sin conexión» ya lo dice el encabezado bajo el botón apagado: no se repite. */
internal fun avisoDeLaHoja(resultado: DesenlaceDeCobro?, sinRed: Boolean): String? = when (resultado) {
    is DesenlaceDeCobro.Incierto -> TextosDeTarjetas.COMPROBANDO_COBRO
    is DesenlaceDeCobro.Reintentable -> resultado.texto
    is DesenlaceDeCobro.Rechazado -> resultado.texto
    is DesenlaceDeCobro.NoSalio -> resultado.texto
    is DesenlaceDeCobro.SaldoInsuficiente -> resultado.texto
    else -> null
}?.takeUnless { sinRed && it == TextosDeTarjetas.SIN_RED }

internal fun controlDeMontoConSaldo(conectado: Boolean, servidor: Boolean, disponible: Boolean): Boolean = conectado && servidor && disponible

internal fun saldoMostrado(tarjeta: TarjetaIdentificada, resultado: DesenlaceDeCobro?): Double = when (resultado) {
    is DesenlaceDeCobro.SaldoInsuficiente -> resultado.saldoDisponible
    is DesenlaceDeCobro.Cobrado -> resultado.cobro.redeemed.firstOrNull { it.giftCardId == tarjeta.tarjeta.giftCardId }?.balanceAfter ?: tarjeta.tarjeta.balance
    else -> tarjeta.tarjeta.balance
}

internal fun hojaDeSaldoVigente(resultado: DesenlaceDeCobro?, ocupado: Boolean, llave: String?, venue: String?,
    solicitudes: List<SolicitudDeTarjeta>, entradaDisponible: Boolean = true, saliendo: Boolean = false): Boolean = when {
        // Codex r2 #3 (hz:ca384958:D3): el flujo ya decidió salir al carrito (combo): la hoja se cierra sola, salvo saldo en vuelo.
        saliendo && !ocupado -> false
        else -> hojaDeSaldoVigenteSinSalir(resultado, ocupado, llave, venue, solicitudes, entradaDisponible)
    }

private fun hojaDeSaldoVigenteSinSalir(resultado: DesenlaceDeCobro?, ocupado: Boolean, llave: String?, venue: String?,
    solicitudes: List<SolicitudDeTarjeta>, entradaDisponible: Boolean): Boolean = when (resultado) {
        is DesenlaceDeCobro.Cobrado -> false
        is DesenlaceDeCobro.Incierto, is DesenlaceDeCobro.Reintentable -> ocupado || solicitudes.any {
            it.llave == llave && it.venueId == venue && it.mandado && !it.porTerminar && !it.porRecuperar
        }
        else -> ocupado || entradaDisponible
    }

internal fun resultadoDeSaldoVigente(orderId: String?, cerradas: List<String>): Boolean = orderId == null || orderId !in cerradas
