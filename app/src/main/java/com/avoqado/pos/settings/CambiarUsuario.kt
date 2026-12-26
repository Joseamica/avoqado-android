package com.avoqado.pos.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SwitchUserSheet

/**
 * «Cambiar usuario» con PIN. Lo abren Más y las iniciales de la barra de abajo, con el MISMO código: los frenos no pueden depender de
 * por dónde se entró.
 *
 * [motivoParaNoCambiar] se pregunta una vez, al abrir. hz:e218a244:D1: con un cobro parcial en «Cobrar» no se cambia de persona: quien
 * entrara no tendría de dónde cobrar el saldo.
 */
@Composable
fun CambiarUsuario(
    motivoParaNoCambiar: () -> String?,
    /** Si entró OTRA persona, reiniciar la navegación repinta la UI con sus permisos: quedarse en la pantalla actual dejaría lo del
     *  anterior a la vista. Con tu PROPIO PIN no se reinicia (hz:83064746:D6): borraba la venta a medias. Lo decide
     *  `AppState.refreshTabsSiCambio`, el MISMO callback del cambio de sucursal. */
    onEntro: () -> Unit,
    onCerrar: () -> Unit,
    viewModel: MoreMenuViewModel = hiltViewModel(),
) {
    // Con un alta guardándose no pasa nada, como con las pestañas: entrar otra persona reinicia la pantalla y lo creado no llega a
    // la venta (hz:94a235df:D7).
    if (remember { PantallaDelPos.guardandoAlta.value }) {
        LaunchedEffect(Unit) { onCerrar() }
        return
    }
    val motivo = remember { motivoParaNoCambiar() }
    if (motivo != null) {
        AvisoDeVentaAMedias(motivo, onCerrar)
        return
    }
    SwitchUserSheet(
        venueId = viewModel.currentVenueId,
        onSubmit = { pin, dedo -> viewModel.switchUser(pin, dedo) },
        onSuccess = { onCerrar(); onEntro() },
        onDismiss = onCerrar,
    )
}

/** La venta de «Cobrar» no se puede soltar todavía: lo dicen «Cambiar usuario» y el cambio de sucursal. */
@Composable
internal fun AvisoDeVentaAMedias(motivo: String, onCerrar: () -> Unit) = AvoqadoDialog(
    title = "Venta a medias",
    description = motivo,
    onDismiss = onCerrar,
    actionButton = { PrimaryButton(text = "Entendido", onClick = onCerrar, fullWidth = true) },
) {}
