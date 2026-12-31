package com.avoqado.pos.reports.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.hora12
import com.avoqado.pos.designsystem.components.AvisoDeLecturaFallida
import com.avoqado.pos.designsystem.components.AvoqadoLoadingState
import com.avoqado.pos.designsystem.components.TextosDeLecturaFallida
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reports.data.model.VentasDeHoy
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** «Informes» de quien sólo puede ver las ventas de hoy (hz:e255fb63:D1, fase 6): sin periodos, gráficas ni productos. */
@Composable
fun VentasDeHoyScreen(onDismiss: () -> Unit, viewModel: VentasDeHoyViewModel = hiltViewModel()) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, owner) { viewModel.leerMientrasSeVe(owner) }
    val vista by viewModel.vista.collectAsState()
    Column(modifier = Modifier.fillMaxSize()) {
        ReportsTopBar(onDismiss = onDismiss, titulo = "Ventas de hoy")
        CuerpoDeVentasDeHoy(vista, viewModel::actualizar)
    }
}

@Composable
internal fun CuerpoDeVentasDeHoy(vista: VentasDeHoyViewModel.Vista, onActualizar: () -> Unit) {
    val spacing = AvoqadoTheme.spacing
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val ventas = vista.ventas
        when {
            ventas != null -> Cifras(ventas, vista, onActualizar)
            vista.sinPermiso -> AvisoDeLecturaFallida(
                fallo = FalloDeLectura.SERVIDOR,
                textos = TextosDeLecturaFallida("Ya no tienes permiso para ver las ventas de hoy", "Pídeselo a tu gerente."),
                onReintentar = onActualizar,
                cargando = vista.leyendo,
                modifier = Modifier.fillMaxWidth(),
            )
            vista.fallo != null -> AvisoDeLecturaFallida(
                fallo = vista.fallo,
                textos = textosDeVentasDeHoySinCargar(vista.fallo),
                onReintentar = onActualizar,
                cargando = vista.leyendo,
                modifier = Modifier.fillMaxWidth(),
            )
            else -> AvoqadoLoadingState(message = "Cargando las ventas de hoy…", modifier = Modifier.padding(spacing.xxxl))
        }
    }
}

@Composable
private fun Cifras(ventas: VentasDeHoy, vista: VentasDeHoyViewModel.Vista, onActualizar: () -> Unit) {
    val spacing = AvoqadoTheme.spacing
    val gris = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(spacing.lg), verticalArrangement = Arrangement.spacedBy(spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${diaCorto(ventas.dia)} · leído a las ${VenueTimeZone.at(vista.leidoA).hora12()}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = gris,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onActualizar, enabled = !vista.leyendo) { Text(if (vista.leyendo) "Actualizando…" else "Actualizar") }
            }
            vista.fallo?.let {
                val porQue = if (it == FalloDeLectura.SIN_RED) "Sin conexión" else "No se pudo actualizar"
                Text("$porQue: esto es lo último que se leyó.", style = MaterialTheme.typography.bodyMedium, color = gris)
            }
            if (ventas.legacyUnavailable) {
                Text("Faltan los cobros del QR anterior: el total puede estar incompleto.", style = MaterialTheme.typography.bodyMedium, color = gris)
            }
            Column {
                Text("Cobrado", style = MaterialTheme.typography.bodyMedium, color = gris)
                Text(formatMoney(ventas.cobrado), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                Text("Con propinas y ya sin reembolsos.", style = MaterialTheme.typography.bodySmall, color = gris)
            }
            HorizontalDivider()
            Renglon("Cobros", ventas.cobros.toString())
            Renglon("Reembolsos", formatMoney(ventas.devoluciones))
            HorizontalDivider()
            ventas.formasDePago.forEach { Renglon(it.nombre, formatMoney(it.importe)) }
        }
    }
}

@Composable
private fun Renglon(nombre: String, valor: String) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(nombre, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(valor, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
    }
}

/** «mié 30 dic». Sin el punto de la abreviatura, que cambia entre el JDK y el Android del aparato. */
internal fun diaCorto(dia: String): String =
    LocalDate.parse(dia).format(DateTimeFormatter.ofPattern("EEE d MMM", VenueDateTimeFormatter.SPANISH_MX)).replace(".", "")

/** Sin red es normal y se dice; nunca «$0». */
internal fun textosDeVentasDeHoySinCargar(fallo: FalloDeLectura): TextosDeLecturaFallida = when (fallo) {
    FalloDeLectura.SIN_RED -> TextosDeLecturaFallida("Sin conexión", "Las ventas de hoy se ven al recuperar el internet.")
    FalloDeLectura.SERVIDOR -> TextosDeLecturaFallida("No se pudieron leer las ventas de hoy", "Vuelve a intentarlo en un momento.")
}
