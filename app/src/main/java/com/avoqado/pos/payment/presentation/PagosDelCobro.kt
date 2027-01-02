package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Payments
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.CloseButton
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.TeclaDeAtajo
import com.avoqado.pos.designsystem.components.sinTeclasDeClic
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Info
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.data.model.conSusCombos
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.payment.domain.FormaPreparadaDeMesa
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.PagoPreparadoDeMesa
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.payment.domain.UltimoPagoDeMesa
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.transactions.data.model.nombreDelAnticipo
import kotlin.math.ceil

internal fun montoEditable(disponible: Boolean, montoCents: Int, porPagarCents: Int): Boolean =
    disponible && porPagarCents > 0 && montoCents >= 0

internal fun montoValidoParaCobrar(montoCents: Int, porPagarCents: Int): Boolean =
    montoCents in 1..porPagarCents

/** Lo que dice la casilla «Recibí» (v5, 29-nov): nada, cuánto devolver o cuánto falta. */
internal sealed interface Recibido {
    data object SinDato : Recibido
    data class Devuelve(val cents: Int) : Recibido
    data class Falta(val cents: Int) : Recibido
}

/** Compara contra el efectivo que se pide (ya redondeado), no contra el monto tecleado. */
internal fun recibidoContra(efectivoCents: Int, recibidoCents: Int?): Recibido = when {
    recibidoCents == null -> Recibido.SinDato
    recibidoCents >= efectivoCents -> Recibido.Devuelve(recibidoCents - efectivoCents)
    else -> Recibido.Falta(efectivoCents - recibidoCents)
}

/** Sin dato es efectivo exacto; con dato, sólo si alcanza. */
internal fun efectivoAlcanza(efectivoCents: Int, recibidoCents: Int?): Boolean =
    recibidoCents == null || recibidoCents >= efectivoCents


/** Columna «¿Cómo paga?»: los métodos del negocio a la vista, sin el efectivo (tiene su botón), en el orden de la hoja. */
internal fun metodosDelNegocioEnColumna(
    catalogo: List<com.avoqado.pos.payment.domain.TenderTypeOption>,
): List<com.avoqado.pos.payment.domain.TenderTypeOption> = catalogo
    .filter { it.baseMethod != "CASH" }
    .sortedWith(compareBy({ it.posSection != "PRIMARY" }, { it.displayOrder }, { it.name }))

