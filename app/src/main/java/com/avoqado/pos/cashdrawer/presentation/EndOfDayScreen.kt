package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.PointOfSale
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.cashdrawer.data.EndOfDaySummary
import com.avoqado.pos.cashdrawer.data.ValesSinCobrar
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.core.util.findActivity
import java.util.Locale

private val WarnColor = Color(0xFFE8A33D)
private val OkColor = Color(0xFF10B981)

// El signo va ANTES del símbolo («-$129.00»), como en el resto de la app (`formatMoneyFromCents`).
private fun money(cents: Int): String = com.avoqado.pos.core.util.formatMoneyFromCents(cents)

/** Human label for a PaymentMethod enum value. Compartido con el corte de caja. */
internal fun tenderLabel(method: String): String = when (method) {
    "CASH" -> "Efectivo"
    "CREDIT_CARD" -> "Tarjeta de crédito"
    "DEBIT_CARD" -> "Tarjeta de débito"
    "DIGITAL_WALLET" -> "Cartera digital"
    "BANK_TRANSFER" -> "Transferencia"
    else -> "Otros"
}

private fun hhmm(iso: String): String = try {
    java.time.Instant.parse(iso)
        .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
} catch (_: Exception) {
    ""
}

/**
 * "Cierre del día" (Square's end-of-day): the day's sales summary plus the
 * checklist of things blocking the close — open checks, cash drawers still
 * open, and staff still clocked in. Read-only: it tells the manager what to
 * resolve; each item is resolved in its own screen.
 */
