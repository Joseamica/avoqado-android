package com.avoqado.pos.kds.presentation

import com.avoqado.pos.bloqueo.cuentaComoUso
import com.avoqado.pos.designsystem.components.anilloDeFoco
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.CloudOff
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
// D14: aquí y no en orden alfabético, para no chocar con los imports de la rama de D17.
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import com.avoqado.pos.onlineorders.presentation.sinToqueRepetido
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onEach
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.ImmersiveWindow
import com.avoqado.pos.designsystem.components.PantallaPrendida
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.TierBadge
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.kds.domain.AvisoDeCocina
import com.avoqado.pos.kds.domain.CanalReparto
import com.avoqado.pos.kds.domain.EstadoDeCasilla
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.MotivoSoloApagar
import com.avoqado.pos.kds.domain.TextosDeCocina
import com.avoqado.pos.kds.domain.enEsperaDeLiberar
import com.avoqado.pos.kds.domain.esperandoRetiro
import com.avoqado.pos.kds.domain.etiquetaDeEstacion
import com.avoqado.pos.kds.domain.idsParaMarcarTodas
import com.avoqado.pos.kds.domain.puedeApagar
import com.avoqado.pos.kds.domain.seTerminaAqui
import com.avoqado.pos.kds.domain.sePuedeCancelar
import com.avoqado.pos.kds.domain.sigueIgual
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.printing.routing.StationInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

// MARK: - Entry Point

/**
 * I3 (revisión T8): el sondeo y el receptor viven sólo mientras la pantalla está A LA VISTA (`STARTED`), no mientras
 * exista la composición — Compose la conserva con la app en segundo plano o la pantalla apagada. Nadie mira el tablero
 * ahí: en `ON_STOP` se cancela (el `finally` apaga el receptor ⇒ sin acuse, la caja imprime papel) y en `ON_START`
 * vuelve a empezar, con línea base nueva (M3). Fuera del Composable para poder probarlo.
 *
 * D14 (Flautas, 20-nov): en WINDOWS minimizar NO baja el ciclo de vida (`RaizDeEscritorio` sigue RESUMED), así que la ventana
 * minimizada ([ventana] en `false`) cuenta como el mismo «oculto» que `ON_STOP`. En ANDROID [ventana] siempre es `true`.
 */
internal suspend fun KDSViewModel.mientrasEsteALaVista(owner: LifecycleOwner, ventana: StateFlow<Boolean> = VentanaALaVista.aLaVista) {
    // Codex 3.6 (#6): el `finally` de `mientrasSeVe` puede tardar (una lectura colgada no se cancela a medias): `ON_STOP`
    // apaga el receptor YA, sin esperarlo.
    val alParar = LifecycleEventObserver { _, evento -> if (evento == Lifecycle.Event.ON_STOP) alOcultarse() }
    owner.lifecycle.addObserver(alParar)
    try {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // El mismo orden que ANDROID: minimizar apaga en el acto (como `alParar` con `ON_STOP`) y restaurar abre otra vez
            // sólo cuando la apertura anterior terminó de desenrollarse (como `ON_START`, que espera al bloque anterior). Con
            // una lectura colgada, restaurar espera a que termine (hasta ~30 s), igual que volver del fondo en ANDROID.
            ventana.onEach { visible -> if (!visible) alOcultarse() }.collectLatest { visible -> if (visible) mientrasSeVe() }
        }
    } finally {
        owner.lifecycle.removeObserver(alParar)
    }
}

