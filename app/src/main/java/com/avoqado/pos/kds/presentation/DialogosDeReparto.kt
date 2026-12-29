package com.avoqado.pos.kds.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kds.domain.EstadoRepartidor
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.TextosDeCocina
import com.avoqado.pos.kds.domain.TextosDeReparto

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
        description = TextosDeReparto.listaSinConfirmarDetalle(app, enDuda),
        actionButton = { CancelarO(TextosDeReparto.LISTA_DE_TODAS_FORMAS, "kds-lista-sin-confirmar", onDismiss, onConfirmar) },
        content = {},
    )
}

@Composable
private fun CancelarO(texto: String, etiqueta: String, onDismiss: () -> Unit, onConfirmar: () -> Unit, habilitado: Boolean = true, destructivo: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = AvoqadoTheme.dimensions.buttonLarge)) {
            Text(TextosDeCocina.CANCELAR)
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
