package com.avoqado.pos.dactilar.ajustes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.util.RoleDisplay
import com.avoqado.pos.dactilar.EstadoDelLector
import com.avoqado.pos.dactilar.FormaDeLaHuella
import com.avoqado.pos.dactilar.HuellaAnimada
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.ManagerOverrideSheet
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.settings.ajustes.AlRegresar
import com.avoqado.pos.settings.ajustes.ControlDePagina
import com.avoqado.pos.timeclock.presentation.PinPadView
import com.avoqado.pos.dactilar.ajustes.TextosDelLector as T

/**
 * «Lector de huellas» como página de Ajustes (WINDOWS; hz:45c542ef:D1). Al salir de la página, o si el candado la tapa, la alta a
 * medias se abandona: el ViewModel vive más que la página, así que se le avisa aquí.
 */
@Composable
fun PaginaDelLector(control: ControlDePagina, viewModel: PaginaDelLectorViewModel = hiltViewModel()) {
    val e by viewModel.estado.collectAsState()
    val tapada by PantallaDelPos.tapada.collectAsState()
    DisposableEffect(tapada) {
        if (!tapada) viewModel.abrir()
        onDispose { viewModel.salir() }
    }
    control.AlRegresar { viewModel.regresar() }

    Box(Modifier.fillMaxSize()) {
        when (val paso = e.paso) {
            PasoDelLector.SinActivar, is PasoDelLector.Lista -> EnReposo(e, paso, viewModel)
            is PasoDelLector.EligiendoPersona -> EligiendoPersona(e, paso, viewModel)
            is PasoDelLector.Permiso -> Permiso(paso, e.ocupado, viewModel)
            is PasoDelLector.Tomas -> Tomas(e, paso, viewModel::cancelarAlta)
            PasoDelLector.Empezando -> Esperando(null)
            PasoDelLector.Guardando -> Esperando(T.GUARDANDO)
            is PasoDelLector.Listo ->
                Aviso(T.guardada(paso.nombre, paso.enTodasLasCajas), reintentar = null, cerrar = T.ENTENDIDO, alCerrar = viewModel::cancelarAlta)
            is PasoDelLector.Error -> Aviso(
                paso.texto,
                reintentar = viewModel::reintentar.takeIf { paso.puedeReintentar },
                cerrar = if (paso.puedeReintentar) T.CANCELAR else T.ENTENDIDO,
                alCerrar = viewModel::cancelarAlta,
            )
        }
        if (e.quitada) AvoqadoSuccessToast(message = T.HUELLA_QUITADA, onDismiss = viewModel::quitadaVista)
    }

    e.porQuitar?.let { h ->
        AvoqadoDialog(
            title = T.quitarLaHuellaDe(h.nombre),
            description = T.EN_TODAS_LAS_CAJAS,
            onDismiss = viewModel::noQuitar,
            actionButton = { PrimaryButton(text = T.QUITAR, onClick = viewModel::confirmarQuitar, destructive = true, fullWidth = true) },
            content = {},
        )
    }
    e.autorizacion?.let { prompt ->
        ManagerOverrideSheet(
            prompt = prompt,
            venueId = viewModel.venueId,
            onSubmit = viewModel::autorizar,
            onDismiss = viewModel::cancelarAutorizacion,
        )
    }
}

/** El lector, y la caja sin activar o quién tiene huella. */
@Composable
private fun EnReposo(e: EstadoDeLaPaginaDelLector, paso: PasoDelLector, vm: PaginaDelLectorViewModel) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        item { Lector(e, vm::elegirLector) }
        item { HorizontalDivider() }
        if (paso is PasoDelLector.Lista) {
            item { Text(T.CON_HUELLA, style = MaterialTheme.typography.titleSmall) }
            if (paso.conHuella.isEmpty()) item { Secundario(T.NADIE_CON_HUELLA) }
            items(paso.conHuella, key = { it.staffVenueId }) { h ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(h.nombre, style = MaterialTheme.typography.bodyLarge)
                        Secundario(RoleDisplay.label(h.rolNombre, h.rol).orEmpty())
                    }
                    TextButton(onClick = { vm.pedirQuitar(h) }, enabled = !e.ocupado) { Text(T.QUITAR) }
                }
            }
            item {
                PrimaryButton(
                    text = T.REGISTRAR,
                    onClick = vm::registrar,
                    enabled = e.lector == EstadoDelLector.Listo && !e.ocupado,
                    isLoading = e.ocupado,
                )
            }
        } else {
            item { Text(T.SIN_ACTIVAR, style = MaterialTheme.typography.titleSmall) }
            item { PrimaryButton(text = T.ACTIVAR, onClick = vm::activar, enabled = !e.ocupado, isLoading = e.ocupado) }
        }
        if (e.listaSinGuardar) item { Text(T.NO_SE_GUARDA_EN_LA_COMPUTADORA, color = MaterialTheme.colorScheme.error) }
        e.aviso?.let { item { AvisoDeLaPagina(it) } }
    }
}

