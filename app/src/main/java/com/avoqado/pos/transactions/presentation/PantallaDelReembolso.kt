package com.avoqado.pos.transactions.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.yaSePudoLeer
import com.avoqado.pos.designsystem.components.yaVolvieronLasVentanas
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import kotlinx.coroutines.flow.MutableStateFlow

/** Lo que dice [PantallaDelReembolso]. */
sealed interface EstadoDelReembolso {
    data class EnCamino(val texto: String) : EstadoDelReembolso
    data class Termino(val titulo: String, val detalle: String?, val hecho: Boolean) : EstadoDelReembolso
}

/**
 * hz:801a9cf9:D2: el reembolso que se está mandando, o cómo quedó el que acaba de contestar. Vive fuera de la venta y de la hoja: girar la
 * tableta o achicar la ventana las rehace debajo sin quitarlo.
 */
object ReembolsoEnPantalla {
    val estado = MutableStateFlow<EstadoDelReembolso?>(null)

    /** Cubre la app mientras corre [enviar], y al terminar deja lo que diga [comoQuedo]; con `null` se quita, porque lo dice quien lo pidió. */
    suspend fun <T> mientras(texto: String, comoQuedo: (T) -> EstadoDelReembolso.Termino? = { null }, enviar: suspend () -> T): T {
        estado.value = EstadoDelReembolso.EnCamino(texto)
        var termino: EstadoDelReembolso.Termino? = null
        try {
            return enviar().also { termino = comoQuedo(it) }
        } finally {
            estado.value = termino
        }
    }
}

/**
 * Como en Square, una sola pantalla lleva el reembolso de principio a fin: «Reembolsando…», sin salida, y ahí mismo cómo quedó, hasta que la
 * cajera toca «Listo». Quien se iba a otra venta a medio envío nunca se enteraba. Va UNA vez, en la raíz y antes del teclado del gerente,
 * que sale encima. Siempre termina: el envío tiene un tope (`RefundRepository.topeDelEnvioMs`).
 */
@Composable
fun PantallaDelReembolso() {
    val actual by ReembolsoEnPantalla.estado.collectAsState()
    if (!yaVolvieronLasVentanas()) return
    val estado = actual ?: return
    val cerrar: () -> Unit = { ReembolsoEnPantalla.estado.compareAndSet(estado, null) }
    AvoqadoFullScreenModal(title = "Reembolso", onDismiss = cerrar, enviando = estado is EstadoDelReembolso.EnCamino) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AvoqadoTheme.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (estado) {
                is EstadoDelReembolso.EnCamino -> {
                    AvoqadoBrandLoader()
                    Text(estado.texto, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    Text(TextosCambio.NO_CIERRES_LA_APP, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                is EstadoDelReembolso.Termino -> {
                    Icon(if (estado.hecho) Icons.Filled.CheckCircle else Icons.Filled.Warning, contentDescription = null,
                        tint = if (estado.hecho) Success else MaterialTheme.colorScheme.error, modifier = Modifier.size(72.dp))
                    Text(estado.titulo, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    estado.detalle?.let { Text(it, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center) }
                    // Medio segundo apagado: el toque impaciente de la espera no lo contesta sin leer.
                    PrimaryButton(text = if (estado.hecho) TextosCambio.LISTO else TextosCambio.ENTENDIDO, onClick = cerrar,
                        enabled = yaSePudoLeer(estado), modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth())
                }
            }
        }
    }
}
