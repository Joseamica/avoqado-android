package com.avoqado.pos.customers.presentation

import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import androidx.compose.foundation.background
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.avoqado.pos.articles.data.ResultadoDeCanje
import com.avoqado.pos.articles.data.model.CreditBalanceItem
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.model.textoDelSaldo
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import kotlinx.coroutines.delay

private const val DOBLE_TOQUE_MS = 500L

/** hz:1f4cd856:D2: no se pudo leer ≠ no tiene. Vale para sin red y para un error del SERVIDOR: la carga no los distingue. */
internal const val PAQUETES_SIN_LEER = "No se pudieron cargar sus paquetes. Puede que sí tenga: revisa la conexión y toca «Reintentar»."
/** hz:b81d3c03:D3: el puesto no trae «creditPacks:read» (de fábrica, el anfitrión). No es la red: reintentar no sirve. */
internal const val MEMBRESIAS_SIN_PERMISO = "Tu puesto no tiene permiso para ver las membresías."
internal const val LISTA_SIN_LEER = "No se pudieron cargar los paquetes. Revisa la conexión y toca «Reintentar»."

@Composable
fun CustomerCreditsSection(
    customer: Customer,
    viewModel: CustomerCreditsViewModel = hiltViewModel(),
) {
    val balances by viewModel.balances.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val busyId by viewModel.busyBalanceId.collectAsStateWithLifecycle()
    val falloLaCarga by viewModel.loadError.collectAsStateWithLifecycle()
    var showSell by remember { mutableStateOf(false) }
    // Vender y usar mueven créditos pagados: cada botón sigue su permiso del SERVIDOR (hz:1c2e2347:D2).
    val canSell = viewModel.canSell
    val canRedeem = viewModel.canRedeem
    var showRedeemConfirm by remember { mutableStateOf<CreditBalanceItem?>(null) }

    LaunchedEffect(customer.id) { viewModel.load(customer.id) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = AvoqadoTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Membresías",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (canSell) {
                TextButton(onClick = { showSell = true }) { Text("Vender paquete") }
            }
        }

        when {
            !viewModel.puedeVerSaldo -> Text(
                text = MEMBRESIAS_SIN_PERMISO,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
            )

            isLoading -> Box(
                modifier = Modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.lg),
                contentAlignment = Alignment.Center,
            ) { AvoqadoBrandLoader(size = 48.dp) }

            falloLaCarga -> SinLeer(PAQUETES_SIN_LEER) { viewModel.load(customer.id) }

            balances.isEmpty() -> Text(
                text = "Sin paquetes activos",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm),
            )

            else -> balances.forEach { purchase ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = AvoqadoTheme.spacing.sm),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
                ) {
                    Column(modifier = Modifier.padding(AvoqadoTheme.spacing.md)) {
                        Text(
                            text = purchase.packName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        purchase.itemBalances.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = AvoqadoTheme.spacing.sm),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.productName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = purchase.textoDelSaldo(item),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                RedeemChip(
                                    enabled = canRedeem && item.remainingQuantity > 0 && busyId == null,
                                    busy = busyId == item.id,
                                    onClick = {
                                        viewModel.abrirCanje()
                                        showRedeemConfirm = item
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    showRedeemConfirm?.let { item ->
        ConfirmarCanjeDialog(item, viewModel, customer.id, onDismiss = { showRedeemConfirm = null })
    }

    if (showSell) {
        SellPackDialog(
            customer = customer,
            viewModel = viewModel,
            onDismiss = { showSell = false },
        )
    }
}

/**
 * La confirmación antes de registrar un uso. La usan la ficha del cliente y la tarjeta «Membresías» del carrito (D687); antes de abrirla,
 * `viewModel.abrirCanje()`.
 *
 * hz:16b4e757:D3: se queda abierta hasta saber cómo terminó. Antes se cerraba al tocar, y si la respuesta se perdía nadie se enteraba: el
 * saldo se veía igual y se volvía a canjear.
 */
@Composable
internal fun ConfirmarCanjeDialog(item: CreditBalanceItem, viewModel: CustomerCreditsViewModel, customerId: String, onDismiss: () -> Unit) {
    val enviando by viewModel.busyBalanceId.collectAsStateWithLifecycle()
    val resultado by viewModel.ultimoCanje.collectAsStateWithLifecycle()

    (resultado as? ResultadoDeCanje.Repetido)?.let { ya ->
        // Sale donde estaba «Canjear»: el segundo toque de un doble toque no la contesta. El medio segundo corre desde que SE VE, no desde que
        // llegó la respuesta: una PC lenta tarda más que eso en pintarla.
        var contestable by remember(ya) { mutableStateOf(false) }
        LaunchedEffect(ya) {
            withFrameNanos { }
            delay(DOBLE_TOQUE_MS)
            contestable = true
        }
        val contestar = { hacer: () -> Unit -> if (contestable) hacer() }
        AvoqadoDialog(
            title = "¿Es otro?",
            description = ya.texto,
            onDismiss = { contestar(onDismiss) },
            actionButton = {
                Column {
                    PrimaryButton(
                        text = "Sí, canjear otro",
                        onClick = { contestar { viewModel.siEsOtro(ya, item.id, customerId, onHecho = onDismiss) } },
                        fullWidth = true,
                    )
                    TextButton(onClick = { contestar(onDismiss) }, modifier = Modifier.fillMaxWidth()) { Text("No, ya quedó") }
                }
            },
            content = {},
        )
        return
    }

    AvoqadoDialog(
        title = "Canjear crédito",
        description = when {
            // En la duda pudo ya descontarse, y junto a un «no» se contradice.
            resultado != null && resultado != ResultadoDeCanje.SinRed -> null
            item.unlimited -> "Se registrará 1 uso del Ilimitado de ${item.productName}. Esta acción no se puede deshacer."
            else -> "Se descontará 1 de ${item.productName}. Esta acción no se puede deshacer."
        },
        onDismiss = { if (enviando == null) onDismiss() },
        actionButton = {
            PrimaryButton(
                text = "Canjear",
                isLoading = enviando != null,
                onClick = { viewModel.redeem(item.id, customerId, onHecho = onDismiss) },
            )
        },
        content = {
            val rechazo = (resultado as? ResultadoDeCanje.Error)?.mensaje
            val aviso = when (resultado) {
                ResultadoDeCanje.SinConfirmar -> CANJE_SIN_CONFIRMAR
                ResultadoDeCanje.SinRed -> CANJE_SIN_RED
                else -> rechazo
            }
            if (aviso != null) {
                Text(
                    text = aviso,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (rechazo != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        },
    )
}

@Composable
private fun RedeemChip(enabled: Boolean, busy: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(
                if (enabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceVariant,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.xs),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.height(16.dp).width(16.dp),
                strokeWidth = 2.dp,
            )
        } else {
            Text(
                text = "Canjear",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        }
    }
}

@Composable
private fun SinLeer(texto: String, onReintentar: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = texto,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onReintentar) { Text("Reintentar") }
    }
}

@Composable
private fun SellPackDialog(
    customer: Customer,
    viewModel: CustomerCreditsViewModel,
    onDismiss: () -> Unit,
) {
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    val lista by viewModel.lista.collectAsStateWithLifecycle()
    val sellingId by viewModel.sellingPackId.collectAsStateWithLifecycle()
    val avisoDeVenta by viewModel.avisoDeVenta.collectAsStateWithLifecycle()
    // hz:e681e423:D2: el que ya compró su máximo sale en gris, antes de que la cajera cobre.
    val enSuMaximo by viewModel.paquetesEnSuMaximo.collectAsStateWithLifecycle()
    val cargando by viewModel.isLoading.collectAsStateWithLifecycle()
    val falloLaCarga by viewModel.loadError.collectAsStateWithLifecycle()
    var pendingPack by remember { mutableStateOf<CreditPack?>(null) }

    LaunchedEffect(Unit) { viewModel.abrirVenta(customer.id) }
    // Una venta ya quedó guardada o rechazada en esta ventana: volver a tocar vendería OTRA (con otra llave). Para otra venta, se
    // cierra y se vuelve a abrir.
    val puedeVender = sellingId == null && avisoDeVenta == null

    BarreraDeAtajos()   // POS de Windows: con el diálogo encima, F12/F3 esperan
    AvoqadoAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Vender a ${customer.fullName}") },
        text = {
            Column {
                avisoDeVenta?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
                    )
                }
                if (packs.isEmpty() && lista == CustomerCreditsViewModel.Lista.FALLO) {
                    SinLeer(LISTA_SIN_LEER) { viewModel.abrirVenta(customer.id) }
                } else if (packs.isEmpty()) {
                    Text(
                        text = when (lista) {
                            CustomerCreditsViewModel.Lista.CARGANDO -> "Cargando paquetes…"
                            CustomerCreditsViewModel.Lista.SIN_PERMISO -> "Tu puesto no tiene permiso para ver los paquetes."
                            else -> "No hay paquetes disponibles"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    packs.forEach { pack ->
                        val motivo = motivoEnLaFicha(pack, customer.id, enSuMaximo, falloLaCarga = falloLaCarga && !cargando)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = puedeVender && motivo == null) { pendingPack = pack }
                                .padding(vertical = AvoqadoTheme.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = pack.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = if (motivo == null) MaterialTheme.colorScheme.onSurface
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = motivo ?: "${pack.creditsLabel} · ${pack.displayPrice}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (sellingId == pack.id) {
                                CircularProgressIndicator(
                                    modifier = Modifier.height(18.dp).width(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text(
                                    text = pack.displayPrice,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (motivo == null) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
    )

    // Confirm before granting — a stray tap would otherwise sell a paid pack.
    // D35 (hz:be99f328:D35): este botón NO cobra, sólo registra la venta y entrega el paquete; la cajera cobra aparte. Antes decía
    // «Cobrar $X y vender», que contradecía el aviso. Los dos textos dicen ahora lo mismo.
    pendingPack?.let { pack ->
        BarreraDeAtajos()
        // Codex r6/r7: lo que llega con la confirmación ya abierta (su máximo, o que no se pudo revisar) se avisa ahí mismo.
        ConfirmarVentaDePaqueteDialog(
            pack = pack,
            customerName = customer.fullName,
            motivo = motivoDeLaConfirmacion(pack, packs, customer.id, enSuMaximo, falloLaCarga = falloLaCarga && !cargando),
            onDismiss = { pendingPack = null },
            onConfirm = {
                pendingPack = null
                viewModel.sell(pack, customer.id, customer.fullName, onDone = onDismiss)
            },
        )
    }
}

/**
 * La confirmación antes de vender. Con [motivo] avisa que no lo cobre, pero «Ya cobré» NO se apaga: la cajera pudo cobrar ya, y al
 * confirmarlo la venta queda guardada (y, si el servidor la rechaza, en «Operaciones por revisar»). Apagarlo dejaba efectivo sin
 * registro (Codex r7 #2).
 */
@Composable
internal fun ConfirmarVentaDePaqueteDialog(
    pack: CreditPack,
    customerName: String,
    motivo: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AvoqadoAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Vender paquete") },
        text = {
            val queSeLleva =
                if (pack.isUnlimited) "Se otorgará un paquete Ilimitado a $customerName."
                else "Se otorgarán ${pack.creditCount} créditos a $customerName."
            Text(
                if (motivo != null) "$motivo\nNo lo cobres. Si ya lo cobraste, confírmalo y quedará registrado."
                else "$queSeLleva Este botón no cobra: cobra primero los ${pack.displayPrice} (efectivo, terminal u otro " +
                    "método) y luego confirma.",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Ya cobré ${pack.displayPrice}: vender") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}