/** «Conectado», «No veo el lector», «Falta el controlador del lector» y, con varios, «Elige el lector». */
@Composable
private fun Lector(e: EstadoDeLaPaginaDelLector, elegir: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
        when {
            e.lector == EstadoDelLector.Listo -> Text(T.CONECTADO, style = MaterialTheme.typography.bodyLarge)
            e.lector == EstadoDelLector.SinControlador -> Text(T.FALTA_EL_CONTROLADOR, style = MaterialTheme.typography.bodyLarge)
            !e.eligeLector -> Text(T.NO_VEO_EL_LECTOR, style = MaterialTheme.typography.bodyLarge)
        }
        if (e.eligeLector) {
            Text(T.ELIGE_EL_LECTOR, style = MaterialTheme.typography.titleSmall)
            e.lectores.forEach { ruta ->
                Row(Modifier.fillMaxWidth().clickable { elegir(ruta) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = ruta == e.rutaElegida, onClick = { elegir(ruta) })
                    Text("USB $ruta")
                }
            }
            if (e.rutaCambiante) Secundario(T.RUTA_CAMBIANTE)
        }
    }
}

@Composable
private fun EligiendoPersona(e: EstadoDeLaPaginaDelLector, paso: PasoDelLector.EligiendoPersona, vm: PaginaDelLectorViewModel) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        item {
            SearchPillField(query = paso.buscar, onQueryChange = vm::buscar, placeholder = T.BUSCAR, modifier = Modifier.fillMaxWidth())
        }
        items(paso.personas, key = { it.staffVenueId }) { p ->
            Column(Modifier.fillMaxWidth().clickable(enabled = !e.ocupado) { vm.elegir(p) }.padding(vertical = AvoqadoTheme.spacing.sm)) {
                Text(p.nombre, style = MaterialTheme.typography.bodyLarge)
                Secundario(T.detalle(RoleDisplay.label(p.rolNombre, p.rol).orEmpty(), p.tieneHuella, esTu = p.staffVenueId == paso.tu))
            }
        }
        if (paso.hayMas) item { TextButton(onClick = vm::verMas, enabled = !e.ocupado) { Text(T.VER_MAS) } }
        e.aviso?.let { item { AvisoDeLaPagina(it) } }
        item { TextButton(onClick = vm::cancelarAlta) { Text(T.CANCELAR) } }
    }
}

/** El aviso del SERVIDOR tal cual y el teclado simple: la persona todavía no tiene huella, acepta con su PIN. */
@Composable
private fun Permiso(paso: PasoDelLector.Permiso, ocupado: Boolean, vm: PaginaDelLectorViewModel) {
    var pin by remember(paso) { mutableStateOf("") }
    val aceptar = {
        vm.aceptar(pin)
        pin = ""
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AvoqadoTheme.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        Text(paso.texto, style = MaterialTheme.typography.bodyMedium)
        Text(T.escribeTuPin(paso.persona.nombre), style = MaterialTheme.typography.titleSmall)
        // El teclado pinta su aviso en rojo: lo que no es un error (sin internet) va arriba, en el color de siempre.
        paso.aviso?.takeUnless(T::esUnError)?.let { AvisoDeLaPagina(it) }
        PinPadView(
            pin = pin, onPinChange = { pin = it }, leerPin = { pin }, compact = true, onConfirmar = aceptar,
            aviso = paso.aviso?.takeIf(T::esUnError),
        )
        PrimaryButton(text = T.ACEPTAR, onClick = aceptar, enabled = pin.length in 4..10 && !ocupado, isLoading = ocupado, fullWidth = true)
        TextButton(onClick = vm::cancelarAlta) { Text(T.CANCELAR) }
    }
}

@Composable
private fun Tomas(e: EstadoDeLaPaginaDelLector, paso: PasoDelLector.Tomas, cancelar: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md, Alignment.CenterVertically),
    ) {
        Text(T.ponTuDedo(paso.llevas + 1), style = MaterialTheme.typography.titleMedium)
        // La huella se llena por tomas (1 de 4 … 4 de 4) y tiembla con cada una que no coincide (T4, 9-dic).
        HuellaAnimada(
            FormaDeLaHuella.LEYENDO,
            llenado = paso.llevas.toFloat() / paso.total,
            sacudida = paso.fallos,
            tamano = AvoqadoTheme.dimensions.iconXLarge * 3,
        )
        paso.aviso?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        when (e.lector) {
            EstadoDelLector.Listo -> Unit
            EstadoDelLector.SinControlador -> Secundario(T.FALTA_EL_CONTROLADOR)
            EstadoDelLector.SinLector -> Secundario(T.NO_VEO_EL_LECTOR)
        }
        TextButton(onClick = cancelar) { Text(T.CANCELAR) }
    }
}

@Composable
private fun Esperando(texto: String?) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md, Alignment.CenterVertically),
    ) {
        CircularProgressIndicator()
        texto?.let { Text(it) }
    }
}

@Composable
private fun Aviso(texto: String, reintentar: (() -> Unit)?, cerrar: String, alCerrar: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md, Alignment.CenterVertically),
    ) {
        Text(texto, style = MaterialTheme.typography.titleMedium)
        reintentar?.let { PrimaryButton(text = T.REINTENTAR, onClick = it) }
        TextButton(onClick = alCerrar) { Text(cerrar) }
    }
}

/** Sin internet es un estado normal, no un error (todo-funciona-sin-red.md): se pinta en el color de siempre; un error, en rojo. */
@Composable
private fun AvisoDeLaPagina(texto: String) =
    Text(texto, color = if (T.esUnError(texto)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Secundario(texto: String) =
    Text(texto, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