@Composable
internal fun VistaDelPagoMixto(
    cabecera: @Composable (mostrarCuenta: Boolean) -> Unit,
    cuenta: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
    saldo: @Composable () -> Unit,
    cobro: @Composable (Modifier) -> Unit,
    /** `metodosAlLado`: los métodos ya están en su columna, así que el pie no los repite. */
    pie: @Composable (metodosAlLado: Boolean) -> Unit,
    cabeceraGlobal: (@Composable (mostrarCuenta: Boolean) -> Unit)? = null,
    /** v5 (29-nov): con ≥ 1000 dp (CPad, PC) los métodos van en una tercera columna, como Toast. Null = dos columnas. */
    metodos: (@Composable (Modifier) -> Unit)? = null,
) {
    val espacio = AvoqadoTheme.spacing
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compacta = maxWidth < 701.dp
        val tresColumnas = metodos != null && maxWidth >= 1000.dp
        Column(Modifier.fillMaxSize()) {
            cabeceraGlobal?.invoke(compacta)
            if (cabeceraGlobal != null) HorizontalDivider()
            if (!compacta) {
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    Column(
                        modifier = Modifier
                            .weight(if (tresColumnas) 0.29f else 0.38f)
                            .fillMaxHeight()
                            .testTag("ResumenPagoMixto")
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(horizontal = espacio.lg),
                    ) {
                        // La cuenta acomoda sus tarjetas (Orden se desliza, Pagos siempre se ve); el saldo queda fijo abajo.
                        Column(Modifier.weight(1f).padding(top = espacio.lg, bottom = espacio.sm)) {
                            cuenta()
                        }
                        saldo()
                    }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Column(
                        modifier = Modifier
                            .weight(if (tresColumnas) 0.43f else 0.62f)
                            .fillMaxHeight()
                            .testTag("EditorPagoMixto")
                            .padding(horizontal = espacio.lg),
                    ) {
                        cabecera(false)
                        cobro(Modifier.weight(1f))
                        pie(tresColumnas)
                    }
                    if (tresColumnas) {
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Box(
                            Modifier.weight(0.28f).fillMaxHeight().testTag("MetodosPagoMixto")
                                .padding(horizontal = espacio.lg, vertical = espacio.md),
                        ) {
                            metodos?.invoke(Modifier.fillMaxSize())
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = espacio.lg)) {
                    cabecera(true)
                    cobro(Modifier.weight(1f).testTag("EditorPagoMixto"))
                    pie(false)
                    saldo()
                }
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
    preparados: List<PagoPreparadoDeMesa> = emptyList(),
    efectivoDelUltimoPreparado: Int? = null,
    onEditarPreparado: ((Long) -> Unit)? = null,
    onVerRegistrado: ((String) -> Unit)? = null,
    /** En la columna de la cuenta: la Orden se desliza y Pagos siempre se ve (máx. 45 % del alto). En una hoja, false. */
    acotada: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val espacio = AvoqadoTheme.spacing
    val contenido: @Composable (maxPagos: Dp?) -> Unit = { maxPagos ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(espacio.sm)) {
            Text(tituloCuenta, style = MaterialTheme.typography.titleLarge)
            if (!mesero.isNullOrBlank()) {
                Text("Atiende $mesero", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TarjetaDeCuenta(
                "Orden",
                items.size.takeIf { it > 0 }?.let { if (it == 1) "1 producto" else "$it productos" },
                if (maxPagos != null) Modifier.weight(1f, fill = false) else Modifier,
            ) {
                if (items.isNotEmpty()) {
                    Column(
                        if (maxPagos != null) Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()) else Modifier,
                        verticalArrangement = Arrangement.spacedBy(espacio.xxs),
                    ) {
                        for ((item, piezas) in items.conSusCombos()) {
                            RenglonDeImporte(item.weightSummary?.let { "${item.name} · $it" } ?: "${item.quantity} × ${item.name}", formatMoneyFromCents(item.lineTotal))
                            for (pieza in piezas) PiezaDelCombo(pieza)
                        }
                    }
                    HorizontalDivider()
                }
                // hz:c17d3715:D2: como en la cuenta de la mesa: el descuento resta en verde, lo demás suma con «+».
                for (ajuste in cuenta.ajustes) {
                    val monto = formatMoneyFromCents(ajuste.cents)
                    if (ajuste.cents < 0) RenglonDeImporte(ajuste.etiqueta, monto, color = Success)
                    else RenglonDeImporte(ajuste.etiqueta, "+$monto", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                RenglonDeImporte("Consumo", formatMoneyFromCents(cuenta.baseDeLaCuentaCents), destacado = true)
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
            }
            TarjetaDeCuenta("Pagos", null, if (maxPagos != null) Modifier.heightIn(max = maxPagos) else Modifier) {
                Column(if (maxPagos != null) Modifier.verticalScroll(rememberScrollState()) else Modifier) {
                    FilasDePagos(
                        cuenta, comprobantes, onImprimirComprobante, habilitarImpresion,
                        preparados = preparados, onEditarPreparado = onEditarPreparado, onVerRegistrado = onVerRegistrado,
                        efectivoDelUltimoPreparado = efectivoDelUltimoPreparado, conTitulo = false,
                    )
                }
            }
        }
    }
    if (acotada) BoxWithConstraints(modifier.fillMaxWidth()) {
        // Codex v5 #9: abajo de 360 dp no caben Orden y Pagos con su propio desliz: se desliza todo junto.
        // hz:c17d3715:D2: lo que ocupan los renglones de más lo cede Pagos, que se desliza; si no, se comían la lista y «Total».
        if (maxHeight >= 360.dp) contenido(maxOf(maxHeight * 0.45f, 140.dp) - 26.dp * cuenta.ajustes.size)
        else Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { contenido(null) }
    }
    else Box(modifier.fillMaxWidth()) { contenido(null) }
}

/** Una tarjeta blanca con su título chico (Orden, Pagos): separa lo que se consumió de cómo se paga (v5, 29-nov). */
@Composable
private fun TarjetaDeCuenta(
    titulo: String,
    detalle: String?,
    modifier: Modifier,
    contenido: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val espacio = AvoqadoTheme.spacing
    val colores = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        color = colores.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, colores.outlineVariant),
    ) {
        Column(
            Modifier.padding(horizontal = espacio.md, vertical = espacio.sm),
            verticalArrangement = Arrangement.spacedBy(espacio.xs),
        ) {
            Row(Modifier.fillMaxWidth()) {
                Text(
                    titulo.uppercase(), style = MaterialTheme.typography.labelMedium, color = colores.onSurfaceVariant,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                detalle?.let { Text(it.uppercase(), style = MaterialTheme.typography.labelMedium, color = colores.onSurfaceVariant) }
            }
            contenido()
        }
    }
}

@Composable
internal fun SaldoDeMesa(
    /** Lo que todavía no tiene forma de pago: baja en cuanto se agrega un pago (founder, 29-nov). */
    porPagarCents: Int,
    finalizar: (() -> Unit)?,
    saldoPorConfirmar: Boolean = false,
    /** Lo que la mesa debe de verdad; sólo se enseña cuando hay pagos sin cobrar (si no, es igual a «Por pagar»). */
    saldoDeLaMesaCents: Int? = null,
    textoAccion: String = "Finalizar cobro",
    avisoDeRegistro: String? = null,
    /** hz:0e17ea18:D2: «Son otros pagos», cuando otro cobró de la cuenta desde que se prepararon estos pagos. */
    onSonOtrosPagos: (() -> Unit)? = null,
) {
    val espacio = AvoqadoTheme.spacing
    // Un destello verde cuando baja, para que se note que el pago agregado ya cuenta.
    var anterior by remember { mutableIntStateOf(porPagarCents) }
    var destello by remember { mutableStateOf(false) }
    LaunchedEffect(porPagarCents) {
        if (porPagarCents < anterior) {
            destello = true
            kotlinx.coroutines.delay(900)
            destello = false
        }
        anterior = porPagarCents
    }
    val colorDelMonto by androidx.compose.animation.animateColorAsState(
        if (destello) Success else MaterialTheme.colorScheme.onSurface, label = "porPagar",
    )
    Column(Modifier.fillMaxWidth().padding(bottom = espacio.sm), verticalArrangement = Arrangement.spacedBy(espacio.xxs)) {
        HorizontalDivider()
        saldoDeLaMesaCents?.let {
            RenglonDeImporte("Saldo de la mesa", formatMoneyFromCents(it))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (saldoPorConfirmar) "Último saldo consultado" else "Por pagar",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                formatMoneyFromCents(porPagarCents),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.SemiBold,
                color = colorDelMonto,
            )
        }
        avisoDeRegistro?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        onSonOtrosPagos?.let { alRevisar ->
            androidx.compose.material3.OutlinedButton(
                onClick = alRevisar,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).sinTeclasDeClic(LocalEsEscritorio.current),
                shape = RoundedCornerShape(50),
            ) { Text("Son otros pagos", style = MaterialTheme.typography.titleSmall) }
        }
        if (!saldoPorConfirmar) Button(
            onClick = { finalizar?.invoke() },
            enabled = finalizar != null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).sinTeclasDeClic(LocalEsEscritorio.current),
            shape = RoundedCornerShape(50),
        ) {
            Text(textoAccion, style = MaterialTheme.typography.titleMedium)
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
    /** Codex v5 r4: el aviso único «Entrega el cambio» también mientras se cobra o falta confirmar el saldo. */
    aviso: @Composable () -> Unit = {},
) {
    val espacio = AvoqadoTheme.spacing
    val abrirRecibo = LocalUriHandler.current
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = espacio.lg),
        verticalArrangement = Arrangement.spacedBy(espacio.md),
    ) {
        Text(
            when {
                saldoPorConfirmar -> "Pago cobrado"
                registrando -> "Cobrando…"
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
        aviso()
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
                pago.propinaRegistradaCents?.let { RenglonDeImporte("Propina registrada", formatMoneyFromCents(it)) }
                if (pago.redondeoCents != 0) {
                    RenglonDeImporte("Redondeo", com.avoqado.pos.payment.domain.importeDeRedondeo(pago.redondeoCents))
                }
                // Codex v5 r3: antes de cobrar es una vista previa; mientras se cobra o ya cobrado, lo dice el aviso «Entrega el cambio».
                if (!registrando && !saldoPorConfirmar) pago.cambioCents?.takeIf { it > 0 }?.let {
                    AvisoDeCambioEnMesa("Cambio a devolver", formatMoneyFromCents(it))
                }
                if (saldoPorConfirmar) pago.urlDelReciboDelPago?.let { url ->
                    TextButton(onClick = { abrirRecibo.openUri(url) }, enabled = !sinRed) {
                        Text("Ver ticket del pago")
                    }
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
private fun PalomitaDePagado() {
    Box(Modifier.size(24.dp).background(Success.copy(alpha = 0.20f), RoundedCornerShape(50)), contentAlignment = Alignment.Center) {
        Icon(Icons.Filled.Check, contentDescription = "Pago registrado", tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(16.dp))
    }
}

@Composable
internal fun FilasDePagos(
    cuenta: EstadoDeLaCuenta,
    comprobantes: Map<String, String>,
    onImprimirComprobante: ((String) -> Unit)?,
    habilitarImpresion: Boolean = true,
    mostrarAjuste: Boolean = false,
    preparados: List<PagoPreparadoDeMesa> = emptyList(),
    efectivoDelUltimoPreparado: Int? = null,
    onEditarPreparado: ((Long) -> Unit)? = null,
    onVerRegistrado: ((String) -> Unit)? = null,
    /** Dentro de la tarjeta «Pagos» el título ya está arriba. */
    conTitulo: Boolean = true,
    /** Los cambios que ya dijo el aviso «Entrega el cambio» en esta pantalla: sus filas no lo repiten (30-nov). */
    cambiosYaAvisados: List<PaymentFlowViewModel.CambioDeMesa> = emptyList(),
) {
    val espacio = AvoqadoTheme.spacing
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(espacio.xs),
    ) {
        if (conTitulo) Text("Pagos", style = MaterialTheme.typography.titleSmall)
        val conAnticipo = cuenta.pagadoEnLineaCents > 0
        if (cuenta.pagos.isEmpty() && preparados.isEmpty() && !conAnticipo) {
            Text("Aún no hay pagos.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (conAnticipo) {
            if (conTitulo) HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = espacio.xs), horizontalArrangement = Arrangement.spacedBy(espacio.sm)) {
                PalomitaDePagado()
                RenglonDeImporte(nombreDelAnticipo(cuenta.pagadoEnLineaEtiqueta), formatMoneyFromCents(cuenta.pagadoEnLineaCents))
            }
        }
        val sinRepetirCambio = filasConCambioYaAvisado(cuenta.pagos, cambiosYaAvisados)
        for ((indice, pago) in cuenta.pagos.withIndex()) {
            if (conTitulo || conAnticipo || indice > 0) HorizontalDivider()
            Row(
                Modifier.fillMaxWidth().then(
                    if (onVerRegistrado != null) Modifier.heightIn(min = AvoqadoTheme.dimensions.touchTarget)
                        .clickable { onVerRegistrado(pago.paymentId) }
                    else Modifier,
                ).padding(vertical = espacio.xs),
                horizontalArrangement = Arrangement.spacedBy(espacio.sm),
            ) {
                PalomitaDePagado()
                Column(Modifier.weight(1f)) {
                    RenglonDeImporte(pago.etiqueta, formatMoneyFromCents(pago.montoCents))
                    if (onVerRegistrado != null) Text("Pagado", style = MaterialTheme.typography.bodySmall)
                    if (pago.redondeoCents != 0) {
                        RenglonDeImporte("Redondeo", com.avoqado.pos.payment.domain.importeDeRedondeo(pago.redondeoCents))
                    }
                    pago.recibidoCents?.let { recibido ->
                        val cambio = pago.cambioCents?.takeIf { pago.paymentId !in sinRepetirCambio && (it > 0 || onVerRegistrado != null) }
                            ?.let { " · Cambio ${formatMoneyFromCents(it)}" }.orEmpty()
                        Text("Recibido ${formatMoneyFromCents(recibido)}$cambio", style = MaterialTheme.typography.bodySmall)
                    }
                    val ultimos4 = comprobantes[pago.paymentId]
                    if (onImprimirComprobante != null && ultimos4 != null) {
                        BotonDeComprobanteDeTarjeta(ultimos4, habilitarImpresion) { onImprimirComprobante(pago.paymentId) }
                    }
                }
                if (onVerRegistrado != null) Icon(Icons.Filled.ChevronRight, contentDescription = null)
            }
        }
        for ((indice, pago) in preparados.withIndex()) {
            if (conTitulo || conAnticipo || indice > 0 || cuenta.pagos.isNotEmpty()) HorizontalDivider()
            Row(
                Modifier.fillMaxWidth().heightIn(min = AvoqadoTheme.dimensions.touchTarget)
                    .clickable(enabled = onEditarPreparado != null) { onEditarPreparado?.invoke(pago.numero) }
                    .padding(vertical = espacio.sm),
                horizontalArrangement = Arrangement.spacedBy(espacio.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Edit, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.weight(1f)) {
                    // Sin etiqueta (founder, 29-nov): el lápiz dice que aún se puede cambiar; lo cobrado lleva ✓ «Pagado».
                    RenglonDeImporte(pago.forma.etiquetaDePreparado(), formatMoneyFromCents(pago.montoCents), true)
                    (pago.forma as? FormaPreparadaDeMesa.Efectivo)?.recibidoCents?.let { recibido ->
                        val minimo = if (indice == preparados.lastIndex) efectivoDelUltimoPreparado ?: pago.montoCents else pago.montoCents
                        val cambio = recibido - minimo
                        Text(
                            if (cambio >= 0) "Recibido ${formatMoneyFromCents(recibido)} · Cambio ${formatMoneyFromCents(cambio)}"
                            else "Recibido ${formatMoneyFromCents(recibido)} · Falta ${formatMoneyFromCents(-cambio)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Icon(Icons.Filled.ChevronRight, contentDescription = null)
            }
        }
        if (mostrarAjuste) {
            val ajuste = cuenta.totalCents.toLong() - cuenta.pagadoEnLineaCents - cuenta.pagos.sumOf { it.montoCents.toLong() }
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

internal fun FormaPreparadaDeMesa.etiquetaDePreparado(): String = when (this) {
    is FormaPreparadaDeMesa.Efectivo -> "Efectivo"
    is FormaPreparadaDeMesa.Tarjeta -> "Tarjeta · $nombre"
    is FormaPreparadaDeMesa.Otro -> when (val medio = choice) {
        is ManualPaymentChoice.Fixed -> medio.method.label
        is ManualPaymentChoice.Tender -> medio.option.name
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModificarPagoPreparadoSheet(
    pago: PagoPreparadoDeMesa,
    maximoCents: Int,
    onGuardar: (Int) -> Unit,
    onQuitar: () -> Unit,
    onDismiss: () -> Unit,
    /** Lo que se pediría en efectivo con ese monto (con redondeo); sólo importa si la fila trae lo recibido. */
    efectivoPara: (Int) -> Int = { it },
    /** Si con ese monto los demás efectivos siguen alcanzando (otra fila puede pasar a liquidar y pedir redondeo). */
    valida: (Int) -> Boolean = { true },
) {
    val foco = remember { FocusRequester() }
    val espacio = AvoqadoTheme.spacing
    val enWindows = LocalEsEscritorio.current
    var monto by rememberSaveable(pago.numero, pago.montoCents) { mutableIntStateOf(pago.montoCents) }
    // Codex v5 #6 y r2: un efectivo con lo recibido capturado sólo se guarda si lo recibido alcanza (con su redondeo).
    val recibido = (pago.forma as? FormaPreparadaDeMesa.Efectivo)?.recibidoCents
    fun alcanza(cents: Int) = recibido == null || recibido >= efectivoPara(cents)
    fun sePuedeGuardar(cents: Int) = cents in 1..maximoCents && alcanza(cents) && valida(cents)
    var inicial by rememberSaveable(pago.numero, pago.montoCents) { mutableStateOf(true) }
    fun editar(tecla: Char?, borrar: Boolean): Boolean {
        monto = montoConTecla(if (inicial && !borrar) 0 else monto, tecla, borrar) ?: return false
        inicial = false
        return true
    }
    fun borrarMonto() { monto = 0; inicial = false }
    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = null,
        conXPropia = true,
    ) {
        LaunchedEffect(Unit) { foco.requestFocus() }
        Column(
            Modifier.fillMaxWidth().focusRequester(foco).onPreviewKeyEvent { e ->
                if (!enWindows) return@onPreviewKeyEvent false   // ver `montoConTecla`
                if (e.key == Key.Escape) {
                    if (e.type == KeyEventType.KeyDown) onDismiss()
                    return@onPreviewKeyEvent true
                }
                if (e.type != KeyEventType.KeyDown || e.isCtrlPressed || e.isAltPressed || e.isMetaPressed || e.isShiftPressed) {
                    return@onPreviewKeyEvent false
                }
                if (e.key == Key.C) {
                    borrarMonto()
                    true
                } else editar(e.utf16CodePoint.takeIf { it > 0 }?.toChar(), e.key == Key.Backspace)
            }.focusable().verticalScroll(rememberScrollState()).padding(espacio.lg),
            verticalArrangement = Arrangement.spacedBy(espacio.sm),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Modificar monto", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                CloseButton(onClick = onDismiss)
            }
            Text(pago.forma.etiquetaDePreparado(), style = MaterialTheme.typography.bodyMedium)
            RenglonDeImporte("Monto de este pago", formatMoneyFromCents(monto), true, MaterialTheme.typography.displayMedium)
            Text(
                if (recibido != null && monto in 1..maximoCents && !alcanza(monto))
                    "Recibiste ${formatMoneyFromCents(recibido)}: no alcanza para ${formatMoneyFromCents(efectivoPara(monto))}. Quita este pago y captura otra vez lo recibido."
                else if (monto in 1..maximoCents && !valida(monto))
                    "Con este monto, otro pago en efectivo ya no alcanzaría con lo que te dieron. Corrige ese pago primero."
                else "Puedes poner hasta ${formatMoneyFromCents(maximoCents)}.",
                style = MaterialTheme.typography.bodySmall,
            )
            BorrarMonto(monto != 0, ::borrarMonto)
            TecladoDePago(true, { it.forEach { digito -> editar(digito, false) } }, { editar(null, true) })
            PrimaryButton(
                text = "Guardar monto",
                onClick = { if (sePuedeGuardar(monto)) onGuardar(monto) },
                enabled = sePuedeGuardar(monto),
                fullWidth = true,
                modifier = Modifier.sinTeclasDeClic(enWindows),
            )
            TextButton(onClick = onQuitar, modifier = Modifier.fillMaxWidth().sinTeclasDeClic(enWindows)) {
                Text("Quitar de este cobro", color = MaterialTheme.colorScheme.error)
            }
        }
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
    onLimpiarMonto: (() -> Unit)? = null,
    prepararEnLista: Boolean = false,
    billetes: List<Int> = emptyList(),
    billeteElegido: Int? = null,
    onBillete: (Int) -> Unit = {},
    /** La casilla «Recibí en efectivo» (v5): va junto al monto; en compacto, en un renglón y en lugar de la instrucción. */
    recibido: (@Composable (enUnRenglon: Boolean) -> Unit)? = null,
    /** Codex v5 #8: los pagos listos suman más de lo que debe la mesa (otra caja cobró): hay que corregir antes. */
    sobreasignado: Boolean = false,
    /** Codex v5 r2: por qué todavía no se puede finalizar aunque ya esté todo repartido (p. ej. sin red). */
    motivoSinFinalizar: String? = null,
    /** Con un cambio por entregar no hay teclas hasta «Listo»: su aviso las empujaba y tapaba las últimas filas (hz:d5513640:D6). */
    cambioPorEntregar: Boolean = false,
) {
    val espacio = AvoqadoTheme.spacing
    val anchoMinimo = 390.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // En un teléfono también por ancho: junto al importe, «Recibí en efectivo» le dejaba 136 dp y «$1,240.00» se partía (hz:9a3fa1e1:D4).
        // El editor mide 328 dp ahí y 398 o más en cualquier tableta. Con la letra grande también se partía en una tableta de ~1,000 dp: el
        // ancho que se pide crece con la letra (hz:d5513640:D6).
        val compacto = maxHeight < (if (prepararEnLista) 360.dp else 340.dp) || (prepararEnLista && maxWidth < anchoMinimo)
        // El hueco de «Recibí en efectivo» se aparta desde antes de que salga. Si entrara al poner la primera cifra, bajaría las teclas y la
        // segunda caería en otra: en un teléfono, teclear 50 escribía 58 (hz:9a3fa1e1:D4).
        val huecoDeRecibido = when {
            !prepararEnLista -> 0.dp
            compacto -> 44.dp
            else -> 76.dp
        }
        // Lo que no son teclas, con sus huecos de 4: el renglón de arriba, el monto o la instrucción, y lo apartado.
        // Con la letra grande, «Monto de este pago» pide dos renglones y ese renglón crece: a la última fila le faltaban 9 dp.
        // Un renglón no mide `lineHeight.toDp()`: Android agranda menos las cifras grandes y Compose lo saca de la letra, en pixeles enteros.
        val dosRenglones = with(LocalDensity.current) {
            MaterialTheme.typography.titleSmall.run { ceil(fontSize.toPx() * (lineHeight.value / fontSize.value)).toDp() }
        } * 2
        val altoDelMonto =
            if (compacto) 20.dp + maxOf(44.dp, dosRenglones) + maxOf(16.dp, huecoDeRecibido) else 91.dp + maxOf(41.dp, huecoDeRecibido)
        // En dp enteros: con fracción, cada tecla se redondea para arriba y a la última fila le cortaba la orilla.
        val altoTecla = ((maxHeight - altoDelMonto).value.toInt() / 4).dp.coerceIn(if (compacto) 40.dp else 48.dp, 112.dp)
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
            if (montoCents != porPagarCents && onUsarSaldo != null && !cambioPorEntregar) {
                TextButton(
                    onClick = onUsarSaldo,
                    enabled = editable,
                    modifier = if (compacto) Modifier.height(44.dp) else Modifier,
                    // Sin aire arriba y abajo: con la letra grande son dos renglones y el segundo salía cortado (hz:9a3fa1e1:D4).
                    contentPadding = if (compacto) PaddingValues(horizontal = 12.dp) else ButtonDefaults.TextButtonContentPadding,
                ) {
                    Text("Todo lo que falta", style = MaterialTheme.typography.bodySmall, textDecoration = TextDecoration.Underline)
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
            val instruccion = when {
                prepararEnLista && sobreasignado -> "Los pagos listos suman más de lo que debe la mesa. Corrige o quita uno."
                prepararEnLista && porPagarCents == 0 && motivoSinFinalizar != null -> motivoSinFinalizar
                prepararEnLista && porPagarCents == 0 -> "Ya elegiste cómo se paga todo. Toca «Finalizar cobro»."
                prepararEnLista && montoCents > porPagarCents -> "Puedes poner hasta ${formatMoneyFromCents(porPagarCents)}."
                prepararEnLista && montoCents == 0 -> "Ingresa un monto y elige cómo se pagará."
                prepararEnLista && montoCents == porPagarCents -> "Elige cómo se paga lo que falta."
                prepararEnLista -> "Quedarían ${formatMoneyFromCents(porPagarCents - montoCents)} por pagar"
                sinRed -> "Sin conexión: cobra el saldo completo con una sola forma."
                montoCents > porPagarCents -> "Puedes aplicar hasta ${formatMoneyFromCents(porPagarCents)} a la cuenta."
                montoCents == porPagarCents -> "Elige la forma de pago del último pago para finalizar."
                montoCents == 0 -> "Ingresa cuánto paga esta persona."
                else -> "Quedarán ${formatMoneyFromCents(porPagarCents - montoCents)} por pagar"
            }
            val renglonDeInstruccion: @Composable () -> Unit = {
                if (!cambioPorEntregar && (billeteElegido == null || recibido != null)) {
                    Text(
                        instruccion, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis,
                        maxLines = if (compacto && prepararEnLista) 2 else 1, style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Box(Modifier.fillMaxWidth().heightIn(min = huecoDeRecibido), contentAlignment = Alignment.Center) {
                when {
                    compacto -> if (recibido != null) recibido(true) else renglonDeInstruccion()
                    recibido != null -> Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(espacio.md),
                    ) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { valor() }
                        recibido(false)
                    }
                    else -> valor()
                }
            }
            if (!compacto) renglonDeInstruccion()
            aviso?.invoke()
            if (!cambioPorEntregar) TecladoDePago(
                editable, onDigitos, onBorrar, altoTecla,
                onLimpiarMonto = onLimpiarMonto, montoEditableParaLimpiar = montoCents != 0,
                billetes = billetes, billeteElegido = billeteElegido, onBillete = onBillete,
            )
        }
    }
}

@Composable
internal fun BorrarMonto(habilitado: Boolean, onBorrar: () -> Unit) {
    TextButton(
        onClick = onBorrar,
        enabled = habilitado,
        modifier = Modifier.heightIn(min = AvoqadoTheme.dimensions.touchTarget),
    ) {
        TeclaDeAtajo("C", Modifier.padding(end = AvoqadoTheme.spacing.xs))
        Text("Borrar monto", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun TecladoDePago(
    editable: Boolean,
    onDigitos: (String) -> Unit,
    onBorrar: () -> Unit,
    altoTecla: Dp = 48.dp,
    onLimpiarMonto: (() -> Unit)? = null,
    montoEditableParaLimpiar: Boolean = false,
    billetes: List<Int> = emptyList(),
    billeteElegido: Int? = null,
    onBillete: (Int) -> Unit = {},
) {
    val espacio = AvoqadoTheme.spacing
    val enWindows = LocalEsEscritorio.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(espacio.xxs)) {
        val filas = listOf(
            listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"),
            if (onLimpiarMonto != null) listOf("C", "0", "00", "") else listOf("00", "0", ""),
        )
        for ((indice, fila) in filas.withIndex()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(espacio.xxs)) {
                for (tecla in fila) {
                    OutlinedButton(
                        onClick = {
                            when (tecla) {
                                "" -> onBorrar()
                                "C" -> onLimpiarMonto?.invoke()
                                else -> onDigitos(tecla)
                            }
                        },
                        enabled = editable && (tecla != "C" || montoEditableParaLimpiar),
                        modifier = Modifier.weight(1f).height(altoTecla).sinTeclasDeClic(enWindows)
                            .then(if (tecla == "C") Modifier.semantics { contentDescription = "Borrar monto" } else Modifier),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = espacio.xxs),
                        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    ) {
                        if (tecla.isEmpty()) Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = "Borrar un dígito")
                        else Text(tecla, style = MaterialTheme.typography.titleLarge)
                    }
                }
                if (onLimpiarMonto != null && indice < 3) {
                    val billete = billetes.getOrNull(indice)
                    if (billete == null) Spacer(Modifier.weight(1f))
                    else {
                        val etiqueta = formatCompactAmount(billete)
                        val elegido = billete == billeteElegido
                        OutlinedButton(
                            onClick = { onBillete(billete) },
                            enabled = editable,
                            modifier = Modifier.weight(1f).height(altoTecla).sinTeclasDeClic(enWindows)
                                .semantics { contentDescription = "Recibí $etiqueta" },
                            // El billete elegido se rellena (v5): se ve de lejos cuál tocaste.
                            colors = if (elegido) androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ) else androidx.compose.material3.ButtonDefaults.outlinedButtonColors(),
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (elegido) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = espacio.xxs),
                            shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Recibí", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                Text(etiqueta, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun billetesSugeridosParaMesa(importeEnEfectivo: Int): List<Int> {
    if (importeEnEfectivo <= 0) return emptyList()
    val billetes = listOf(2_000, 5_000, 10_000, 20_000, 50_000, 100_000)
    val siguientes = ((maxOf(100_000L, importeEnEfectivo.toLong()) / 50_000L) + 1) * 50_000L
    return (billetes.filter { it > importeEnEfectivo } +
        (0..2).mapNotNull { salto -> (siguientes + salto * 50_000L).takeIf { it <= Int.MAX_VALUE }?.toInt() })
        .take(3)
}

/**
 * La casilla «Recibí en efectivo» (v5, 29-nov; como el «Amount tendered» de Toast). Tocarla hace que el teclado escriba aquí;
 * un billete del teclado la llena. Compara contra [efectivoCents], lo que se pide en efectivo ya redondeado.
 * [enUnRenglon]: en un teléfono, para que quepa con las cuatro filas de teclas.
 */
@Composable
internal fun CasillaRecibido(
    efectivoCents: Int,
    recibidoCents: Int?,
    escribiendo: Boolean,
    habilitada: Boolean,
    onClick: () -> Unit,
    enUnRenglon: Boolean = false,
) {
    val colores = MaterialTheme.colorScheme
    val espacio = AvoqadoTheme.spacing
    val estado = recibidoContra(efectivoCents, recibidoCents)
    // El verde del tema (#34C759) no se lee sobre su propio tinte en claro: ahí va el verde de los descuentos.
    val verde = if (colores.surface.luminance() < 0.5f) Success else com.avoqado.pos.designsystem.theme.DiscountText
    val fondo = if (estado is Recibido.Devuelve) Success.copy(alpha = 0.14f) else Color.Transparent
    val borde = when {
        escribiendo && estado is Recibido.Devuelve -> verde
        escribiendo -> colores.onSurface
        estado is Recibido.Devuelve -> Color.Transparent
        else -> colores.outline
    }
    Surface(
        modifier = (if (enUnRenglon) Modifier.fillMaxWidth().heightIn(min = 44.dp) else Modifier.widthIn(min = 180.dp)).testTag("CasillaRecibi")
            .sinTeclasDeClic(LocalEsEscritorio.current)
            .clickable(enabled = habilitada, onClick = onClick),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        color = fondo,
        border = androidx.compose.foundation.BorderStroke(if (escribiendo) 2.dp else 1.dp, borde),
    ) {
        val textos: @Composable () -> Unit = {
            val recibidoTexto = recibidoCents?.let(::formatMoneyFromCents).orEmpty()
            when (estado) {
                Recibido.SinDato -> {
                    Text("Recibí en efectivo", style = MaterialTheme.typography.labelLarge, color = colores.onSurfaceVariant)
                    Text(if (escribiendo) formatMoneyFromCents(0) else "—", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        if (escribiendo) "Escribe lo que te dieron" else "Toca un billete o aquí",
                        style = MaterialTheme.typography.bodySmall, color = colores.onSurfaceVariant,
                    )
                }
                is Recibido.Devuelve -> {
                    Text("Devuelve", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = verde)
                    Text(formatMoneyFromCents(estado.cents), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold, color = verde)
                    Text("Recibí $recibidoTexto", style = MaterialTheme.typography.bodySmall, color = colores.onSurfaceVariant)
                }
                is Recibido.Falta -> {
                    Text("Recibí $recibidoTexto", style = MaterialTheme.typography.labelLarge)
                    Text("Falta ${formatMoneyFromCents(estado.cents)}", style = MaterialTheme.typography.headlineMedium, color = colores.error)
                    if (!enUnRenglon) Text(
                        "Sigue escribiendo o toca un billete",
                        style = MaterialTheme.typography.bodySmall, color = colores.onSurfaceVariant,
                    )
                }
            }
        }
        val orilla = Modifier.padding(horizontal = espacio.md, vertical = if (enUnRenglon) 0.dp else espacio.sm)
            .semantics { liveRegion = LiveRegionMode.Polite }
        if (enUnRenglon) Row(orilla, Arrangement.SpaceBetween, Alignment.CenterVertically) { textos() }
        else Column(orilla, horizontalAlignment = Alignment.End) { textos() }
    }
}

@Composable
internal fun RenglonDeImporte(
    etiqueta: String,
    monto: String,
    destacado: Boolean = false,
    estiloMonto: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = Color.Unspecified,
) {
    val estilo = MaterialTheme.typography.bodyMedium
    val peso = if (destacado) FontWeight.SemiBold else null
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(etiqueta, modifier = Modifier.weight(1f), style = estilo, fontWeight = peso, color = color)
        Spacer(Modifier.padding(horizontal = AvoqadoTheme.spacing.xs))
        Text(monto, style = estiloMonto, fontWeight = peso, color = color)
    }
}

/** hz:2d85d6fc:D21: una pieza de un combo: sin precio, que va en el renglón del combo. */
@Composable
internal fun PiezaDelCombo(pieza: PaymentItem) {
    val gris = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(start = AvoqadoTheme.spacing.md)) {
        Text(if (pieza.quantity > 1) "${pieza.quantity} × ${pieza.name}" else pieza.name, style = MaterialTheme.typography.bodyMedium, color = gris)
        pieza.detalle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = gris) }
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
    val preparacion: PreparacionDeMesa? = null,
    val onPrepararEfectivo: (Int, Int?) -> Unit = { _, _ -> },
    val onPrepararTarjeta: (Int) -> Unit = {},
    val onPrepararOtro: (Int, ManualPaymentChoice) -> Unit = { _, _ -> },
    val onModificarPreparado: (Long, Int) -> Unit = { _, _ -> },
    val onQuitarPreparado: (Long) -> Unit = {},
    val onRegistrarPreparados: (PreparacionDeMesa) -> Unit = {},
    val onVerRegistrado: (String) -> Unit = {},
    val onRegistrarAbono: (PreparacionDeMesa, Long) -> Unit = { _, _ -> },
    /** hz:0e17ea18:D2: «Son otros pagos», con los pagos de otros que se ven en pantalla. */
    val onConfirmarPagosDeOtros: (Set<String>) -> Unit = {},
    val efectivoParaPreparar: (Int) -> Int = { it },
    /** Codex v5 #5: lo que se pide en efectivo para la última fila ya preparada, con el reparto del registro. */
    val efectivoDeLaUltimaFila: () -> Int? = { null },
    /** Codex v5 r2: lo que se pediría en efectivo si la fila [numero] pasara a ese monto (con redondeo). */
    val efectivoAlEditarFila: (numero: Long, montoCents: Int) -> Int = { _, monto -> monto },
    /** Codex v5 r3: si con ese monto todos los efectivos siguen alcanzando con lo recibido (otra fila puede pasar a liquidar). */
    val edicionValida: (numero: Long, montoCents: Int) -> Boolean = { _, _ -> true },
    /** Codex v5 r3: la cuenta se abrió desde la copia sin red; aunque vuelva internet, el registro sigue las reglas sin red. */
    val abiertaSinRed: Boolean = false,
) {
    internal fun porPagarCon(propinaCents: Int): Int = cuenta.faltaCents + propinaCents
}

/**
 * Qué filas del recibo no repiten su cambio porque el aviso ya lo dice. Por id del pago. Un efectivo cobrado en cola se avisa
 * con una llave del cajón y su fila llega con el id del SERVIDOR (Codex recibo r2 #1): ése se empareja por (recibido, cambio)
 * sólo si cuadran tantas filas como avisos; si dos clientes pagaron igual y no se sabe cuál es, las dos lo repiten (r3).
 * Un abono cuyo aviso se perdió al reiniciar la app sigue diciendo su cambio en la fila (r1 #1). Repetir es seguro; esconder no.
 */
internal fun filasConCambioYaAvisado(
    pagos: List<com.avoqado.pos.payment.domain.PagoDeLaCuenta>,
    avisados: List<PaymentFlowViewModel.CambioDeMesa>,
): Set<String> {
    val ids = pagos.mapTo(HashSet()) { it.paymentId }
    val porId = avisados.filter { it.paymentId in ids }.mapTo(HashSet()) { it.paymentId }
    val porImporte = avisados.filter { it.paymentId !in ids }.groupBy { it.recibidoCents to it.cents }.flatMap { (llave, avisos) ->
        val filas = pagos.filter { it.paymentId !in porId && it.recibidoCents == llave.first && (it.cambioCents ?: 0) == llave.second }
        if (filas.size == avisos.size) filas.map { it.paymentId } else emptyList()
    }
    return porId + porImporte
}