@Composable
fun KDSScreen(
    onDismiss: () -> Unit,
    viewModel: KDSViewModel = hiltViewModel(),
) {
    val vista by viewModel.vista.collectAsState()
    val comandas by viewModel.comandas.collectAsState()
    val recientes by viewModel.recientes.collectAsState()
    val recientesNoLeidas by viewModel.recientesNoLeidas.collectAsState()
    val avisoDeRecientes by viewModel.avisoDeRecientes.collectAsState()
    val recientesLeyendo by viewModel.recientesLeyendo.collectAsState()
    val deshaciendo by viewModel.deshaciendo.collectAsState()
    val sinConexion by viewModel.sinConexion.collectAsState()
    val avisos by viewModel.avisos.collectAsState()
    val exito by viewModel.exito.collectAsState()
    val cambiandoPantalla by viewModel.cambiandoPantalla.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val canalesReparto by viewModel.canalesReparto.collectAsState()
    val config by viewModel.config.collectAsState()
    val paging by viewModel.boardPaging.collectAsState()
    val preparationCapabilities by viewModel.preparationCapabilities.collectAsState()
    val terminando by viewModel.terminando.collectAsState()
    // hz:6ee38407:D2: la comanda cuyo «Terminar» se está confirmando. `null` = sin diálogo.
    var terminarDe by remember { mutableStateOf<KDSOrder?>(null) }
    // Pedido de reparto: quién recoge, qué renglón se está por quitar y qué comanda se marca lista sin saber si se quitó.
    val repartidor by viewModel.repartidor.collectAsState()
    var listaSinConfirmar by remember { mutableStateOf<KDSOrder?>(null) }
    var porQuitar by remember { mutableStateOf<PorQuitar?>(null) }
    var porCancelar by remember { mutableStateOf<KDSOrder?>(null) }
    val avisando by viewModel.avisando.collectAsState()
    // El permiso cambia después de cargar capacidades, aunque los productos sean iguales.
    val allowedPreparationActions = remember(preparationCapabilities, viewModel) {
        com.avoqado.pos.kds.domain.PreparationAction.entries.filter(viewModel::canPreparation).toSet()
    }

    // 🔴 El sondeo vive MIENTRAS esta pantalla está a la vista: se cancela al cerrarla y en segundo plano (I3).
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) { viewModel.mientrasEsteALaVista(owner) }
    // Codex 3.6 (#6): cerrar el tablero apaga el receptor en el acto (la cancelación del sondeo puede tardar hasta 30 s).
    DisposableEffect(Unit) { onDispose { viewModel.alOcultarse() } }

    // Etapa 3 del KDS (3.5, D13): la pantalla de cocina no se apaga sola. Si el aparato duerme igual, `ON_STOP` apaga el
    // receptor (I3): sin acuse, la caja imprime papel.
    PantallaPrendida()
    val recibiendoPorWifi by viewModel.recibiendoPorWifi.collectAsState()

    var showSettings by remember { mutableStateOf(false) }
    val showRecientes by viewModel.recientesAbierta.collectAsState()
    var confirmacion by remember { mutableStateOf<Confirmacion?>(null) }
    // Qué canal está eligiendo duración. `null` = el diálogo está cerrado.
    var pausando by remember { mutableStateOf<CanalReparto?>(null) }

    // Tick every second for elapsed timers
    var tick by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            tick = System.currentTimeMillis()
        }
    }

    // Clock display (in venue timezone, not device local)
    var clockText by remember { mutableStateOf("") }
    LaunchedEffect(tick) {
        val formatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
        clockText = java.time.Instant.ofEpochMilli(tick)
            .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
            .format(formatter)
    }

    // La estación en pantalla, sea que se esté mostrando su tablero o el aviso de "sin pantalla" —
    // es de ahí de donde salen las confirmaciones de prender/apagar.
    val estacionActual = when (val v = vista) {
        is VistaDeCocina.Tablero -> v.estacion
        is VistaDeCocina.SinPantalla -> v.estacion
        is VistaDeCocina.ElegirEstacion -> null
    }

    // QA del conjunto 2 (21-nov): la barra de aviso va ENCIMA, abajo, sin empujar el tablero: al aparecer sin red movía las tarjetas
    // ~65 px y el toque siguiente caía en otro lado.
    Box(modifier = Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        if (sinConexion) BannerSinConexion(texto = if (recibiendoPorWifi) TextosDeCocina.SIN_INTERNET_CON_WIFI else TextosDeCocina.SIN_CONEXION)

        when (val v = vista) {
            is VistaDeCocina.ElegirEstacion -> SelectorDeEstacion(
                vista = v,
                sinConexion = sinConexion,
                configVersion = config.version,
                onDismiss = onDismiss,
                onElegir = viewModel::elegirEstacion,
            )

            is VistaDeCocina.SinPantalla -> PanelSinPantalla(
                estacion = v.estacion,
                estado = v.estado,
                plan = viewModel.planDeCocina,
                tier = viewModel.tierDeCocina,
                cambiandoPantalla = cambiandoPantalla,
                onDismiss = onDismiss,
                onPrender = { confirmacion = Confirmacion.PRENDER },
                onCambiarEstacion = viewModel::cambiarEstacion,
            )

            is VistaDeCocina.Tablero -> TableroDeCocina(
                vista = v,
                comandas = comandas,
                paging = paging, onNextPage = viewModel::nextBoardPage, onPreviousPage = viewModel::previousBoardPage,
                config = config,
                clockText = clockText,
                tick = tick,
                isLargeFont = settings.largeFontEnabled,
                canalesReparto = canalesReparto,
                onDismiss = onDismiss,
                onAbrirRecientes = viewModel::abrirRecientes,
                onMarcarTodas = { confirmacion = Confirmacion.MARCAR_TODAS },
                onSettings = { showSettings = true },
                onListo = { id ->
                    // Al salir la comanda se pierde el reintento: primero se dice.
                    val enDuda = comandas.firstOrNull { it.id == id }?.takeIf { esperandoRetiro(it, avisando).isNotEmpty() }
                    if (enDuda == null) viewModel.listo(id) else listaSinConfirmar = enDuda
                },
                canPreparation = { it in allowedPreparationActions },
                onPreparation = viewModel::progress,
                terminar = { com.avoqado.pos.kds.domain.botonTerminar(it, preparationCapabilities,
                    puedeMarcarListo = com.avoqado.pos.kds.domain.PreparationAction.READY in allowedPreparationActions, sinConexion = sinConexion) },
                terminando = terminando,
                onTerminar = { terminarDe = it },
                avisando = avisando,
                onRepartidor = viewModel::verRepartidor,
                onCancelar = { porCancelar = it },
                onNoTengo = { comanda, item, intento -> porQuitar = PorQuitar(comanda, item, intento) },
                onAcceptDelivery = viewModel::acceptDeliveryOrder,
                onDenyDelivery = viewModel::denyDeliveryOrder,
                onPausar = { pausando = it },
                onReanudar = viewModel::reanudarReparto,
            )
        }
    }
        avisos.firstOrNull()?.let {
            BarraDeAviso(it, detras = avisos.size - 1, onCerrar = { viewModel.cerrarAviso(it) }, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }

    // MARK: - Confirmaciones
    confirmacion?.let { c ->
        val cerrar = { confirmacion = null }
        when (c) {
            Confirmacion.PRENDER -> estacionActual?.let { estacion ->
                val impresora = nombreImpresora(estacion, config.printers)
                AvoqadoDialog(
                    title = TextosDeCocina.prenderTitulo(estacion.name),
                    onDismiss = cerrar,
                    description = TextosDeCocina.prenderDetalle(estacion.name) + "\n\n" +
                        (impresora?.let { TextosDeCocina.conImpresora(it) } ?: TextosDeCocina.SIN_IMPRESORA_AL_PRENDER),
                    actionButton = {
                        PrimaryButton(
                            text = TextosDeCocina.PRENDER,
                            fullWidth = true,
                            onClick = { viewModel.cambiarPantalla(true); cerrar() },
                        )
                    },
                    content = {},
                )
            }

            Confirmacion.APAGAR -> estacionActual?.let { estacion ->
                val impresora = nombreImpresora(estacion, config.printers)
                AvoqadoDialog(
                    title = TextosDeCocina.apagarTitulo(estacion.name),
                    onDismiss = cerrar,
                    description = impresora?.let { TextosDeCocina.apagarConImpresora(it) } ?: TextosDeCocina.APAGAR_SIN_IMPRESORA,
                    actionButton = {
                        PrimaryButton(
                            text = TextosDeCocina.APAGAR,
                            fullWidth = true,
                            destructive = true,
                            onClick = { viewModel.cambiarPantalla(false); cerrar() },
                        )
                    },
                    content = {},
                )
            }

            Confirmacion.MARCAR_TODAS -> estacionActual?.let { estacion ->
                val n = idsParaMarcarTodas(comandas, avisando).size
                val (titulo, detalle) = TextosDeCocina.preguntaMarcarTodas(comandas, estacion.name, avisando)
                AvoqadoDialog(
                    title = titulo,
                    onDismiss = cerrar,
                    description = detalle,
                    actionButton = {
                        PrimaryButton(
                            text = TextosDeCocina.marcarN(n),
                            fullWidth = true,
                            onClick = { viewModel.marcarTodasListas(); cerrar() },
                        )
                    },
                    content = {},
                )
            }
        }
    }

    // MARK: - hz:6ee38407:D2 ¿Terminar la comanda? (WINDOWS sin `sinTeclasDeClic`: no es dinero)
    // #5: si la comanda se fue del tablero con el diálogo abierto (otra pantalla la terminó), se cierra y se dice.
    LaunchedEffect(terminarDe, comandas) {
        val c = terminarDe ?: return@LaunchedEffect
        if (comandas.none { it.id == c.id }) { terminarDe = null; viewModel.comandaDelDialogoSeFue() }
    }
    terminarDe?.let { c ->
        val cerrar = { terminarDe = null }
        val porLiberar = com.avoqado.pos.kds.domain.porLiberarEnCaja(c)
        AvoqadoDialog(
            title = TextosDeCocina.terminarTitulo(c),
            onDismiss = cerrar,
            description = if (seTerminaAqui(c, sinConexion)) TextosDeCocina.terminarTardeDetalle(enEsperaDeLiberar(c))
                else TextosDeCocina.TERMINAR_DETALLE + (if (porLiberar.isEmpty()) "" else "\n\n" + TextosDeCocina.cajaTieneQueLiberar(porLiberar)),
            actionButton = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    OutlinedButton(onClick = cerrar, modifier = Modifier.weight(1f).heightIn(min = AvoqadoTheme.dimensions.buttonLarge)) {
                        Text(TextosDeCocina.CANCELAR)
                    }
                    PrimaryButton(
                        text = TextosDeCocina.TERMINAR,
                        onClick = { viewModel.terminarComanda(c); cerrar() },
                        modifier = Modifier.weight(1f).testTag("kds-terminar-confirmar"),
                    )
                }
            },
            content = {},
        )
    }

    repartidor?.let { (c, estado) ->
        DialogoRepartidor(comanda = c, estado = estado, onPreguntar = { viewModel.verRepartidor(c) }, onDismiss = viewModel::cerrarRepartidor)
    }
    // Si mientras tanto confirmó (o la comanda se fue), ya no hay nada que advertir.
    listaSinConfirmar?.let { c ->
        val enDuda = comandas.firstOrNull { it.id == c.id }?.let { esperandoRetiro(it, avisando) }.orEmpty()
        if (enDuda.isEmpty()) LaunchedEffect(c.id) { listaSinConfirmar = null }
        else DialogoListaSinConfirmar(comanda = c, enDuda = enDuda, onConfirmar = { listaSinConfirmar = null; viewModel.listo(c.id, advertidos = enDuda.map { it.id }.toSet()) },
            onDismiss = { listaSinConfirmar = null })
    }

    porCancelar?.let { c ->
        // Con el diálogo abierto el cliente pudo cancelar, u otra pantalla marcarla lista: ya no hay qué cancelar.
        val sigue = comandas.any { it.id == c.id && sePuedeCancelar(it, avisando) }
        if (!sigue) LaunchedEffect(c.id) { porCancelar = null; viewModel.comandaDelDialogoSeFue() }
        else DialogoCancelarPedido(comanda = c, sinConexion = sinConexion, onConfirmar = { motivo -> porCancelar = null; viewModel.cancelarPedido(c.id, motivo) },
            onDismiss = { porCancelar = null })
    }

    // Lo que se está por confirmar cambió con el diálogo abierto: la comanda se fue (se dice), u otra pantalla ya lo pidió (lo dice el renglón).
    LaunchedEffect(porQuitar, comandas) {
        val p = porQuitar ?: return@LaunchedEffect
        val comanda = comandas.firstOrNull { it.id == p.comanda.id }
        if (comanda == null) viewModel.comandaDelDialogoSeFue()
        if (comanda == null || !sigueIgual(comanda, p.item, p.intento, System.currentTimeMillis())) porQuitar = null
    }
    porQuitar?.let { p ->
        DialogoNoTengo(
            comanda = p.comanda,
            item = p.item,
            esReintento = p.intento != null,
            sinConexion = sinConexion,
            onConfirmar = { porQuitar = null; viewModel.noTengo(p.comanda.id, p.item.id, p.intento) },
            onDismiss = { porQuitar = null },
        )
    }

    // MARK: - ¿Cuánto frenar?
    pausando?.let { canal ->
        val cerrar = { pausando = null }
        AvoqadoAlertDialog(
            onDismissRequest = cerrar,
            title = { Text("Frenar el reparto") },
            text = {
                Column {
                    Text(
                        text = "Dejarás de recibir pedidos de reparto. Se reanuda solo cuando pase el tiempo.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                    DURACIONES_PAUSA.forEach { (minutos, etiqueta) ->
                        // Botones de ancho completo: esto se toca con las manos ocupadas y
                        // muchas veces con guantes. Un menú desplegable aquí no se acierta.
                        OutlinedButton(
                            onClick = {
                                viewModel.pausarReparto(canal.id, minutos)
                                cerrar()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = AvoqadoTheme.spacing.xs),
                        ) {
                            Text(etiqueta, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = cerrar) { Text("Cancelar") } },
        )
    }

    // MARK: - Recientes (D17: abierta o cerrada lo decide el ViewModel; se cierra sola si cambia la estación o la pantalla)
    if (showRecientes) {
        RecientesSheet(
            recientes = recientes,
            noLeidas = recientesNoLeidas,
            avisos = avisoDeRecientes,
            leyendo = recientesLeyendo,
            deshaciendo = deshaciendo,
            onDeshacer = viewModel::deshacer,
            onDismiss = viewModel::cerrarRecientes,
        )
    }

    // MARK: - Settings Sheet
    if (showSettings) {
        val tablero = vista as? VistaDeCocina.Tablero
        KDSSettingsSheet(
            settings = settings,
            estacion = tablero?.estacion?.name,
            puedeApagar = tablero?.let { puedeApagar(it.estado, it.estacion.hasKitchenDisplay) } ?: false,
            detalleApagar = if (tablero?.estado == EstadoDeCasilla.SoloApagar(MotivoSoloApagar.LANZAMIENTO)) TextosDeCocina.PILOTO else null,
            onToggleSound = { viewModel.toggleSound() },
            onToggleLargeFont = { viewModel.toggleLargeFont() },
            onCambiarEstacion = { showSettings = false; viewModel.cambiarEstacion() },
            onApagar = { showSettings = false; confirmacion = Confirmacion.APAGAR },
            onDismiss = { showSettings = false },
        )
    }

    // MARK: - Éxito
    exito?.let { AvoqadoSuccessToast(message = it, onDismiss = viewModel::cerrarExito) }
}

private enum class Confirmacion { PRENDER, APAGAR, MARCAR_TODAS }

/** La impresora de una estación, por nombre — o `null` si no tiene o el nombre ya no se conoce. */
private fun nombreImpresora(estacion: StationInfo, printers: List<PrinterInfo>): String? =
    estacion.printerId?.let { pid -> printers.firstOrNull { it.id == pid }?.name }

// MARK: - Banner sin conexión

/** Sin red: se DICE, neutro, nunca rojo. El tablero conserva lo que ya tenía. */
@Composable
private fun BannerSinConexion(texto: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm)
            .testTag("kds-sin-conexion"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Icon(
            imageVector = Icons.Outlined.CloudOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = texto,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// MARK: - Barra de aviso (fija hasta "Entendido")

/** Uno a la vez; [detras] = cuántos faltan por leer. */
@Composable
internal fun BarraDeAviso(aviso: AvisoDeCocina, detras: Int, onCerrar: () -> Unit, modifier: Modifier = Modifier) {
    val color = if (aviso.esError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
    val tocar = sinToqueRepetido(aviso) // el segundo toque de un doble toque quitaría el siguiente sin que lo lean
    Row(
        modifier = modifier
            .fillMaxWidth()
            .shadow(6.dp)
            .background(if (aviso.esError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm)
            .testTag("kds-aviso"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(aviso.texto, style = MaterialTheme.typography.bodyLarge, color = color)
            if (detras > 0) Text(TextosDeCocina.avisosPorLeer(detras), style = MaterialTheme.typography.labelLarge, color = color)
        }
        TextButton(onClick = { tocar(onCerrar) }) { Text(TextosDeCocina.ENTENDIDO, color = color) }
    }
}

// MARK: - Selector de estación

@Composable
private fun SelectorDeEstacion(
    vista: VistaDeCocina.ElegirEstacion,
    sinConexion: Boolean,
    configVersion: String,
    onDismiss: () -> Unit,
    onElegir: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .testTag("kds-selector"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircleBackButton(onClick = onDismiss)
            Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
            Column {
                Text(
                    text = TextosDeCocina.ELEGIR_TITULO,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = TextosDeCocina.ELEGIR_DETALLE,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (vista.laGuardadaYaNoExiste) {
            Text(
                text = TextosDeCocina.ELEGIDA_YA_NO_EXISTE,
                style = MaterialTheme.typography.bodyMedium,
                // M5 (Ronda 2): no es un error, es un aviso — el mismo ámbar que AvoqadoWarningToast/ConnectivityBanner.
                color = Warning,
                modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
            )
        }

        when {
            // M5 (Ronda 2): con muchas estaciones la lista no cabía en pantalla, como iOS.
            vista.estaciones.isNotEmpty() -> Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AvoqadoTheme.spacing.lg),
            ) {
                vista.estaciones.forEach { estacion ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable { onElegir(estacion.id) }
                            .padding(vertical = AvoqadoTheme.spacing.sm)
                            .testTag("kds-estacion-${estacion.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = estacion.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (estacion.hasKitchenDisplay) TextosDeCocina.CON_PANTALLA else TextosDeCocina.SIN_PANTALLA,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            configVersion.isNotEmpty() -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = TextosDeCocina.SIN_ESTACIONES,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(AvoqadoTheme.spacing.xl),
                )
            }

            !sinConexion -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                    Text(TextosDeCocina.CARGANDO, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

// MARK: - Sin pantalla

@Composable
private fun PanelSinPantalla(
    estacion: StationInfo,
    estado: EstadoDeCasilla,
    plan: String,
    tier: PlanTier?,
    cambiandoPantalla: Boolean,
    onDismiss: () -> Unit,
    onPrender: () -> Unit,
    onCambiarEstacion: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("kds-sin-pantalla"),
    ) {
        Box(modifier = Modifier.padding(AvoqadoTheme.spacing.lg)) {
            CircleBackButton(onClick = onDismiss)
        }

        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(AvoqadoTheme.spacing.xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (estado is EstadoDeCasilla.RequierePro) {
                Text(
                    text = TextosDeCocina.requierePlan(plan),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                TierBadge(tierLabel = plan, tier = tier)
                // Si ningún plan la trae, mejorar el plan no la prende: no se pide.
                if (plan != PlanManager.NINGUN_PLAN) {
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = TextosDeCocina.PIDE_MEJORAR,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                Text(
                    text = TextosDeCocina.sinPantalla(estacion.name),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                when (estado) {
                    is EstadoDeCasilla.SoloLectura -> Text(
                        text = TextosDeCocina.SOLO_QUIEN_CONFIGURA,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )

                    is EstadoDeCasilla.Editable -> {
                        PrimaryButton(
                            text = TextosDeCocina.prenderPara(estacion.name),
                            isLoading = cambiandoPantalla,
                            onClick = onPrender,
                            modifier = Modifier.testTag("kds-prender"),
                        )
                        if (estado.soloAvoqado) {
                            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                            TierBadge(tierLabel = TextosDeCocina.SOLO_AVOQADO_INSIGNIA)
                            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                            Text(
                                text = TextosDeCocina.SOLO_AVOQADO,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    is EstadoDeCasilla.Oculta -> Text(
                        text = TextosDeCocina.NO_LANZADA,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )

                    else -> Unit
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))
            TextButton(onClick = onCambiarEstacion) { Text(TextosDeCocina.CAMBIAR_ESTACION) }
        }
    }
}

// MARK: - Tablero

/** El renglón de «No tengo este producto» que se está confirmando. [intento] = el que se vio si es un reintento. */
private data class PorQuitar(val comanda: KDSOrder, val item: KDSOrderItem, val intento: Int?)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TableroDeCocina(
    vista: VistaDeCocina.Tablero,
    paging: KDSViewModel.BoardPaging, onNextPage: () -> Unit, onPreviousPage: () -> Unit,
    comandas: List<KDSOrder>,
    config: PrintConfig,
    clockText: String,
    tick: Long,
    isLargeFont: Boolean,
    canalesReparto: List<CanalReparto>,
    onDismiss: () -> Unit,
    onAbrirRecientes: () -> Unit,
    onMarcarTodas: () -> Unit,
    onSettings: () -> Unit,
    onListo: (String) -> Unit,
    canPreparation: (com.avoqado.pos.kds.domain.PreparationAction) -> Boolean,
    onPreparation: (String, com.avoqado.pos.kds.domain.KDSOrderItem, com.avoqado.pos.kds.domain.PreparationAction, Int, com.avoqado.pos.kds.domain.PreparationState?, String?) -> Unit,
    terminar: (KDSOrder) -> com.avoqado.pos.kds.domain.BotonTerminar,
    terminando: Set<String>,
    onTerminar: (KDSOrder) -> Unit,
    avisando: Set<String>,
    onRepartidor: (KDSOrder) -> Unit,
    onCancelar: (KDSOrder) -> Unit,
    onNoTengo: (KDSOrder, KDSOrderItem, Int?) -> Unit,
    onAcceptDelivery: (String) -> Unit,
    onDenyDelivery: (String) -> Unit,
    onPausar: (CanalReparto) -> Unit,
    onReanudar: (String) -> Unit,
) {
    Column(modifier = Modifier.testTag("kds-tablero")) {
        val actions: @Composable () -> Unit = {
            OutlinedButton(onClick = onAbrirRecientes, modifier = Modifier.testTag("kds-recientes")) {
                Text(TextosDeCocina.RECIENTES, maxLines = 1)
            }
            if (idsParaMarcarTodas(comandas, avisando).isNotEmpty()) {
                OutlinedButton(onClick = onMarcarTodas, modifier = Modifier.testTag("kds-marcar-todas")) {
                    Text(TextosDeCocina.MARCAR_TODAS, maxLines = 1)
                }
            }
        }
        val clock: @Composable () -> Unit = {
            Box(Modifier.heightIn(min = AvoqadoTheme.dimensions.touchTarget), contentAlignment = Alignment.Center) {
                Text(clockText, style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        BoxWithConstraints(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
        ) {
            val wide = maxWidth >= 600.dp
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                    CircleBackButton(onClick = onDismiss)
                    Column(Modifier.weight(1f)) {
                        Text(vista.estacion.name, style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(TextosDeCocina.pendientes(comandas.size), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (wide) { clock(); actions() }
                    Box(Modifier.size(AvoqadoTheme.dimensions.touchTarget).clip(RoundedCornerShape(50))
                        .clickable(onClick = onSettings), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Settings, contentDescription = "Configuración",
                            modifier = Modifier.size(AvoqadoTheme.dimensions.iconLarge),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (!wide) FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) { actions(); clock() }
            }
        }

        canalesReparto.forEach { canal ->
            BarraReparto(
                canal = canal,
                ahora = tick,
                onPausar = { onPausar(canal) },
                onReanudar = { onReanudar(canal.id) },
            )
        }

        if (paging.total != null || paging.offset > 0) Row(Modifier.fillMaxWidth().padding(horizontal = AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
            Text(rangoDeComandas(paging, comandas.size),
                Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            if (paging.offset > 0) OutlinedButton(onClick = onPreviousPage, enabled = !paging.loading) { Text("Anterior") }
            if (paging.nextOffset != null) OutlinedButton(onClick = onNextPage, enabled = !paging.loading) { Text("Siguiente") }
        }

        if (comandas.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = TextosDeCocina.SIN_COMANDAS,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = TextosDeCocina.vacioDe(vista.estacion.name),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(280.dp),
                contentPadding = PaddingValues(AvoqadoTheme.spacing.md),
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(items = com.avoqado.pos.kds.domain.priorizarUrgentes(comandas), key = { it.id }) { order ->
                    val elapsedMs = tick - order.createdAt
                    val elapsedText = formatElapsedTime(elapsedMs)

                    KDSOrderCard(
                        order = order,
                        elapsedText = elapsedText,
                        isLargeFont = isLargeFont,
                        etiqueta = etiquetaDeEstacion(order.printStationId, vista.estacion.id, config.stations),
                        onListo = { onListo(order.id) },
                        canPreparation = canPreparation,
                        onPreparation = { item, action, quantity, from, reason -> onPreparation(order.id, item, action, quantity, from, reason) },
                        terminar = terminar(order),
                        terminando = order.id in terminando,
                        onTerminar = { onTerminar(order) },
                        avisando = avisando,
                        onRepartidor = { onRepartidor(order) },
                        onCancelar = { onCancelar(order) },
                        onNoTengo = { item, intento -> onNoTengo(order, item, intento) },
                        onAcceptDelivery = { onAcceptDelivery(order.id) },
                        onDenyDelivery = { onDenyDelivery(order.id) },
                    )
                }
            }
        }
    }
}

// MARK: - Recientes

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun RecientesSheet(
    recientes: List<KDSOrder>,
    noLeidas: AvisoDeCocina?,
    avisos: Map<String, AvisoDeCocina> = emptyMap(),
    leyendo: Boolean = false,
    deshaciendo: Boolean = false,
    onDeshacer: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val desplazamiento = rememberScrollState()
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.cuentaComoUso().anilloDeFoco(),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        ImmersiveWindow()
        // M1: hasta 20 filas en una tablet en horizontal no caben en la altura de la hoja sin esto.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(desplazamiento)
                .padding(horizontal = AvoqadoTheme.spacing.lg),
        ) {
            Text(
                text = TextosDeCocina.RECIENTES,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = TextosDeCocina.RECIENTES_DETALLE,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.lg),
            )

            if (leyendo) {
                Text(
                    text = TextosDeCocina.RECIENTES_LEYENDO,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.xl).testTag("kds-recientes-leyendo"),
                )
            } else if (noLeidas != null) {
                // I2: no se pudo leer — nunca se pinta como «no hay nada».
                Text(
                    text = noLeidas.texto,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (noLeidas.esError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.xl).testTag("kds-recientes-no-leidas"),
                )
            } else if (recientes.isEmpty()) {
                Text(
                    text = TextosDeCocina.RECIENTES_VACIO,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.xl),
                )
            } else {
                recientes.forEach { orden ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "#${orden.orderNumber} · ${com.avoqado.pos.kds.domain.resumenDePlatillos(orden.items)}",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        TextButton(
                            onClick = { onDeshacer(orden.id) },
                            enabled = !deshaciendo,
                            modifier = Modifier.testTag("kds-deshacer-${orden.id}"),
                        ) {
                            Text(TextosDeCocina.DESHACER)
                        }
                    }
                    val aviso = avisos[orden.id]
                    if (aviso != null) {
                        // D17 (Codex r14, r15 y r16): por qué no se pudo «Deshacer» ESTA comanda, justo debajo de su botón, y la hoja
                        // se desliza lo necesario para que se vea aunque el botón estuviera al ras del borde.
                        val aLaVista = remember { BringIntoViewRequester() }
                        LaunchedEffect(aviso) {
                            // Codex r17 #1: si la persona está arrastrando la hoja, el deslizamiento se cancela; se reintenta al soltar.
                            // Sin tope (Codex r18 #1): se reintenta cada vez que suelta, hasta que se vea o cambie el aviso.
                            while (true) {
                                snapshotFlow { desplazamiento.isScrollInProgress }.first { !it }
                                try {
                                    aLaVista.bringIntoView()
                                    return@LaunchedEffect
                                } catch (e: CancellationException) {
                                    currentCoroutineContext().ensureActive()
                                }
                            }
                        }
                        Text(
                            text = aviso.texto,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (aviso.esError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(bottom = AvoqadoTheme.spacing.sm)
                                .bringIntoViewRequester(aLaVista)
                                .testTag("kds-recientes-aviso-${orden.id}"),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
        }
    }
}

// MARK: - Helpers

/**
 * El reloj de cada comanda.
 *
 * Antes los minutos crecían sin tope: una comanda de hora y media salía como
 * "90:14" y una olvidada de tres días como "4320:07". Medido en el iPad el
 * 2026-08-04 (mismo defecto en las dos plataformas): la pantalla mostraba
 * "30090:13" en TODOS los tickets. La cocina hace UNA cosa con este número
 * —mirarlo de reojo y saber si va tarde— y con cinco dígitos no se puede.
 *
 * Espejo de `KDSTiempo.formatear` en iOS.
 */
internal fun formatElapsedTime(millis: Long): String {
    val s = (millis / 1000).coerceAtLeast(0)
    return when {
        s < 3600 -> "%d:%02d".format(s / 60, s % 60)
        s < 86_400 -> "%dh %02d".format(s / 3600, (s % 3600) / 60)
        else -> "${s / 86_400} d"
    }
}

/**
 * El estado del reparto y su freno, en una línea sobre el tablero.
 *
 * Tres estados y NINGUNO se ve igual, a propósito:
 *  · Recibiendo   → botón para frenar.
 *  · Pausado con reloj (lo pidió alguien del piso) → cuenta regresiva + reanudar.
 *  · Pausado SIN reloj (lo pidió el dueño desde el dashboard) → se ve, se explica, y NO
 *    trae botón. Desde el piso no se reabre lo que el dueño cerró — y una cuenta regresiva
 *    que no corre sería peor que nada, porque prometería una reactivación que no va a pasar.
 */
@Composable
private fun BarraReparto(
    canal: CanalReparto,
    ahora: Long,
    onPausar: () -> Unit,
    onReanudar: () -> Unit,
) {
    val restante = canal.pausadoHasta?.let { hasta ->
        runCatching { java.time.Instant.parse(hasta).toEpochMilli() - ahora }.getOrNull()
    }

    val (fondo, texto) = when {
        !canal.pausado -> MaterialTheme.colorScheme.surface to "Reparto recibiendo pedidos"
        restante != null && restante > 0 -> {
            val minutos = (restante / 60_000).toInt()
            val segundos = ((restante / 1000) % 60).toInt()
            MaterialTheme.colorScheme.tertiaryContainer to
                "Reparto en pausa · se reanuda en %d:%02d".format(minutos, segundos)
        }
        else -> MaterialTheme.colorScheme.errorContainer to "Reparto pausado por el administrador"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(fondo)
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = texto, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))

        when {
            !canal.pausado -> OutlinedButton(onClick = onPausar) { Text("Me saturé") }
            restante != null && restante > 0 -> TextButton(onClick = onReanudar) { Text("Ya estamos al día") }
            // Pausa del dueño: sin botón, a propósito.
            else -> Unit
        }
    }
}

/**
 * Cuánto frenar. Son las MISMAS cuatro opciones que acepta el servidor
 * (`SNOOZE_MINUTOS_VALIDOS`), espejadas por valor exacto: una quinta aquí daría un 400 que
 * el cocinero no puede interpretar.
 *
 * No hay "indefinido" a propósito. El modo de fallo de este patrón está documentado —en la
 * comunidad de Square, "pause stuck"—: alguien pausa a media cena, se le olvida, y el
 * negocio amanece apagado. Toda pausa desde el piso caduca sola.
 */
private val DURACIONES_PAUSA = listOf(20 to "20 minutos", 40 to "40 minutos", 60 to "1 hora", 120 to "2 horas")
