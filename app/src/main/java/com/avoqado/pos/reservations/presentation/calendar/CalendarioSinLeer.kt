package com.avoqado.pos.reservations.presentation.calendar

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.designsystem.components.AvisoDeLecturaFallida
import com.avoqado.pos.designsystem.components.TextosDeLecturaFallida
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** hz:d4b40380:D7: va en lugar de la cuadrícula cuando no se sabe qué hay en esos días. El botón es la misma recarga de «Actualizar». */
@Composable
internal fun CalendarioSinLeer(fallo: FalloDelCalendario, cargando: Boolean, onReintentar: () -> Unit) {
    val falta = fallo == FalloDelCalendario.SIN_PERMISO || fallo == FalloDelCalendario.SIN_PERMISO_CON_PIN
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
        AvisoDeLecturaFallida(
            fallo = if (fallo == FalloDelCalendario.SIN_RED) FalloDeLectura.SIN_RED else FalloDeLectura.SERVIDOR,
            textos = textosDelCalendarioSinLeer(fallo),
            onReintentar = onReintentar,
            icono = if (falta) Icons.Outlined.Lock else null,
            boton = if (fallo == FalloDelCalendario.SIN_PERMISO_CON_PIN) "Pedir PIN de gerente" else "Reintentar",
            cargando = cargando,
        )
    }
}

/** Nunca dice que no hay citas: no se sabe. PURA. */
internal fun textosDelCalendarioSinLeer(fallo: FalloDelCalendario): TextosDeLecturaFallida = when (fallo) {
    FalloDelCalendario.SIN_PERMISO ->
        TextosDeLecturaFallida("No tienes permiso para ver el calendario", "Pídeselo a tu gerente.")
    FalloDelCalendario.SIN_PERMISO_CON_PIN ->
        TextosDeLecturaFallida("No tienes permiso para ver el calendario", "Pide a un gerente su PIN para verlo.")
    FalloDelCalendario.SIN_RED ->
        TextosDeLecturaFallida("Sin conexión", "No se pudo cargar el calendario. Toca «Reintentar» cuando vuelva la conexión.")
    FalloDelCalendario.SERVIDOR ->
        TextosDeLecturaFallida("No se pudo cargar el calendario", "Toca «Reintentar» en un momento.")
}

/** hz:d4b40380:D10: [hora] en la zona del negocio, como [hoy]. PURA. */
internal fun textoSinActualizar(hora: ZonedDateTime, hoy: LocalDate): String {
    val formato = if (hora.toLocalDate() == hoy) "'las' HH:mm" else "'el' d 'de' MMM, HH:mm"
    return "Sin actualizar desde ${hora.format(DateTimeFormatter.ofPattern(formato, Locale("es")))}"
}

/** Las citas sí se ven, pero les falta algo (sus clases, o ponerse al día): una línea arriba, sin taparlas. */
@Composable
internal fun AvisoSobreElCalendario(texto: String, boton: String, cargando: Boolean, onReintentar: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = texto,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onReintentar, enabled = !cargando) { Text(boton) }
    }
}
