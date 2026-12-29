// Venta por peso (báscula) — panel de captura, hermano de [ProductDetailPanel] (mismo overlay +
// panel derecho de 400dp en tablet, full-screen en teléfono). Mientras el perfil físico de la
// terminal no esté certificado, el operador captura el peso a mano; el total en vivo =
// round(weightKg × precio/kg), la misma aritmética half-up que aplica el server.
//
// Un producto por peso NUNCA abre modificadores (el peso manda en el MVP): el tap del producto
// enruta aquí directo desde CheckoutScreen.handleProductTap.
package com.avoqado.pos.pos.presentation.product

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.key.Key
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoPillTextField
import com.avoqado.pos.designsystem.components.HojaConAtajo
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.panelEncima
import com.avoqado.pos.designsystem.components.sinElegirseConTab
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.MAX_WEIGHT_KG
import com.avoqado.pos.pos.data.model.MIN_WEIGHT_KG
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.availableWeightLabel
import com.avoqado.pos.pos.data.model.formatWeightKg
import com.avoqado.pos.pos.data.model.parseWeightKg
import com.avoqado.pos.pos.presentation.cart.LineaDelAutomatico
import com.avoqado.pos.pos.presentation.cart.precioSobreSuRebaja
import com.avoqado.pos.scale.ScaleConnectionState
import com.avoqado.pos.scale.lecturaAlAbrir
import com.avoqado.pos.scale.pesoEstableVigente
import com.avoqado.pos.scale.vigentePara
import java.util.Locale

private fun money(cents: Int): String = formatMoneyFromCents(cents)

@Composable
fun WeightCapturePanel(
    product: Product,
    isTablet: Boolean,
    /** En qué orden se pinta contra los demás paneles de su pantalla ([panelEncima]). */
    lugar: Int = 1,
    scaleState: ScaleConnectionState = ScaleConnectionState.NotConfigured,
    /** D7: «Ya entró … por su etiqueta» (la etiqueta del mismo producto ya está en el carrito; la captura sigue abierta). */
    avisoDeEtiqueta: String? = null,
    /** hz:a9657299:D1: false mientras la ventana se acaba de abrir en el lugar de otra: «Agregar» y F12 esperan. */
    atiende: Boolean = true,
    onRetryScale: () -> Unit = {},
    onAdd: (weightKg: Double) -> Unit,
    onDismiss: () -> Unit,
    /** hz:3d4be3d8:D3: el descuento automático de cuando se abrió: con él se leen el importe y el botón, y quien abre el panel agrega con éste. */
    automatico: AutomaticoDelRenglon? = null,
) {
    BackHandler(onBack = onDismiss)   // como su ✕: en Cobrar «Atrás» mandaba el POS al fondo (hz:94a235df:D2)
    if (isTablet) {
        // Side panel overlay from the right (mismo blueprint que ProductDetailPanel/CartItemDetailPanel).
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima(lugar)
                .background(Color.Black.copy(alpha = 0.3f))
                .sinElegirseConTab()
                .clickable(onClick = onDismiss),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(400.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surface)
                    .sinElegirseConTab()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = {},
                    ),
            ) {
                WeightCaptureContent(
                    product = product,
                    scaleState = scaleState,
                    avisoDeEtiqueta = avisoDeEtiqueta,
                    atiende = atiende,
                    onRetryScale = onRetryScale,
                    onAdd = onAdd,
                    onDismiss = onDismiss,
                    automatico = automatico,
                )
            }
        }
    } else {
        // Phone: full-screen overlay.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .panelEncima(lugar)
                .background(MaterialTheme.colorScheme.surface)
                .sinElegirseConTab()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                ),
        ) {
            WeightCaptureContent(
                product = product,
                scaleState = scaleState,
                avisoDeEtiqueta = avisoDeEtiqueta,
                atiende = atiende,
                onRetryScale = onRetryScale,
                onAdd = onAdd,
                onDismiss = onDismiss,
                automatico = automatico,
            )
        }
    }
}

