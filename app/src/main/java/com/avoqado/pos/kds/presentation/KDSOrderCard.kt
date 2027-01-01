package com.avoqado.pos.kds.presentation

import com.avoqado.pos.pos.domain.juntarExtrasRepetidos
import com.avoqado.pos.pos.domain.separarNotaDelExtra
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.kds.domain.BotonTerminar
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.KDSOrderStatus
import com.avoqado.pos.kds.domain.RetiroDeRenglon
import com.avoqado.pos.kds.domain.TextosDeCocina
import com.avoqado.pos.kds.domain.TextosDeReparto
import com.avoqado.pos.kds.domain.gruposPorTiempo
import com.avoqado.pos.kds.domain.llegoTarde
import com.avoqado.pos.kds.domain.quitado
import com.avoqado.pos.kds.domain.clienteDe
import com.avoqado.pos.kds.domain.esDeUber
import com.avoqado.pos.kds.domain.retiroDelRenglon
import com.avoqado.pos.kds.domain.sePuedeCancelar

// MARK: - Color Constants

private val PreparingAmber = Color(0xFFFFA000)
private val ReadyGreen = Color(0xFF4CAF50)
private val LateRedBorder = Color(0xFFFF3B30)
private const val LATE_THRESHOLD_MS = 10 * 60 * 1000L

// MARK: - KDS Order Card

