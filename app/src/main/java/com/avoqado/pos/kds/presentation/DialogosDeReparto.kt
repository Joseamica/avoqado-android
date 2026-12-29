package com.avoqado.pos.kds.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kds.domain.EstadoRepartidor
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.TextosDeCocina
import com.avoqado.pos.kds.domain.TextosDeReparto
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea

/** «Repartidor»: quién recoge el pedido, o por qué todavía no se sabe. El teléfono se lee: la tablet de la cocina no llama. */
@Composable
fun DialogoRepartidor(comanda: KDSOrder, estado: EstadoRepartidor, onPreguntar: () -> Unit, onDismiss: () -> Unit) {
    val app = TextosDeReparto.app(comanda)
    AvoqadoDialog(
        title = TextosDeReparto.repartidorDe(comanda),
        onDismiss = onDismiss,
        actionButton = if (estado == EstadoRepartidor.NoDisponible) null else ({
            PrimaryButton(
                text = TextosDeReparto.PREGUNTAR_OTRA_VEZ,
                onClick = onPreguntar,
                isLoading = estado == EstadoRepartidor.Preguntando,
                fullWidth = true,
                modifier = Modifier.testTag("kds-repartidor-preguntar"),
            )
        }),
    ) {
        when (estado) {
            is EstadoRepartidor.Asignado -> with(estado.repartidor) {
                Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                    Dato("Nombre", nombre)
                    Dato("Vehículo", vehiculo)
                    Dato("Placas", placas)
                    Dato("Teléfono", telefono, MaterialTheme.typography.headlineSmall)
                    Dato("PIN para llamarle", pin, MaterialTheme.typography.headlineSmall)
                }
            }
            else -> Text(
                text = when (estado) {
                    EstadoRepartidor.Preguntando -> TextosDeReparto.preguntando(app)
                    EstadoRepartidor.SinAsignar -> TextosDeReparto.sinAsignar(app)
                    EstadoRepartidor.NoDisponible -> TextosDeReparto.REPARTIDOR_NO_DISPONIBLE
                    EstadoRepartidor.SinConexion -> TextosDeReparto.REPARTIDOR_SIN_CONEXION
                    is EstadoRepartidor.Rechazado -> estado.mensaje
                    else -> TextosDeReparto.REPARTIDOR_SIN_RESPUESTA
                },
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun Dato(etiqueta: String, valor: String?, estilo: TextStyle = MaterialTheme.typography.titleMedium) {
    if (valor == null) return
    Column {
        Text(etiqueta, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(valor, style = estilo, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** «Listo» con un producto que la app de reparto no ha confirmado si quitó: al salir la comanda ya no se puede reintentar. */
@Composable
fun DialogoListaSinConfirmar(comanda: KDSOrder, enDuda: List<KDSOrderItem>, onConfirmar: () -> Unit, onDismiss: () -> Unit) {
    val app = TextosDeReparto.app(comanda)
    AvoqadoDialog(
        title = TextosDeReparto.listaSinConfirmar(app),
        onDismiss = onDismiss,
        description = TextosDeReparto.listaSinConfirmarDetalle(enDuda),
        actionButton = { CancelarO(TextosDeReparto.LISTA_DE_TODAS_FORMAS, "kds-lista-sin-confirmar", onDismiss, onConfirmar) },
        content = {},
    )
}

@Composable
private fun CancelarO(
    texto: String, etiqueta: String, onDismiss: () -> Unit, onConfirmar: () -> Unit, habilitado: Boolean = true, destructivo: Boolean = false,
    regresar: String = TextosDeCocina.CANCELAR,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = AvoqadoTheme.dimensions.buttonLarge)) {
            Text(regresar)
        }
        PrimaryButton(text = texto, onClick = onConfirmar, enabled = habilitado, destructive = destructivo,
            modifier = Modifier.weight(1f).testTag(etiqueta))
    }
}

/** Confirmar «No tengo este producto», o su reintento. Sin conexión no se puede, y dice por qué. */
@Composable
fun DialogoNoTengo(comanda: KDSOrder, item: KDSOrderItem, esReintento: Boolean, sinConexion: Boolean, onConfirmar: () -> Unit, onDismiss: () -> Unit) {
    val app = TextosDeReparto.app(comanda)
    AvoqadoDialog(
        title = if (esReintento) TextosDeReparto.sinConfirmar(app) else TextosDeReparto.NO_TENGO,
        onDismiss = onDismiss,
        description = TextosDeReparto.renglon(item) + "\n\n" +
            (if (esReintento) TextosDeReparto.reintentarDetalle(app) else TextosDeReparto.quitarDetalle(item, app)),
        actionButton = {
            CancelarO(if (esReintento) TextosDeReparto.REINTENTAR else TextosDeReparto.QUITAR, "kds-no-tengo-confirmar", onDismiss, onConfirmar,
                habilitado = !sinConexion, destructivo = !esReintento)
        },
    ) {
        if (sinConexion) Text(
            text = TextosDeReparto.sinConexion(app),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Los motivos del rechazo de un pedido en línea, con los códigos que el SERVIDOR espera para reparto. */
private val MOTIVOS = listOf(
    TextosPedidosEnLinea.MOTIVO_SIN_INGREDIENTES to "OUT_OF_ITEMS",
    TextosPedidosEnLinea.MOTIVO_CERRADO to "STORE_CLOSED",
    TextosPedidosEnLinea.MOTIVO_MUY_OCUPADOS to "TOO_BUSY",
    TextosPedidosEnLinea.MOTIVO_OTRO to "OTHER",
)

/** «Cancelar pedido» de uno ya aceptado: pide el motivo (Uber lo exige) y confirma. «Volver», no «Cancelar»: serían dos «Cancelar». */
@Composable
fun DialogoCancelarPedido(comanda: KDSOrder, sinConexion: Boolean, onConfirmar: (String) -> Unit, onDismiss: () -> Unit) {
    val app = TextosDeReparto.app(comanda)
    var motivo by remember { mutableStateOf<String?>(null) }
    AvoqadoDialog(
        title = TextosDeReparto.cancelarTitulo(comanda),
        onDismiss = onDismiss,
        description = TextosDeReparto.cancelarDetalle(app),
        actionButton = {
            CancelarO(TextosDeReparto.CANCELAR_PEDIDO, "kds-cancelar-confirmar", onDismiss, { motivo?.let(onConfirmar) },
                habilitado = motivo != null && !sinConexion, destructivo = true, regresar = TextosDeReparto.VOLVER)
        },
    ) {
        Column {
            Text("Motivo", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            MOTIVOS.forEach { (texto, codigo) ->
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected = motivo == codigo, role = Role.RadioButton) { motivo = codigo }
                        .testTag("kds-motivo-$codigo"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    RadioButton(selected = motivo == codigo, onClick = null)
                    Text(texto, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                }
            }
            if (sinConexion) Text(
                text = TextosDeReparto.sinConexion(app),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