@Composable
private fun WeightCaptureContent(
    product: Product,
    scaleState: ScaleConnectionState,
    avisoDeEtiqueta: String?,
    atiende: Boolean,
    onRetryScale: () -> Unit,
    onAdd: (weightKg: Double) -> Unit,
    onDismiss: () -> Unit,
    automatico: AutomaticoDelRenglon?,
) {
    var weightText by remember(product.id) { mutableStateOf("") }
    val scaleConfigured = scaleState !is ScaleConnectionState.NotConfigured
    var manualMode by remember(product.id, scaleConfigured) {
        mutableStateOf(!scaleConfigured)
    }

    // D15: sólo un peso de hace ≤ 2 s y llegado después de abrir ESTE producto. Se lee en la misma composición (no por un
    // efecto que copie el texto un cuadro después): cuando caduca, «Agregar» y F12 se apagan en ese mismo cuadro.
    val alAbrir = scaleState.lecturaAlAbrir(product.id)
    val bascula = scaleState.vigentePara(alAbrir)
    val pesoTexto = if (manualMode) weightText else (bascula as? ScaleConnectionState.Stable)?.reading?.netKg.orEmpty()

    val weightKg = parseWeightKg(pesoTexto)
    // El importe que se lee es el del renglón que va a entrar, con la misma cuenta del carrito (hz:3d4be3d8:D3).
    val asiEntra = weightKg?.let {
        CartItem(type = CartItemType.ProductItem(product.id), name = product.name, unitPrice = product.priceInCents, weightKg = it, automatico = automatico)
    }
    val totalCents = asiEntra?.totalPrice
    val showError = pesoTexto.isNotBlank() && weightKg == null

    // Un solo «Agregar» por hoja: dos F12 (o dos clics) antes de que la hoja se cierre no agregan dos líneas.
    var agregado by remember(product.id) { mutableStateOf(false) }
    fun submit() {
        if (agregado || !atiende) return
        // Se vuelve a preguntar AL TOCAR (Codex r1): F12 justo cuando el peso caduca, antes del siguiente cuadro, no agrega.
        val texto = if (manualMode) weightText else scaleState.pesoEstableVigente(alAbrir)?.netKg.orEmpty()
        val kg = parseWeightKg(texto) ?: return
        agregado = true
        onAdd(kg)
        onDismiss()
    }

    // POS de Windows (founder, 4-nov): F12 = «Agregar», sólo con un peso válido. La hoja es barrera: mientras está
    // abierta F12 no cobra el carrito de abajo, y con el botón apagado no hace nada.
    HojaConAtajo(Key.F12, activo = weightKg != null && atiende) { submit() }

    Column(modifier = Modifier.fillMaxSize()) {
        // Header: precio por kg + nombre + cerrar (espejo del header de ProductDetailPanel).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.xl),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${money(product.priceInCents)}/kg",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = product.name,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.Top)
                    .size(36.dp)
                    .clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Cerrar",
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        HorizontalDivider()

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(AvoqadoTheme.spacing.xl),
        ) {
            Text(
                text = "Peso",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))

            if (scaleConfigured && !manualMode) {
                ScaleStatusCard(
                    state = bascula,
                    onRetry = onRetryScale,
                )
                TextButton(
                    onClick = {
                        manualMode = true
                        weightText = ""
                    },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Capturar manualmente")
                }
            } else {
                AvoqadoPillTextField(
                    value = weightText,
                    onValueChange = { weightText = it },
                    placeholder = "Peso (kg)",
                    keyboardType = KeyboardType.Decimal,
                    modifier = Modifier.testTag("weight-input"),
                )

                Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
                Text(
                    text = "Captura el peso en kilogramos (ej. 0.435). También acepta coma decimal.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Cuánto queda, antes de pesar. Sin esto el mostrador emite el
                // vale a ciegas y se entera de que no alcanzaba al ir por el
                // producto.
                product.availableWeightLabel?.let { available ->
                    Text(
                        text = available,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (scaleConfigured) {
                    TextButton(
                        onClick = {
                            manualMode = false
                            weightText = ""
                        },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text("Usar báscula")
                    }
                }
            }

            Spacer(Modifier.height(AvoqadoTheme.spacing.md))

            // Preview en vivo del total mientras se escribe — o el error de rango/formato.
            when {
                showError -> Text(
                    text = "Peso inválido — captura entre ${formatWeightKg(MIN_WEIGHT_KG)} y ${formatWeightKg(MAX_WEIGHT_KG)} kg",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                weightKg != null && asiEntra != null -> Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${formatWeightKg(weightKg)} kg × ${money(product.priceInCents)}/kg",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = money(asiEntra.precioSobreSuRebaja),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            asiEntra?.let { LineaDelAutomatico(it) }

            // Aviso de stock (no bloquea): desde 2026-08-12 el cobro NUNCA se
            // rechaza por inventario — la venta procede y el stock queda en
            // negativo como señal de descuadre.
            if (product.isOutOfStock) {
                Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = "⚠ Sin existencias — quedará en negativo, revisa tu inventario",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        avisoDeEtiqueta?.let { aviso ->
            Text(
                text = aviso,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.xl, vertical = AvoqadoTheme.spacing.sm),
            )
        }
        HorizontalDivider()
        PrimaryButton(
            text = if (totalCents != null) "Agregar • ${money(totalCents)}" else "Agregar",
            onClick = { submit() },
            enabled = weightKg != null && atiende,
            fullWidth = true,
            tecla = "F12",
            modifier = Modifier.padding(AvoqadoTheme.spacing.xl),
        )
    }
}

@Composable
private fun ScaleStatusCard(
    state: ScaleConnectionState,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(AvoqadoTheme.spacing.lg)
            .testTag("scale-status"),
    ) {
        when (state) {
            ScaleConnectionState.NotConfigured -> Unit
            is ScaleConnectionState.Connecting -> {
                Text(
                    text = "Conectando con ${state.profileName}…",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Revisa que el cable esté conectado.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is ScaleConnectionState.Ready -> {
                Text(
                    text = "${state.profileName} conectada",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Coloca el producto sobre la báscula.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is ScaleConnectionState.Unstable -> {
                Text(
                    text = "${state.reading.netKg} kg",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Peso inestable · espera para agregar",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is ScaleConnectionState.Stable -> {
                Text(
                    text = "${state.reading.netKg} kg",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "Lectura estable · ${state.profileName}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is ScaleConnectionState.Problem -> {
                Text(
                    text = "Báscula no disponible",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = state.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Reintentar")
                }
            }
        }
    }
}
