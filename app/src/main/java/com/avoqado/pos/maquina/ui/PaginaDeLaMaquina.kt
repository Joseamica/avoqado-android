package com.avoqado.pos.maquina.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.settings.ajustes.AlSalir
import com.avoqado.pos.settings.ajustes.ControlDePagina

/**
 * «Máquina de efectivo» como página de Ajustes: lo mismo que [MaquinaDeEfectivoSheet], sin su cabecera. Mientras empareja
 * no se puede salir (se pregunta en el momento de cada intento, como el `cerrar` de la hoja).
 */
@Composable
fun PaginaDeLaMaquina(control: ControlDePagina, viewModel: MaquinaDeEfectivoViewModel = hiltViewModel()) {
    val estado by viewModel.estado.collectAsState()
    LaunchedEffect(Unit) { viewModel.abrir() }
    control.AlSalir { !viewModel.estado.value.ocupado }
    Box(Modifier.fillMaxSize()) {
        ContenidoDeLaMaquina(
            estado = estado,
            onIp = viewModel::cambiarIp,
            onProbar = viewModel::probar,
            onEmparejar = viewModel::emparejar,
            onDesemparejar = viewModel::desemparejar,
            onCerrar = control::regresar,
            onImprimirComprobante = viewModel::imprimirComprobante,
            onVerMasComprobantes = viewModel::verMasComprobantes,
            onImprimirTickets = viewModel::imprimirTicketsPendientes,
            mostrarEncabezado = false,
        )
        estado.listo?.let { AvoqadoSuccessToast(message = it, onDismiss = viewModel::toastVisto) }
    }
}