@Composable
fun EndOfDayScreen(
    onDismiss: () -> Unit,
    // Los tres renglones del checklist llevaban meses SIN `onClick` — una cajera de Testarudo
    // los veía al abrir la app y no iban a ningún lado. Cada uno navega SOLO cuando su renglón
    // está en advertencia (ver `checklistOnClick`).
    //
    // 🔴 El default es `null`, NO `{}` (P3 #8 de la auditoría de apps): una lambda vacía por
    // default vuelve el renglón `clickable` y lo deja sin hacer nada — el botón muerto que la
    // memoria del workspace `callback-con-default-se-vuelve-boton-muerto` describe. Con `null`,
    // un llamador que no cablee el destino deja la fila QUIETA, que es lo honesto.
    onVerCuentasAbiertas: (() -> Unit)? = null,
    onIrACaja: (() -> Unit)? = null,
    onIrAChecador: (() -> Unit)? = null,
    viewModel: CashDrawerViewModel = hiltViewModel(),
) {
    val summary by viewModel.endOfDay.collectAsState()
    val isLoading by viewModel.isLoadingEndOfDay.collectAsState()
    val cierreLocal by viewModel.cierreLocal.collectAsState()

    LaunchedEffect(Unit) { viewModel.loadEndOfDay() }
    // Es el mismo ViewModel de «Caja»: al salir, lo que éste preguntó no cuenta para esa pantalla (hz:ddb06eb6:D3).
    val actividad = LocalContext.current.findActivity()
    DisposableEffect(viewModel) { onDispose { viewModel.cajaSeVa(gira = actividad?.isChangingConfigurations == true) } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircleBackButton(onClick = onDismiss)
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            Column {
                Text(
                    text = "Cierre del día",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                // hz:117e7d39:D12: de qué día es (a la 1:30 a. m. todavía es el de anoche).
                summary?.from?.let { textoDelDiaDelCierre(it) }?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (isLoading && summary == null) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) { AvoqadoBrandLoader(size = 72.dp) }
            return
        }

        val s = summary
        val local = cierreLocal
        if (s == null && local != null) {
            // Varias cajas (Task 17): sin red, lo que este aparato sí sabe (su caja), con su aviso. Lo demás llega al reconectar.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(AvoqadoTheme.spacing.lg),
            ) {
                Text(
                    text = CierreDelDiaPorCaja.AVISO_SIN_RED,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                ReportSectionTitle(text = "Cajas")
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                TablaDeCajas(CierreDelDiaPorCaja.tablaLocal(local))
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                Button(onClick = { viewModel.loadEndOfDay() }) {
                    Text("Reintentar")
                }
            }
            return
        }
        if (s == null) {
            // El cierre del día se arma en el server (necesita TODAS las ventas del
            // día, no sólo las de este POS), así que sin conexión no hay nada que
            // mostrar. Decir sólo "no se pudo cargar" deja al dueño sin saber si es
            // un problema suyo, de la app, o de la red — y sin forma de reintentar.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(AvoqadoTheme.spacing.xxl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "No se pudo cargar el cierre del día",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = "Necesita conexión: reúne las ventas de todo el día, no sólo " +
                        "las de este equipo. El corte de la caja sí funciona sin conexión.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
                Button(onClick = { viewModel.loadEndOfDay() }) {
                    Text("Reintentar")
                }
            }
            return
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
        ) {
            StatusBanner(s)
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            // Varias cajas (Task 17, decisión 15): una fila por caja, «Sin caja» y «Total». Con un SERVIDOR viejo no sale.
            CierreDelDiaPorCaja.tabla(s, viewModel.puedeVerEsperado)?.takeIf { it.isNotEmpty() }?.let { filas ->
                ReportSectionTitle(text = "Cajas")
                Text(
                    text = CierreDelDiaPorCaja.encabezado(s.from),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                TablaDeCajas(filas)
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
            }

            // Conteo ciego: con una caja abierta, el efectivo del día (o el total menos las
            // tarjetas, o el promedio × transacciones) es el esperado de esa caja. Mismo
            // candado que el corte parcial (`cash-drawer:view-expected`).
            val ciego = !viewModel.puedeVerEsperado && s.openDrawers.isNotEmpty()
            ReportSectionTitle(text = "Resumen del día")
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            if (ciego) {
                Text(
                    text = "Conteo ciego: el efectivo y el total se revelan al cerrar la caja.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                ReportRow(label = "Ventas totales", value = money(s.sales.totalCents), isBold = true)
            }
            ReportRow(label = "Transacciones", value = "${s.sales.transactionCount}")
            if (!ciego) ReportRow(label = "Ticket promedio", value = money(s.sales.averageTicketCents))
            ReportRow(label = "Propinas", value = money(s.sales.tipsCents))
            // Redondeo de efectivo: aparte de las ventas (que siguen exactas); el SERVIDOR sólo lo manda con el permiso de ver el esperado.
            s.redondeoCents?.takeIf { !ciego }?.let {
                ReportRow(label = "Redondeo de efectivo", value = com.avoqado.pos.payment.domain.importeDeRedondeo(it))
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
            ReportSectionTitle(text = "Desglose por forma de pago")
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            if (s.sales.tenders.isEmpty()) {
                ReportRow(label = etiquetaSinDesglose(s.sales.transactionCount), value = money(0))
            } else {
                s.sales.tenders.forEach { t ->
                    ReportRow(
                        label = tenderLabel(t.method),
                        value = if (ciego && com.avoqado.pos.cashdrawer.data.CorteTicketBuilder.ocultoEnCiego(t.method)) "Se revela al cerrar la caja" else money(t.totalCents),
                    )
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
            ReportSectionTitle(text = "Antes de cerrar")
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            ChecklistItem(
                icon = Icons.Filled.Receipt,
                ok = s.openChecks.count == 0,
                okText = "Sin cuentas abiertas",
                warnText = "${Plurales.contar(s.openChecks.count, "cuenta abierta", "cuentas abiertas")} (${money(s.openChecks.totalCents)})",
                detail = if (s.openChecks.count > 0) "Cóbralas o anúlalas antes de cerrar" else null,
                onClick = checklistOnClick(ok = s.openChecks.count == 0, destino = onVerCuentasAbiertas),
            )
            val avisoDeCajas = CierreDelDiaPorCaja.avisoDeCajasSinCerrar(s)
            if (CierreDelDiaPorCaja.hablaDeCajas(s)) {
                // Varias cajas: una caja abierta AVISA (amarillo, lleva a «Caja») pero no frena el día; no hay interruptor para obligar.
                ChecklistItem(
                    icon = Icons.Filled.PointOfSale,
                    ok = avisoDeCajas == null,
                    okText = "Sin cajas abiertas",
                    warnText = avisoDeCajas.orEmpty(),
                    detail = s.openDrawers.joinToString("\n") {
                        (it.cajaNombre?.let { n -> "$n · " } ?: "") +
                            "${it.openedByName} · abierta ${hhmm(it.openedAt)} · inicial ${money(it.startingAmountCents)}"
                    }.ifEmpty { null },
                    onClick = checklistOnClick(ok = avisoDeCajas == null, destino = onIrACaja),
                )
            } else {
                ChecklistItem(
                    icon = Icons.Filled.PointOfSale,
                    ok = s.openDrawers.isEmpty(),
                    okText = "Sin cajas abiertas",
                    warnText = Plurales.contar(s.openDrawers.size, "caja sin cerrar", "cajas sin cerrar"),
                    detail = s.openDrawers.joinToString("\n") {
                        "${it.openedByName} · abierta ${hhmm(it.openedAt)} · inicial ${money(it.startingAmountCents)}"
                    }.ifEmpty { null },
                    onClick = checklistOnClick(ok = s.openDrawers.isEmpty(), destino = onIrACaja),
                )
            }
            ChecklistItem(
                icon = Icons.Filled.Schedule,
                ok = s.clockedInStaff.isEmpty(),
                okText = "Nadie con entrada marcada",
                warnText = Plurales.contar(s.clockedInStaff.size, "empleado con entrada marcada", "empleados con entrada marcada"),
                detail = s.clockedInStaff.joinToString("\n") {
                    "${it.name} · desde ${hhmm(it.clockInTime)}" + if (it.status == "ON_BREAK") " (en descanso)" else ""
                }.ifEmpty { null },
                onClick = checklistOnClick(ok = s.clockedInStaff.isEmpty(), destino = onIrAChecador),
            )
            // Vales por área emitidos hoy que nadie cobró (hz:ddfcd1d0:D2). Sólo en negocios con vales (el servidor manda el
            // campo). Avisa, no bloquea, y no navega: no hay pantalla donde «resolverlo»; se resuelve yendo al área.
            s.unpaidAreaTickets?.let { vales ->
                ChecklistItem(
                    icon = Icons.Filled.ConfirmationNumber,
                    ok = ValesSinCobrar.resuelto(vales),
                    okText = ValesSinCobrar.TEXTO_RESUELTO,
                    warnText = ValesSinCobrar.aviso(vales),
                    detail = ValesSinCobrar.detalle(vales),
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
        }
    }
}

/** La tabla «Debe haber · Contado · Diferencia» del «Cierre del día» (las filas ya vienen en texto de [CierreDelDiaPorCaja]). */
@Composable
private fun TablaDeCajas(filas: List<FilaDelCierre>) {
    Column(modifier = Modifier.fillMaxWidth()) {
        FilaDeLaTabla(
            caja = "",
            columnas = listOf(CierreDelDiaPorCaja.DEBE_HABER, CierreDelDiaPorCaja.CONTADO, CierreDelDiaPorCaja.DIFERENCIA),
            encabezado = true,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        filas.forEach { f ->
            if (f.esTotal) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FilaDeLaTabla(
                caja = f.caja,
                columnas = listOf(f.debeHaber, f.contado, f.diferencia),
                negrita = f.esTotal,
                detalle = f.esDetalle,
            )
        }
    }
}

@Composable
private fun FilaDeLaTabla(
    caja: String,
    columnas: List<String>,
    encabezado: Boolean = false,
    negrita: Boolean = false,
    detalle: Boolean = false,
) {
    val estilo = if (encabezado) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall
    val color = if (encabezado || detalle) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    val peso = if (negrita) FontWeight.SemiBold else FontWeight.Normal
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AvoqadoTheme.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = caja,
            style = estilo,
            color = color,
            fontWeight = peso,
            modifier = Modifier
                .weight(1.4f)
                .padding(start = if (detalle) AvoqadoTheme.spacing.md else 0.dp),
        )
        columnas.forEach { c ->
            Text(
                text = c,
                style = estilo,
                color = if (c == CierreDelDiaPorCaja.SE_REVELA) MaterialTheme.colorScheme.onSurfaceVariant else color,
                fontWeight = peso,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun StatusBanner(s: EndOfDaySummary) {
    // Varias cajas: `listoParaCerrar` (una caja abierta avisa, no frena) si vino; si no, `readyToClose` como hoy.
    val ok = CierreDelDiaPorCaja.listoParaCerrar(s)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background((if (ok) OkColor else WarnColor).copy(alpha = 0.12f))
            .padding(AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = null,
            tint = if (ok) OkColor else WarnColor,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
        Column {
            Text(
                text = if (ok) "Todo listo para cerrar" else "Hay pendientes por resolver",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = if (ok) {
                    ValesSinCobrar.letreroDeListo(s.unpaidAreaTickets)
                } else {
                    "Revisa la lista de abajo antes de cerrar el día."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Visible para test: sólo se cablea un destino cuando el renglón está en ADVERTENCIA (`ok =
 * false`) **y hay un destino que cablear**. En cualquier otro caso devuelve `null` —
 * [ChecklistItem] se comporta entonces EXACTAMENTE como antes de este cambio: tocarlo no hace
 * nada, y sobre todo la fila ni siquiera se vuelve `clickable`.
 */
internal fun checklistOnClick(ok: Boolean, destino: (() -> Unit)?): (() -> Unit)? =
    if (ok) null else destino

@Composable
private fun ChecklistItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    ok: Boolean,
    okText: String,
    warnText: String,
    detail: String?,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .let { m -> onClick?.let { m.clickable(onClick = it) } ?: m }
            .padding(vertical = AvoqadoTheme.spacing.sm),
    ) {
        Icon(
            imageVector = if (ok) Icons.Filled.CheckCircle else icon,
            contentDescription = null,
            tint = if (ok) OkColor else WarnColor,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (ok) okText else warnText,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (ok) FontWeight.Normal else FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!ok && detail != null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * hz:117e7d39:D12: el día del cierre, desde el `from` del SERVIDOR: «Viernes 4 de diciembre · de 4:00 a. m. a 4:00 a. m.». Si el
 * SERVIDOR todavía corta a medianoche (no conoce la marca), sólo la fecha. `null` si no se puede leer.
 */
internal fun textoDelDiaDelCierre(from: String, zona: String? = null): String? {
    val inicio = runCatching { java.time.Instant.parse(from) }.getOrNull() ?: return null
    val local = com.avoqado.pos.core.util.VenueTimeZone.at(inicio, zona)
    val fecha = local.format(java.time.format.DateTimeFormatter.ofPattern("EEEE d 'de' MMMM", java.util.Locale("es", "MX")))
        .replaceFirstChar { it.titlecase(java.util.Locale("es", "MX")) }
    val esDiaDeNegocio = local.hour == com.avoqado.pos.core.util.DiaDeNegocio.HORA_DE_CORTE && local.minute == 0
    return if (esDiaDeNegocio) "$fecha · de 4:00 a. m. a 4:00 a. m." else fecha
}

/**
 * El renglón del desglose cuando ningún método quedó con saldo (Codex D12 r1 #3 y r2 #3): «Sin ventas hoy» sólo si de verdad no
 * hubo cobros. Si los hubo y suman cero, puede ser una venta con su devolución o una cortesía cerrada con un cobro de $0: se
 * nombran las dos.
 */
internal fun etiquetaSinDesglose(transacciones: Int): String =
    if (transacciones == 0) "Sin ventas hoy" else "Sin importe (cortesías o reembolsos)"