@Composable
fun KDSOrderCard(
    order: KDSOrder,
    elapsedText: String,
    isLargeFont: Boolean,
    /** `etiquetaDeEstacion(…)`: «Sin estación» o el nombre de otra estación; `null` = es de esta. */
    etiqueta: String?,
    onListo: () -> Unit,
    modifier: Modifier = Modifier,
    /** Sólo se usan cuando `order.needsAcceptance` — ver el bloque de acciones abajo. */
    onAcceptDelivery: () -> Unit = {},
    onDenyDelivery: () -> Unit = {},
    canPreparation: (com.avoqado.pos.kds.domain.PreparationAction) -> Boolean = { false },
    onPreparation: (com.avoqado.pos.kds.domain.KDSOrderItem, com.avoqado.pos.kds.domain.PreparationAction, Int, com.avoqado.pos.kds.domain.PreparationState?, String?) -> Unit = { _, _, _, _, _ -> },
    /** hz:6ee38407:D2: «Terminar comanda» de una comanda con tiempos (la pantalla decide el estado y confirma antes). */
    terminar: BotonTerminar = BotonTerminar.OCULTO,
    /** Su «Terminar» va al SERVIDOR: el botón trabaja, no acepta otro toque y los avances de cada producto esperan. */
    terminando: Boolean = false,
    onTerminar: () -> Unit = {},
    /** Pedido de reparto: «Repartidor», «Cancelar pedido» y «No tengo este producto» (con el intento a la vista si es un reintento). */
    avisando: Set<String> = emptySet(),
    onRepartidor: () -> Unit = {},
    onCancelar: () -> Unit = {},
    onNoTengo: (KDSOrderItem, Int?) -> Unit = { _, _ -> },
) {
    val isLate = (System.currentTimeMillis() - order.createdAt) > LATE_THRESHOLD_MS
            && order.status != KDSOrderStatus.READY
            && order.status != KDSOrderStatus.COMPLETED

    val borderColor = when {
        isLate -> LateRedBorder
        else -> when (order.status) {
            KDSOrderStatus.NEW -> MaterialTheme.colorScheme.surfaceContainerHigh
            KDSOrderStatus.PREPARING -> PreparingAmber
            KDSOrderStatus.READY -> ReadyGreen
            KDSOrderStatus.COMPLETED -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
    }

    val cardBorderColor = if (isLate) LateRedBorder else Color.Transparent
    val cancelando = order.id in avisando

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = if (isLate) {
            androidx.compose.foundation.BorderStroke(2.dp, LateRedBorder)
        } else {
            null
        },
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        // El Row de altura intrínseca dejaba acciones del FlowRow con tamaño 0 × 0.
        Column(
            modifier = Modifier.fillMaxWidth()
                .drawBehind { drawRect(borderColor, size = Size(4.dp.toPx(), size.height)) }
                .padding(start = AvoqadoTheme.spacing.md + 4.dp, top = AvoqadoTheme.spacing.md,
                    end = AvoqadoTheme.spacing.md, bottom = AvoqadoTheme.spacing.md),
        ) {
            // Header: Order # + elapsed time
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "#${order.orderNumber}",
                    style = if (isLargeFont) MaterialTheme.typography.headlineSmall
                            else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = elapsedText,
                    style = if (isLargeFont) MaterialTheme.typography.bodyLarge
                            else MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = if (isLate) LateRedBorder
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val urgentProducts = order.items.count { it.preparation?.urgent == true }
            if (urgentProducts > 0) Text("Urgente · $urgentProducts ${if (urgentProducts == 1) "producto" else "productos"}",
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
            // hz:74e85c6b:D2: se mandó cuando esta pantalla no estaba. El mismo tinte que los estados de cada producto: se lee en claro y oscuro.
            if (llegoTarde(order)) Text(
                text = TextosDeCocina.LLEGO_TARDE,
                style = if (isLargeFont) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(top = AvoqadoTheme.spacing.xs)
                    .background(Warning.copy(alpha = .14f), MaterialTheme.shapes.small)
                    .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = AvoqadoTheme.spacing.xxs)
                    .testTag("kds-tarde-${order.id}"),
            )
            // hz:15ec4b14:D25: arriba de los platillos y entera: es donde el MESERO escribe una alergia.
            order.nota?.let { nota -> Text(
                text = "Nota: $nota",
                style = if (isLargeFont) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(top = AvoqadoTheme.spacing.xs)
                    .fillMaxWidth()
                    .background(Warning.copy(alpha = .22f), MaterialTheme.shapes.small)
                    .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = AvoqadoTheme.spacing.xs)
                    .testTag("kds-nota-${order.id}"),
            ) }
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))

            // Order type badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    OrderTypeBadge(orderType = order.orderType)
                    clienteDe(order)?.let { cliente ->
                        Text(
                            text = cliente,
                            style = if (isLargeFont) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = AvoqadoTheme.spacing.xs).testTag("kds-cliente-${order.id}"),
                        )
                    }
                }
                // Antes de aceptar el pedido todavía no hay quien lo recoja.
                if (esDeUber(order) && !order.needsAcceptance) OutlinedButton(
                    onClick = onRepartidor,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("kds-repartidor-${order.id}"),
                ) { Text(TextosDeReparto.REPARTIDOR) }
            }

            // «Sin estación» o el nombre de la estación que la mandó aquí (ya no tiene pantalla propia): la
            // MISMA píldora, para que no lea como un dato distinto.
            if (etiqueta != null) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                OrderTypeBadge(orderType = etiqueta)
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            // Items list — KDS 3.6: en una mesa con tiempos, agrupados bajo «Aperitivos», «Principales»…
            gruposPorTiempo(order.items).forEach { grupo ->
                if (grupo.tiempo != null) {
                    Text(
                        text = grupo.tiempo,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = AvoqadoTheme.spacing.xs),
                    )
                }
                grupo.items.forEach { item ->
                    KDSItemRow(
                        item = item,
                        isLargeFont = isLargeFont,
                        retiro = if (cancelando) RetiroDeRenglon.Nada else retiroDelRenglon(item, System.currentTimeMillis(), item.id in avisando),
                        app = TextosDeReparto.app(order),
                        onNoTengo = { intento -> onNoTengo(item, intento) },
                    )
                    if (order.preparationVersion == 1) {
                        item.preparation?.let { counts ->
                            PreparationBadges(counts, item.pendingPreparation, pulseUrgent = true)
                            // D15: lo anulado en la caja ya no se prepara (el servidor lo rechaza): sin botones.
                            if (!order.needsAcceptance && item.quitado() == null) PreparationControls(item.productName, counts,
                                // D17: «Liberar» sólo aparece si el negocio dejó a la cocina liberar (`canPreparation` lo decide).
                                listOf(com.avoqado.pos.kds.domain.PreparationAction.RELEASE, com.avoqado.pos.kds.domain.PreparationAction.START,
                                    com.avoqado.pos.kds.domain.PreparationAction.READY, com.avoqado.pos.kds.domain.PreparationAction.ACK_URGENT),
                                // D17 (Codex r6 #1): liberar un producto de varias estaciones es de la caja (todas juntas, con su papel).
                                can = { action -> !terminando && canPreparation(action) &&
                                    (action != com.avoqado.pos.kds.domain.PreparationAction.RELEASE ||
                                        (item.stationCount == 1 && !com.avoqado.pos.kds.domain.esLocal(order.id))) },
                                onAction = { action, quantity, from, reason -> onPreparation(item, action, quantity, from, reason) })
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

            // 🔴 Pedido de delivery que NADIE ha aceptado todavía (canal en modo MANUAL).
            // El proveedor da ~11.5 minutos y después lo cancela solo: el cliente se queda
            // sin comida y el rechazo cuenta contra la tasa que Uber exige para no
            // suspender la integración. Por eso esto REEMPLAZA al botón de preparar —
            // ponerse a cocinar antes de aceptar es cocinar algo que quizá ya se canceló.
            if (order.needsAcceptance) {
                Text(
                    text = "Falta aceptarlo en la app de reparto",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = LateRedBorder,
                    modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.xs),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    // "No puedo" va PRIMERO y en tamaño completo, no escondido: cuando se
                    // acabó un ingrediente hay que poder decirlo rápido, y esconderlo
                    // empuja a aceptar un pedido que no se va a poder entregar.
                    OutlinedButton(
                        onClick = onDenyDelivery,
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp),
                        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    ) {
                        Text("No puedo", style = MaterialTheme.typography.titleMedium)
                    }
                    Button(
                        onClick = onAcceptDelivery,
                        modifier = Modifier
                            .weight(1f)
                            .height(56.dp),
                        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                    ) {
                        Text("Aceptar", style = MaterialTheme.typography.titleMedium)
                    }
                }
                return@Column
            }

            // Un toque: LISTO. Sale del tablero al instante (optimista); si el servidor no se entera, regresa.
            if (order.preparationVersion == 0) PrimaryButton(
                text = TextosDeCocina.LISTO,
                onClick = onListo,
                enabled = !cancelando,
                fullWidth = true,
                modifier = Modifier.testTag("kds-listo-${order.id}"),
            )

            // hz:6ee38407:D2: con tiempos, toda la comanda de un toque (sólo con internet y sin avances por sincronizar). La que la caja dejó sin
            // nada sólo se quita: «Enterado» (hz:0555ee15:D28).
            if (order.preparationVersion == 1 && terminar != BotonTerminar.OCULTO) {
                PrimaryButton(
                    text = if (order.cancelNotice) TextosDeCocina.ENTERADO else TextosDeCocina.TERMINAR_COMANDA,
                    onClick = onTerminar,
                    enabled = terminar == BotonTerminar.HABILITADO,
                    isLoading = terminando,
                    fullWidth = true,
                    modifier = Modifier.testTag("kds-terminar-${order.id}"),
                )
                when (terminar) {
                    BotonTerminar.GRIS_SIN_RED -> if (order.cancelNotice) TextosDeCocina.ENTERADO_SIN_RED else TextosDeCocina.TERMINAR_SIN_RED
                    BotonTerminar.GRIS_PENDIENTE -> TextosDeCocina.TERMINAR_PENDIENTE
                    else -> null
                }?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = AvoqadoTheme.spacing.xs),
                    )
                }
            }

            // Abajo de «Listo» y sin relleno: no se confunde con terminarla. Siempre pregunta antes.
            if (cancelando || sePuedeCancelar(order, avisando)) TextButton(
                onClick = onCancelar,
                enabled = !cancelando,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("kds-cancelar-${order.id}"),
            ) { Text(if (cancelando) TextosDeReparto.CANCELANDO else TextosDeReparto.CANCELAR_PEDIDO) }
        }
    }
}

