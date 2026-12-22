package com.avoqado.pos.pos.presentation.cart

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.avoqado.pos.articles.data.model.CreditBalanceItem
import com.avoqado.pos.articles.data.model.textoDelSaldo
import com.avoqado.pos.customers.presentation.ConfirmarCanjeDialog
import com.avoqado.pos.customers.presentation.CustomerCreditsViewModel
import com.avoqado.pos.customers.presentation.MEMBRESIAS_SIN_PERMISO
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

/**
 * "Membresías" card in the cart panel: when the attached customer has prepaid credits,
 * lets staff redeem one right at checkout (the "use a class/session" moment). Renders
 * nothing when the customer has no credits. Mirrors iOS CartCustomerCreditsCard.
 */
@Composable
fun CartCreditsCard(
    customerId: String,
    // 🔴 Un ViewModel POR cliente: con uno compartido, al cambiar o quitar y elegir a otro, la tarjeta enseñaba (y
    // dejaba canjear) los créditos del anterior mientras cargaban los del nuevo, y una respuesta tardía del anterior
    // los volvía a escribir (Codex, cliente en cobrar r3 #2).
    viewModel: CustomerCreditsViewModel = hiltViewModel(key = "creditos-del-carrito-$customerId"),
) {
    val balances by viewModel.balances.collectAsStateWithLifecycle()
    val busyId by viewModel.busyBalanceId.collectAsStateWithLifecycle()
    val loadError by viewModel.loadError.collectAsStateWithLifecycle()
    var porCanjear by remember(customerId) { mutableStateOf<CreditBalanceItem?>(null) }

    // Corre sola al adjuntar un cliente: el cajero pidió adjuntarlo, no ver sus
    // créditos. Si el server dice que no, se cuenta abajo, en esta tarjeta.
    LaunchedEffect(customerId) { viewModel.load(customerId, background = true) }

    // hz:73e6a32c:D687: la misma confirmación de la ficha. Con un Ilimitado el saldo no cambia al canjear, y un toque suelto
    // registraba usos sin que nadie lo notara. Atada al cliente: si lo cambian, la confirmación del anterior se cierra.
    // hz:16b4e757:D3: va ANTES de los `return`: la lista puede quedar vacía al releer (último crédito, sin red) y la duda se iba con ella.
    porCanjear?.let { item ->
        ConfirmarCanjeDialog(item = item, viewModel = viewModel, customerId = customerId, onDismiss = { porCanjear = null })
    }

    val items = balances.flatMap { compra -> compra.itemBalances.map { compra to it } }
    if (!viewModel.puedeVerSaldo) {
        // hz:b81d3c03:D3: el puesto no puede verlas. Esconder la tarjeta diría que no tiene, y podría cobrarle otra vez.
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Text(
                text = MEMBRESIAS_SIN_PERMISO,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(AvoqadoTheme.spacing.md),
            )
        }
        return
    }
    if (items.isEmpty() && loadError) {
        // Fetch failed: without this the card vanished, making "network error"
        // identical to "customer has no credits".
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm)
                .clickable { viewModel.load(customerId) },
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            Text(
                text = "No se pudieron cargar los créditos del cliente. Toca para reintentar.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(AvoqadoTheme.spacing.md),
            )
        }
        return
    }
    if (items.isEmpty()) return

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(AvoqadoTheme.spacing.md)) {
            Text(
                text = "Membresías",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            items.forEach { (compra, item) ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = AvoqadoTheme.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = item.productName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = compra.textoDelSaldo(item, conTotal = false),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // «Canjear» sigue `creditPacks:redeem`, como «Usar» de la ficha (hz:1c2e2347:D2, Codex r1 #1).
                    val enabled = viewModel.canRedeem && item.remainingQuantity > 0 && busyId == null
                    androidx.compose.foundation.layout.Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (enabled) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceVariant,
                            )
                            .clickable(enabled = enabled) {
                                viewModel.abrirCanje(item.id)
                                porCanjear = item
                            }
                            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.xs),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (busyId == item.id) {
                            CircularProgressIndicator(modifier = Modifier.height(16.dp).width(16.dp), strokeWidth = 2.dp)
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
            }
        }
    }
}
