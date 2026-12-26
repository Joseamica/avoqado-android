package com.avoqado.pos.cashdrawer.presentation

import android.widget.Toast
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.cashdrawer.data.CategoriasDelCorte
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.CuentaDelCierre
import com.avoqado.pos.cashdrawer.data.VentasPorCategoria
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Error
import com.avoqado.pos.designsystem.theme.Success
import java.util.Locale
import kotlin.math.abs

// MARK: - Daily Report (Z-Report / Corte de Caja)

@Composable
fun DailyReportView(
    session: CashDrawerSessionEntity,
    /** Lo que dice una caja cerrada sin conteo ([CorteTicketBuilder.textoSinConteo]). */
    textoSinConteo: String = CorteTicketBuilder.SIN_CONTEO,
    /** Codex llave r3 #6: bajo el conteo OFICIAL de una caja que contó este aparato y cerró otro ([CorteTicketBuilder.conteoNoGuardado]). */
    conteoNoGuardado: String? = null,
    events: List<CashDrawerEventEntity>,
    venueName: String = "Avoqado",
    // Payment-method breakdown from the server (card + cash + other) for the
    // session window. Empty = not loaded / offline → falls back to cash-only.
    /** `null` = no se pudo consultar el desglose; lista vacía = el corte no tuvo cobros. */
    tenderBreakdown: List<com.avoqado.pos.cashdrawer.data.CashDrawerRepository.TenderRow>? = null,
    /**
     * hz:nube0000:na12fc7f: el desglose de ESTE corte todavía no llega. Se dice «Consultando…» en vez de enseñar el de otro corte
     * o un «No se pudo consultar» que todavía no es cierto. Imprimir sigue disponible: sale el efectivo con su nota.
     */
    cargandoDesglose: Boolean = false,
    /**
     * Corte PARCIAL: la caja sigue abierta y el dinero aún no se ha contado.
     *
     * Existe porque "Corte parcial" sólo imprimía: sin impresora configurada —o
     * con ella caída— no había forma de ver cómo iba la caja a media jornada,
     * que es justo para lo que sirve. Espejo del ticket, que ya distingue el
     * parcial y omite conteo y diferencia.
     */
    isPartial: Boolean = false,
    /** Conteo ciego: en el corte PARCIAL el esperado sólo se enseña a quien tiene permiso. Tras cerrar, siempre. */
    showExpected: Boolean = true,
    isPrinting: Boolean = false,
    onPrint: () -> Unit = {},
    /**
     * Reintentar la consulta del desglose por método.
     *
     * El corte definitivo es el papel que el negocio ARCHIVA, y basta un bache de
     * WiFi de segundos para que salga sin el desglose — pasó en la D3: la red se
     * cayó justo al cerrar la caja y el ticket se imprimió sólo con el efectivo.
     * Sin una forma de reintentar, la única salida era volver a buscarlo en el
     * historial sin saber que eso ayudaría.
     */
    onRetryBreakdown: () -> Unit = {},
    /**
     * 🔴 El corte no se pudo confirmar con el servidor (sin red): sólo trae lo que registró este
     * aparato, y el egreso de un reembolso o la venta de la terminal pueden faltar. Se DICE —
     * Testarudo, 28-sep-2026: un «Faltante $145» que no existía, sin ninguna pista de por qué.
     */
    sinConfirmar: Boolean = false,
    /**
     * Cierre con fondo (D6): sólo la pantalla que sale justo al cerrar trae la cuenta, y con ella la orden de retirar. Se calcula con lo que
     * confirmó la hoja, nunca con la nota; el historial y la reimpresión lo dejan en `null`.
     */
    cuentaRecienCerrada: CuentaDelCierre? = null,
    /** Quién puede sacar el retiro del cajón: si no, la orden dice «Entrega … al gerente». */
    puedeRetirar: Boolean = true,
    /** El servidor rechazó este cierre: el recuadro no manda retirar ([CierreConFondo.textoDelRecuadro]). */
    cierreRechazado: Boolean = false,
    /** Con [sinConfirmar]: no es por la red, el SERVIDOR no aceptó el cierre. Sólo cambia el aviso: el recuadro mira [cierreRechazado]. */
    porConfirmarPorRechazo: Boolean = false,
    /** Con [sinConfirmar]: el SERVIDOR no conoce esta caja ni la va a conocer. Cambia el aviso y el recuadro (hz:ae1ef5f1:D7). */
    noRegistrada: Boolean = false,
    /**
     * hz:de3ca3e4:D1 (plan v12 §5, §9 y B5): el SERVIDOR firmó este corte. Esperado y diferencia son los suyos (no se recalculan con
     * lo que tenga el aparato) y sale la frase [LlegoDespues.FRASE_CORTE_FIRMADO]. Sin firma: como siempre.
     */
    firmado: Boolean = false,
    /** Lo que llegó después de firmarlo; la sección sale sólo si hay algo. */
    llegoDespues: com.avoqado.pos.cashdrawer.data.LoQueLlegoDespues? = null,
    /** El aparato ya no tiene al día el «Llegó después» de este corte: bajo la frase del corte firmado sale [LlegoDespues.LINEA_DEL_PANEL]. */
    llegoDespuesEnElPanel: Boolean = false,
    /** «Ver más» de [llegoDespues] cuando el SERVIDOR dice que hay otra página. */
    onVerMasLlegoDespues: () -> Unit = {},
    /** «Ver más» ya pidió la página: apagado hasta que conteste (un segundo toque no repite la petición). */
    cargandoLlegoDespues: Boolean = false,
    /** «Ventas por categoría» de este corte (hz:310453f8:D3). `null` = la sección no sale. */
    ventasPorCategoria: VentasPorCategoria? = null,
    onRetryCategorias: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val datePattern = java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy", Locale("es", "MX"))
    val timePattern = java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale("es", "MX"))
    fun formatDate(epochMillis: Long): String =
        com.avoqado.pos.core.util.VenueTimeZone.at(java.time.Instant.ofEpochMilli(epochMillis)).format(datePattern)
    fun formatTime(epochMillis: Long): String =
        com.avoqado.pos.core.util.VenueTimeZone.at(java.time.Instant.ofEpochMilli(epochMillis)).format(timePattern)

    // Las MISMAS cifras que el papel (`CorteTicketBuilder.cifras`): ventas en efectivo exactas y el redondeo de efectivo aparte;
    // el esperado, con el dinero físico.
    val firmaDelServidor = firmado && !isPartial
    val cifras = CorteTicketBuilder.cifras(
        session,
        events,
        tenderBreakdown,
        if (firmaDelServidor) com.avoqado.pos.cashdrawer.data.LlegoDespues.esperadoFirmadoCents(session) else null,
    )
    val cashSalesCents = cifras.ventasEnEfectivoCents
    val payInsCents = cifras.ingresosCents
    val reembolsosCents = cifras.reembolsosCents
    val payOutsCents = cifras.egresosCents

    // Payment-method breakdown: prefer the server tender data (all methods),
    // fall back to local cash-only when it hasn't loaded (offline).
    @Suppress("NAME_SHADOWING")
    val tenderBreakdown = CorteTicketBuilder.desgloseCreible(events, tenderBreakdown)
    val cardCents = tenderBreakdown.orEmpty()
        .filter { it.method == "CREDIT_CARD" || it.method == "DEBIT_CARD" }
        .sumOf { it.totalCents }
    val breakdownCashCents = tenderBreakdown.orEmpty().firstOrNull { it.method == "CASH" }?.totalCents
    val otherCents = tenderBreakdown.orEmpty()
        .filter { it.method != "CASH" && it.method != "CREDIT_CARD" && it.method != "DEBIT_CARD" }
        .sumOf { it.totalCents }
    val displayCashCents = breakdownCashCents ?: cashSalesCents
    // 🔴 «hay dato del server» NO es «la lista trae filas»: una lista vacía con 200 significa que no
    // hubo cobros, y decir «sin conexión» ahí es mentir (lo vio el founder, 28-ago).
    val hasServerBreakdown = tenderBreakdown != null
    /** hz:80ad6cb1:D1: las tres partes, si este desglose las trae; si no, el corte por método de hoy. */
    val partes = CorteTicketBuilder.partesDelCorte(tenderBreakdown)

    val transactionCount = cifras.transacciones
    // Sin propina: es del personal, no venta (regla 6). Misma cuenta que el ticket impreso, que también dice el alcance.
    val totalSalesCents = cifras.ventasCents
    val avgTicketCents = cifras.ticketPromedioCents
    // Conteo ciego: corte PARCIAL de quien no tiene `cash-drawer:view-expected`. Nada que deje
    // reconstruir el esperado: ni el efectivo del desglose ni el promedio (× transacciones).
    val ciego = isPartial && !showExpected

    // Resta TODOS los egresos, reembolsos incluidos: ese dinero salió del cajón.
    val expectedCents = cifras.esperadoCents
    val actualCents = session.actualAmountCents ?: 0
    val differenceCents = actualCents - expectedCents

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
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            Text(
                // El ticket ya distingue "CORTE PARCIAL"; la pantalla decía
                // "Corte de caja" en los dos casos, y quien lo mira a media
                // jornada puede creer que ya cerró la caja.
                text = if (isPartial) "Corte parcial" else "Corte de caja",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.lg),
        ) {
            // Report header info
            Text(
                text = venueName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = formatDate(session.openedAt),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Apertura: ${formatTime(session.openedAt)} - Cierre: ${
                    session.closedAt?.let(::formatTime) ?: "--"
                }",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Operador: ${session.openedByName}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            // hz:ae1ef5f1:D7: el corte de una caja que nunca se registró no habla de ventas: van a la otra caja, y aquí se quedarían en $0.
            if (!noRegistrada) {
                // Sales summary section
                ReportSectionTitle(text = "Resumen de ventas")
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                // Sin el desglose del server sólo se conoce el efectivo, así que la
                // etiqueta lo dice: llamarle "Ventas totales" a una cifra que excluye
                // tarjeta le hace creer al dueño que vendió menos de lo que vendió.
                if (showExpected || !isPartial) {
                    ReportRow(
                        // «Netas»: el desglose del server ya resta los reembolsos. Con «totales», $138
                        // vendidos y $138 devueltos se leían «Ventas totales $0.00» junto a «Ticket
                        // promedio en efectivo $69.00» (D3, 29-sep). Mismo texto que el ticket e iOS.
                        label = if (hasServerBreakdown) "Ventas netas" else "Ventas en efectivo",
                        value = formatCurrency(totalSalesCents),
                    )
                }
                ReportRow(label = if (hasServerBreakdown) "Transacciones en efectivo" else "Transacciones", value = "$transactionCount")
                if (!ciego) {
                    ReportRow(label = if (hasServerBreakdown) "Ticket promedio en efectivo" else "Ticket promedio", value = formatCurrency(avgTicketCents))
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

                // Payment method breakdown
                ReportSectionTitle(text = "Desglose por forma de pago")
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                if (cargandoDesglose) {
                    ReportRow(label = "Efectivo", value = if (ciego) "Se revela al cerrar" else formatCurrency(displayCashCents))
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = "Consultando el desglose por forma de pago…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Codex r2 #5: la consulta no tiene plazo total; si se atora, «Reintentar» sigue a la mano, como antes.
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    BotonReintentarDesglose(onRetryBreakdown)
                } else if (hasServerBreakdown && tenderBreakdown.orEmpty().isEmpty()) {
                    // El server contestó y NO hubo cobros: eso es un dato, no una falla. Sin botón de
                    // reintentar — no hay nada que reintentar.
                    ReportRow(label = "Efectivo", value = if (ciego) "Se revela al cerrar" else formatCurrency(displayCashCents))
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = "No hubo cobros en este corte.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (partes != null) {
                    // hz:80ad6cb1:D1: «Corte que cuadra con el banco», igual que el papel (CorteTicketBuilder.partesDelCorte).
                    partes.forEach { parte ->
                        parte.titulo?.let { titulo ->
                            Text(
                                text = titulo,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm),
                            )
                            if (titulo == CorteTicketBuilder.LO_DEPOSITA_AVOQADO) {
                                Text(
                                    text = CorteTicketBuilder.ANTES_DE_COMISIONES,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Column(modifier = Modifier.padding(start = if (parte.titulo == null) 0.dp else AvoqadoTheme.spacing.lg)) {
                            parte.renglones.forEach { r ->
                                ReportRow(
                                    label = r.etiqueta,
                                    value = if (ciego && CorteTicketBuilder.ocultoEnCiego(r.method)) "Se revela al cerrar" else formatCurrency(r.totalCents),
                                )
                            }
                        }
                    }
                } else if (hasServerBreakdown) {
                    // Un renglón por método REAL. Antes se colapsaba todo en tres cubetas
                    // (Efectivo / Tarjeta / Otros), así que el dueño no podía distinguir
                    // débito de crédito, ni ver por separado una transferencia o un cobro
                    // con terminal ajena — y el server siempre mandó ese detalle. Para
                    // cuadrar con el banco esa distinción es justo la que importa.
                    tenderBreakdown.orEmpty()
                        .sortedByDescending { it.totalCents }
                        .forEach { tender ->
                            ReportRow(
                                label = tenderLabel(tender.method),
                                value = if (ciego && CorteTicketBuilder.ocultoEnCiego(tender.method)) "Se revela al cerrar" else formatCurrency(tender.totalCents),
                            )
                        }
                } else {
                    ReportRow(label = "Efectivo", value = if (ciego) "Se revela al cerrar" else formatCurrency(displayCashCents))
                    // Sin conexión no se pudo consultar el desglose. Pintar "Tarjeta $0.00"
                    // aquí sería MENTIR: el POS no sabe cuánto se cobró con tarjeta, y el
                    // dueño cerraría su turno creyendo que no hubo ni un cobro con terminal.
                    // El efectivo de arriba sí es confiable — sale del cajón, no del server.
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = if (ciego) {
                            "No se pudo consultar el desglose por forma de pago; los cobros con tarjeta " +
                                "y otros medios aparecerán cuando se pueda consultar."
                        } else {
                            "No se pudo consultar el desglose por forma de pago. Se muestra sólo " +
                                "el efectivo, que es lo que hay en el cajón; los cobros con tarjeta y otros " +
                                "medios aparecerán cuando se pueda consultar."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    BotonReintentarDesglose(onRetryBreakdown)
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
            }

            // PROPINAS — sección propia, igual que en el ticket impreso.
            // La propina no es dinero del negocio: se le entrega al mesero. Iba
            // sumada dentro de cada método sin distinguirse, así que el corte
            // enseñaba el efectivo sin avisar cuánto de ahí hay que sacar.
            val propinas = tenderBreakdown.orEmpty().filter { it.tipsCents != 0 }
            val renglonesDePropina = CorteTicketBuilder.propinasDelCorte(tenderBreakdown, partes, ciego)
            // hz:80ad6cb1:D1: con las tres partes, en el conteo ciego tampoco se ven el total ni lo que está en el cajón.
            val ocultarTotales = ciego && CorteTicketBuilder.escondeComoTresPartes(tenderBreakdown, partes)
            if (renglonesDePropina.isNotEmpty()) {
                ReportSectionTitle(text = "Propinas")
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                renglonesDePropina.forEach { t ->
                    ReportRow(label = t.nombre, value = if (t.oculta) "Se revela al cerrar" else formatCurrency(t.cents))
                }
                ReportRow(
                    label = "Total propinas",
                    value = if (ocultarTotales) "Se revela al cerrar" else formatCurrency(propinas.sumOf { it.tipsCents }),
                    isBold = true,
                )
                val propinaEfectivo = propinas.firstOrNull { it.method == "CASH" }?.tipsCents ?: 0
                if (propinaEfectivo > 0 && !ocultarTotales) {
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                    Text(
                        // El arqueo se cuenta ANTES de repartir, así que la propina tiene que
                        // seguir en el cajón para que cuadre — el efectivo esperado del server
                        // ya la incluye. Por eso NO se pide registrar un egreso.
                        text = "De estas, ${formatCurrency(propinaEfectivo)} están en el cajón y le " +
                            "tocan al personal. Repártelas al cerrar la caja.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
            }

            if (cuentaRecienCerrada != null && !isPartial) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                ) {
                    Text(
                        text = CierreConFondo.textoDelRecuadro(cuentaRecienCerrada, puedeRetirar, conteoNoGuardado, cierreRechazado, noRegistrada),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
                    )
                }
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
            }

            // Cash movements section
            ReportSectionTitle(text = "Movimientos de efectivo")
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            ) {
                Column(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
                    ReportRow(
                        label = "Monto inicial",
                        value = formatCurrency(session.startingAmountCents),
                    )
                    // hz:ae1ef5f1:D7: en una caja no registrada, un $0 sería falso: lo anotado con la otra ya abierta se fue con ella.
                    if (!noRegistrada || payInsCents > 0) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
                        )
                        ReportRow(
                            label = "Entradas de efectivo",
                            value = "+${formatCurrency(payInsCents)}",
                            valueColor = Success,
                        )
                    }
                    if (!noRegistrada || payOutsCents > 0) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
                        )
                        ReportRow(
                            label = "Retiros de efectivo",
                            value = "-${formatCurrency(payOutsCents)}",
                            valueColor = Error,
                        )
                    }
                    if (reembolsosCents > 0) {
                        ReportRow(
                            label = "Reembolsos en efectivo",
                            value = "-" + formatCurrency(reembolsosCents),
                        )
                    }
                    if (!noRegistrada) { // ni sus ventas ni lo esperado: restándolo saldría la diferencia que ya no vale
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
                        )
                        if (showExpected || !isPartial) {
                            ReportRow(
                                label = "Ventas en efectivo",
                                value = "+${formatCurrency(cashSalesCents)}",
                                valueColor = Success,
                            )
                            // Redondeo de efectivo: aparte de las ventas, con el mismo candado del conteo ciego.
                            if (cifras.redondeoCents != 0) {
                                ReportRow(label = "Redondeo de efectivo", value = com.avoqado.pos.payment.domain.importeDeRedondeo(cifras.redondeoCents))
                            }
                        }
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
                        )
                        if (showExpected || !isPartial) {
                            ReportRow(
                                label = "Efectivo esperado",
                                value = formatCurrency(expectedCents),
                                isBold = true,
                            )
                        } else {
                            Text(
                                text = "Conteo ciego: el efectivo esperado se revela al cerrar la caja.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
                            )
                        }
                    }
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
                    )
                    if (!isPartial && !CorteTicketBuilder.sinConteo(session)) {
                        ReportRow(
                            label = "Conteo real",
                            value = formatCurrency(actualCents),
                            isBold = true,
                        )
                        if (conteoNoGuardado != null) {
                            Text(
                                text = conteoNoGuardado,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
                    )

                    if (isPartial) {
                        // Acusar un "Faltante" contra un conteo que todavía no se
                        // ha hecho le inventaría un descuadre a alguien que no ha
                        // hecho nada mal. Mismo criterio que el ticket parcial.
                        Text(
                            text = "La caja sigue abierta: el dinero aún no se ha contado. " +
                                "El faltante o sobrante se calcula al cerrarla.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (CorteTicketBuilder.sinConteo(session)) {
                        // Cerrada sin conteo: ni sobrante ni faltante (hz:de3ca3e4:D1).
                        Text(
                            text = textoSinConteo,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        // D2 (ensayo 16-nov): sin confirmar con el servidor, ni «Sobrante» en verde ni «Faltante» en rojo: faltan los
                        // cobros de las otras tablets. «Diferencia por confirmar», con su signo y sin color de alarma.
                        val diffLabel = CorteTicketBuilder.etiquetaDeDiferencia(differenceCents, sinConfirmar)
                        val diffColor = when {
                            sinConfirmar || differenceCents == 0 -> MaterialTheme.colorScheme.onSurface
                            differenceCents > 0 -> Success
                            else -> Error
                        }
                        // hz:ae1ef5f1:D7: la de una caja que nunca se registró no se enseña: sus ventas ya cuentan en la otra.
                        if (!noRegistrada) ReportRow(
                            label = diffLabel,
                            value = if (sinConfirmar && differenceCents != 0) (if (differenceCents > 0) "+" else "-") +
                                formatCurrency(abs(differenceCents)) else formatCurrency(abs(differenceCents)),
                            valueColor = diffColor,
                            isBold = true,
                        )
                        // Cierre con fondo (D6): dos renglones de registro, leídos de la nota; nunca órdenes.
                        CierreConFondo.cuentaDeLaNota(session.closingNote)?.let {
                            ReportRow(label = CierreConFondo.RENGLON_FONDO, value = formatCurrency(it.fondoCents))
                            ReportRow(label = CierreConFondo.RENGLON_RETIRO, value = formatCurrency(it.retiroCents))
                        }
                    }
                    if (sinConfirmar) {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                        Text(
                            text = when {
                                noRegistrada -> CorteTicketBuilder.AVISO_CAJA_NO_REGISTRADA
                                porConfirmarPorRechazo -> CorteTicketBuilder.AVISO_CIERRE_RECHAZADO
                                else -> CorteTicketBuilder.AVISO_SIN_CONFIRMAR
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (firmaDelServidor) {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                        Text(
                            text = com.avoqado.pos.cashdrawer.data.LlegoDespues.FRASE_CORTE_FIRMADO,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (llegoDespuesEnElPanel) {
                            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                            Text(
                                text = com.avoqado.pos.cashdrawer.data.LlegoDespues.LINEA_DEL_PANEL,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (!isPartial && llegoDespues?.hayAlgo == true) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
                LlegoDespuesDelCorte(llegoDespues, session.closedAt, onVerMasLlegoDespues, cargandoLlegoDespues)
            }

            CategoriasDelCorte.aLaVista(ventasPorCategoria, events, isPartial, ciego)?.let {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
                VentasPorCategoriaDelCorte(it, totalSalesCents.takeIf { hasServerBreakdown }, cargandoDesglose, onRetryCategorias)
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))

            // Print button. Antes era un stub que sólo lanzaba un Toast de "no
            // disponible" — y en la Sunmi el Toast sale detrás de la pantalla del
            // cliente, así que el cajero veía un botón que no hacía absolutamente
            // nada. Ahora imprime de verdad, igual que iOS.
            Button(
                onClick = onPrint,
                enabled = !isPrinting,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text(
                    text = if (isPrinting) "Imprimiendo…" else "Imprimir corte",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
        }
    }
}

// MARK: - Helper Composables

/** «Llegó después» (plan v12 §5, B9): lo que el SERVIDOR registró tras firmar el corte. Informativo: sin colores de alarma. */
@Composable
private fun LlegoDespuesDelCorte(
    l: com.avoqado.pos.cashdrawer.data.LoQueLlegoDespues,
    cierre: Long?,
    onVerMas: () -> Unit,
    cargando: Boolean,
) {
    val ld = com.avoqado.pos.cashdrawer.data.LlegoDespues
    ReportSectionTitle(text = ld.TITULO)
    Text(
        text = ld.EXPLICACION,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
    ) {
        Column(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
            l.movimientos.forEach { m ->
                ReportRow(label = ld.etiquetaDelTipo(m), value = ld.importeConSigno(m.montoCents))
                Text(
                    text = ld.detalle(m, cierre),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
                )
            }
            if (l.siguiente != null) {
                Button(
                    onClick = onVerMas,
                    enabled = !cargando,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                ) {
                    Text(text = ld.VER_MAS, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            }
            ReportRow(label = "Total", value = ld.importeConSigno(l.totalCents), isBold = true)
            ld.lineaDeDiferencia(l.diferenciaCents)?.let {
                Text(text = it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

/** «Ventas por categoría» (hz:310453f8:D3), con los mismos textos y reglas que el papel ([CategoriasDelCorte]). Informativa: sin colores de alarma. */
@Composable
private fun VentasPorCategoriaDelCorte(
    ventas: VentasPorCategoria,
    ventasNetasCents: Int?,
    cargandoDesglose: Boolean,
    onReintentar: () -> Unit,
) {
    @Composable
    fun Nota(texto: String) = Text(
        text = texto,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    ReportSectionTitle(text = CategoriasDelCorte.TITULO)
    when (ventas) {
        is VentasPorCategoria.Lista -> if (ventas.renglones.isEmpty()) Nota(CategoriasDelCorte.SIN_COBROS) else {
            Nota(CategoriasDelCorte.SUBTITULO)
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            ventas.renglones.forEach { ReportRow(label = CategoriasDelCorte.etiqueta(it), value = formatCurrency(it.totalCents)) }
            ReportRow(label = "Total", value = formatCurrency(ventas.totalCents), isBold = true)
            if (!cargandoDesglose) CategoriasDelCorte.aclaracion(ventas, ventasNetasCents)?.let { Nota(it) }
        }
        VentasPorCategoria.Ocultas -> Nota(CorteTicketBuilder.OCULTO_CIEGO)
        VentasPorCategoria.Consultando -> Nota(CategoriasDelCorte.CONSULTANDO)
        else -> {
            Nota(CategoriasDelCorte.NO_DISPONIBLE)
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            BotonReintentarDesglose(onReintentar)
        }
    }
}

@Composable
internal fun ReportSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
internal fun ReportRow(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color? = null,
    isBold: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AvoqadoTheme.spacing.xxs),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (isBold) FontWeight.SemiBold else FontWeight.Normal,
            // El importe se mide primero: un nombre largo se parte, nunca lo saca de la pantalla.
            modifier = Modifier.weight(1f, fill = false).padding(end = AvoqadoTheme.spacing.sm),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = valueColor ?: MaterialTheme.colorScheme.onSurface,
            fontWeight = if (isBold) FontWeight.Bold else FontWeight.Medium,
        )
    }
}

/** «Reintentar» la consulta del desglose del corte: con «No se pudo consultar» y mientras consulta (Codex r2 #5). */
@Composable
private fun BotonReintentarDesglose(onRetryBreakdown: () -> Unit) {
    Button(
        onClick = onRetryBreakdown,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Text(
            text = "Reintentar",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