// MARK: - Order Type Badge

@Composable
private fun OrderTypeBadge(orderType: String) {
    // «Mesa 5 · Para llevar» lleva el mismo color que «Para llevar»: naranja lo que se empaca, azul lo que se lleva a su casa (hz:0dc01bdd:D1).
    val backgroundColor = when (orderType.lowercase().substringAfterLast(" · ")) {
        "para llevar", "recoger", "para recoger" -> Color(0xFFFFF3E0)
        "a domicilio", "delivery", "entrega" -> Color(0xFFE3F2FD)
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val textColor = when (orderType.lowercase().substringAfterLast(" · ")) {
        "para llevar", "recoger", "para recoger" -> Color(0xFFE65100)
        "a domicilio", "delivery", "entrega" -> Color(0xFF1565C0)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(backgroundColor)
            .padding(horizontal = AvoqadoTheme.spacing.sm, vertical = AvoqadoTheme.spacing.xxs),
    ) {
        Text(
            text = orderType,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = textColor,
        )
    }
}

// MARK: - Item Row

@Composable
private fun KDSItemRow(
    item: KDSOrderItem,
    isLargeFont: Boolean,
    retiro: RetiroDeRenglon,
    app: String,
    onNoTengo: (Int?) -> Unit,
) {
    // D15: lo que la caja anuló (o la plataforma retiró) sigue a la vista, tachado, con su etiqueta en rojo sin tachar:
    // la cocina tiene que ver que cambió (como Toast y Loyverse).
    val quitado = item.quitado()
    val tachado = if (quitado != null) TextDecoration.LineThrough else null
    val sePuedePedir = retiro == RetiroDeRenglon.SePuedePedir
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // El que se toca ya mide 48 dp: sin relleno, o «Listo» queda abajo del borde en una tableta de 8".
            .padding(vertical = if (sePuedePedir) 0.dp else AvoqadoTheme.spacing.xxs)
            .testTag(if (quitado != null) "kds-renglon-quitado-${item.id}" else "kds-renglon-${item.id}"),
    ) {
        Row(
            // El renglón entero es el botón (48 dp); los ⋮ dicen que se toca.
            modifier = if (!sePuedePedir) Modifier.fillMaxWidth() else Modifier.fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .clickable(onClickLabel = TextosDeReparto.NO_TENGO, role = Role.Button) { onNoTengo(null) }
                .heightIn(min = 48.dp)
                .testTag("kds-no-tengo-${item.id}"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (quitado != null) {
                Text(
                    text = quitado.etiqueta,
                    style = if (isLargeFont) MaterialTheme.typography.labelLarge
                            else MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(end = AvoqadoTheme.spacing.xs),
                )
            }
            Text(
                text = "${item.quantity}x ${quitado?.nombre ?: item.productName}",
                style = if (isLargeFont) MaterialTheme.typography.bodyLarge
                        else MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (quitado != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                textDecoration = tachado,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (sePuedePedir) Icon(Icons.Default.MoreVert, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        // «No tengo este producto»: cómo va el aviso a la app de reparto.
        when (retiro) {
            RetiroDeRenglon.Avisando -> TextosDeReparto.avisando(app)
            RetiroDeRenglon.Esperando -> TextosDeReparto.esperando(app)
            is RetiroDeRenglon.SinConfirmar -> TextosDeReparto.sinConfirmar(app)
            RetiroDeRenglon.NoAceptado -> TextosDeReparto.noAceptado(app)
            else -> null
        }?.let { texto ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = texto,
                    style = if (isLargeFont) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = if (retiro == RetiroDeRenglon.NoAceptado) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (retiro is RetiroDeRenglon.SinConfirmar) TextButton(
                    onClick = { onNoTengo(retiro.intento) },
                    modifier = Modifier.testTag("kds-reintentar-${item.id}"),
                ) { Text(TextosDeReparto.REINTENTAR) }
            }
        }

        // Modifiers
        if (item.modifiers.isNotEmpty()) {
            juntarExtrasRepetidos(item.modifiers).forEach { mod ->
                // D40: la nota de la parte, en su propia línea DEBAJO de su parte (como la nota del artículo, en ámbar).
                val (parte, nota) = separarNotaDelExtra(mod)
                Text(
                    text = "  - $parte",
                    style = if (isLargeFont) MaterialTheme.typography.bodyMedium
                            else MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textDecoration = tachado,
                )
                if (nota != null) {
                    Text(
                        text = "      Nota: $nota",
                        style = if (isLargeFont) MaterialTheme.typography.bodyMedium
                                else MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFFFA000),
                        textDecoration = tachado,
                    )
                }
            }
        }

        // Notes
        if (!item.notes.isNullOrBlank()) {
            Text(
                text = "  Nota: ${item.notes}",
                style = if (isLargeFont) MaterialTheme.typography.bodyMedium
                        else MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = Color(0xFFFFA000),
                textDecoration = tachado,
            )
        }
    }
}
