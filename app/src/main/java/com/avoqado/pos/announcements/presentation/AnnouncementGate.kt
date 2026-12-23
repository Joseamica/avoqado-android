package com.avoqado.pos.announcements.presentation

import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.hilt.navigation.compose.hiltViewModel

/**
 * El aviso que interrumpe, en DOS niveles:
 *
 *  1. Un diálogo chico y centrado, que sólo dice de qué se trata. Interrumpe una vez.
 *  2. Si toca "Ver más", ahí sí se abre el contenido completo con fotos y ficha técnica.
 *
 * 🔴 Es a propósito que el primer nivel NO tape la pantalla: quien está cobrando no
 * quiere que le cubran todo para leer una novedad. Espejo del `AnnouncementGate` del
 * dashboard y de iOS.
 *
 * Si no hay nada que mostrar no pinta nada, y si la consulta falla tampoco: un anuncio
 * jamás puede impedir cobrar.
 */
@Composable
fun AnnouncementGate(viewModel: AnnouncementGateViewModel = hiltViewModel()) {
    val pendiente by viewModel.ventanaPendiente.collectAsState()
    val generacion by viewModel.generacion.collectAsState()
    // Al cambiar de persona se cierra el «Ver más» (codex r6 #1). La consulta la dispara el ViewModel con cada sesión
    // nueva (codex r4 #4): antes era `LaunchedEffect(Unit)` y, si la app abría sin sesión, nunca volvía a preguntar.
    var verCompleto by remember(generacion) { mutableStateOf(false) }

    val ventana = pendiente ?: return
    // Bloqueo de pantalla (hz:5e806e4b): con la caja tapada, o mientras el arranque decide (hz:d1835da2:D1), el anuncio espera a que
    // se destape (no se pierde: sigue pendiente).
    val avisosEsperan by com.avoqado.pos.bloqueo.PantallaDelPos.avisosEsperan.collectAsState()
    if (avisosEsperan) return

    if (verCompleto) {
        AnnouncementDialog(
            announcementId = ventana.id,
            onCerrar = {
                verCompleto = false
                viewModel.cerrar(ventana.id)
            },
            // El detalle era de otra persona: se cierra el «Ver más» sin marcar el anuncio como cerrado.
            onDescartado = { verCompleto = false },
        )
        return
    }

    BarreraDeAtajos()   // POS de Windows: con el anuncio encima, las teclas de atajo esperan
    AvoqadoAlertDialog(
        onDismissRequest = { viewModel.cerrar(ventana.id) },
        title = { Text(ventana.titulo) },
        text = { Text(ventana.cuerpo) },
        confirmButton = {
            TextButton(onClick = { verCompleto = true }) {
                Text(ventana.etiquetaAccion ?: "Ver más")
            }
        },
        dismissButton = {
            TextButton(onClick = { viewModel.cerrar(ventana.id) }) { Text("Ahora no") }
        },
    )
}
