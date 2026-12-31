package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.theme.LocalEsOscuro
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.CallMerge
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.TableRestaurant
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.AvoqadoErrorToast
import com.avoqado.pos.designsystem.components.PlanGateScreen
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.clicDerecho
import com.avoqado.pos.designsystem.components.sinTeclasDeClic
import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.OnSurfaceDark
import com.avoqado.pos.designsystem.theme.OutlineVariantDark
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.designsystem.theme.SurfaceDark
import com.avoqado.pos.designsystem.theme.SurfaceVariantDark
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.domain.FloorLayoutBuilder
import com.avoqado.pos.tables.domain.MesaBorrada
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import com.avoqado.pos.tables.domain.claveDeSeleccion
import com.avoqado.pos.tables.domain.destinosDeMover
import com.avoqado.pos.tables.domain.etiqueta
import com.avoqado.pos.tables.domain.etiquetasParaElegir
import com.avoqado.pos.tables.domain.mesaSeleccionada
import java.util.Locale
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarHost
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import com.avoqado.pos.tables.domain.NivelDeEspera
import com.avoqado.pos.tables.domain.cuentaMasVieja
import com.avoqado.pos.tables.domain.horaDeApertura
import com.avoqado.pos.tables.domain.nivelDeEspera
import com.avoqado.pos.tables.data.TableTimeColors

// Status palette (floor plan), Square-style: occupied = solid dark block with
// light text + elapsed h:mm timer; free = flat light gray; reserved = amber.
internal val OccupiedColor = Color(0xFF1A1A1A)
internal val ReservedColor = Color(0xFFE8A33D)
internal val FreeFill = Color(0xFFEDEDED)
internal val FreeBorder = Color(0xFFC9C9C9)
/** Colores de mesa por tiempo: la cuenta más vieja pasó el límite naranja o el rojo de la sucursal. */
internal val EsperaNaranja = Color(0xFFC2410C)
internal val EsperaRoja = Color(0xFFB91C1C)

/** Relleno, letra y borde de una mesa (plano y lista); seleccionada y reservada cambian sólo el borde. */
internal data class TableColors(val fill: Color, val content: Color, val border: Color)

/**
 * En oscuro la paleta se invierte, como iOS (`Color.primary` / `systemGray5` / `systemGray3`): la ocupada clara con letra
 * oscura y la libre gris oscuro con letra clara. Con los colores de claro, la ocupada medía 1.08:1 contra el área oscura y
 * casi desaparecía (D1, prueba real del 9-oct). En claro, la de siempre.
 */
internal fun tableColors(occupied: Boolean, dark: Boolean, nivel: NivelDeEspera = NivelDeEspera.NORMAL): TableColors = when {
    // Colores de mesa por tiempo: el mismo naranja y rojo en claro y en oscuro, con letra blanca (contraste ≥ 4.5).
    occupied && nivel == NivelDeEspera.ROJO -> TableColors(EsperaRoja, Color.White, EsperaRoja)
    occupied && nivel == NivelDeEspera.NARANJA -> TableColors(EsperaNaranja, Color.White, EsperaNaranja)
    occupied && dark -> TableColors(OnSurfaceDark, SurfaceDark, OnSurfaceDark)
    occupied -> TableColors(OccupiedColor, Color.White, OccupiedColor)
    dark -> TableColors(SurfaceVariantDark, OnSurfaceDark, OutlineVariantDark)
    else -> TableColors(FreeFill, Color(0xFF1A1A1A), FreeBorder)
}

/**
 * "0:03" = 3 minutes, "1:12" = 1h12m — Square's exact elapsed format on the
 * canvas. [nowMs] is a ticking clock so the label refreshes while on screen.
 */
internal fun elapsedLabel(createdAt: String?, nowMs: Long): String? {
    // El mismo parseo que la etiqueta del lector de pantalla (un solo lugar, enmienda A4).
    val minutes = FloorLayoutBuilder.minutesSince(createdAt, nowMs) ?: return null
    val hours = minutes / 60
    // Pasado un día, "116:03" deja de comunicar (se lee como 116 minutos) y
    // además ESCONDE el problema real: una mesa lleva días sin cerrarse.
    // Mostrar "4d 20h" lo hace evidente de un vistazo.
    if (hours >= 24) return "${hours / 24}d ${hours % 24}h"
    return "$hours:${String.format(Locale.US, "%02d", minutes % 60)}"
}

/**
 * Shared 30s clock for the floor's timers. Con [ajuste] nuevo vuelve a leer la hora en ese momento: si el dueño baja los
 * minutos con la mesa ya pasada, el color cambia al llegar el ajuste y no hasta 30 s después (Codex código r1 #3).
 */
@Composable
internal fun rememberFloorClock(ajuste: TableTimeColors? = null): Long {
    val now = androidx.compose.runtime.produceState(initialValue = System.currentTimeMillis(), ajuste) {
        value = System.currentTimeMillis()
        while (true) {
            kotlinx.coroutines.delay(30_000)
            value = System.currentTimeMillis()
        }
    }
    return now.value
}

/**
 * D20: el aviso con qué hacer sale una sola vez y es largo: 2.2 s no alcanzan para leerlo (visto en la D3). hz:dcc82294:D6: tampoco lo que
 * el SERVIDOR no aceptó con la mesa ya cerrada, que llega solo y dice de qué mesa es y por qué.
 */
internal fun duracionDelRojoEnElPlano(pista: String?, mensaje: String): Long = if (pista != null || mensaje.length > 30) maxOf(6_000L, tiempoDeLeer(mensaje + pista.orEmpty())) else 2_200L

/** hz:dcc82294:D6: en el plano se pueden juntar los avisos de varias cuentas. */
internal fun tiempoDeLeer(mensaje: String): Long = mensaje.length * 60L

/**
 * TABLE_SERVICE (PRO) — Square-style floor plan. Tapping a table opens the
 * DEDICATED table screen ([onOpenTableOrder] → TableOrderScreen: grid + the
 * two-card check panel). Paying still rides the register's proven PAYING seam
 * ([onGoToCheckout] → Cobrar tab).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TablesScreen(
    onGoToCheckout: () -> Unit = {},
    onOpenTableOrder: () -> Unit = {},
    isTablet: Boolean = false,
    viewModel: TablesViewModel = hiltViewModel(),
) {
    // TABLE_SERVICE (PRO) — mirror of the server gate by exact code name.
    if (!viewModel.planManager.hasFeature("TABLE_SERVICE")) {
        PlanGateScreen(
            featureName = "Servicio de mesas",
            requiredTierLabel = viewModel.planManager.requiredTierLabel("TABLE_SERVICE") ?: "Pro",
            tier = viewModel.planManager.requiredTier("TABLE_SERVICE"),
        )
        return
    }

    val tables by viewModel.tables.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val falloSinMesas by viewModel.falloSinMesas.collectAsState()
    val ajusteDeColores by viewModel.tableTimeColors.collectAsState()
    val selectedTableId by viewModel.selectedTableId.collectAsState()

    // Modo de selección múltiple del plano (Square: "Seleccionar cheques").
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var showBulkAnular by remember { mutableStateOf(false) }
    var showBulkCortesia by remember { mutableStateOf(false) }
    var showBulkAsignar by remember { mutableStateOf(false) }
    var showBulkMover by remember { mutableStateOf(false) }
    var showBulkUnir by remember { mutableStateOf(false) }
    val actionMessage by viewModel.actionMessage.collectAsState()
    val numeroDelMensaje by viewModel.numeroDelMensaje.collectAsState()
    // El aviso lo pinta el DESIGN SYSTEM, igual que en la pantalla del cheque:
    // centrado, rojo cuando es un fallo, y con subtítulo para decir qué hacer.
    // El `SnackbarHost` crudo salía gris —igual un éxito que un rechazo— y
    // descentrado. El consumo va en el `onDismiss`, nunca antes de pintar.
    val actionIsError by viewModel.actionIsError.collectAsState()
    val actionHint by viewModel.actionHint.collectAsState()
    val actionEsAviso by viewModel.actionEsAviso.collectAsState()
    val loteEnCurso by viewModel.loteEnCurso.collectAsState()
    val bulkCtx = androidx.compose.ui.platform.LocalContext.current
    fun exitSelection() { selectionMode = false; selectedIds = emptySet() }

    val layout by viewModel.layout.collectAsState()
    // Cuenta con nombre: una tarjeta de «Sin mesa» se selecciona por SU cuenta (Arreglo #3); una mesa del plano, por su id.
    val selectedOccupied = tables.filter { !it.isTabSlot && it.id in selectedIds && it.isOccupied } +
        layout.cuentasSinMesa.map { it.first }.filter { it.claveDeSeleccion() in selectedIds }
    // Arreglo #8: el contador «N/M ocupadas» es de las mesas del plano; las fichas no cuentan.
    val mesasDelPlano = tables.filterNot { it.isTabSlot }
    // Codex r5 #4 y permisos 4e-5: «+ Abrir cuenta» con el permiso de abrir mesa (`tables:update`) o con «PIN de gerente»; si no, no se ofrece.
    val muestraAbrirCuenta by viewModel.muestraAbrirCuenta.collectAsState()
    val abrirCuenta: (() -> Unit)? = if (muestraAbrirCuenta || viewModel.puedeAbrirCuenta) viewModel::empezarAbrirCuenta else null
    // Codex r5 (antes de unir): lo que el diálogo de Unir o Anular muestra y confirma se guarda al abrirlo; un acuse que cambia el id de
    // una cuenta mientras tanto ya no la saca del diálogo (el ViewModel actúa con su id de ahora).
    // r7: TODO lo seleccionado (mesas del plano y fichas) con la cuenta que se eligió; el ViewModel revisa, justo antes de cada petición, que
    // esa cuenta siga viva donde estaba (nunca toma «la que esté ahora en la mesa»). H74: también Mover, Asignar y Cortesía.
    var seleccionDelDialogo by remember { mutableStateOf<List<DiningTable>>(emptyList()) }
    val avisoDeIsla by viewModel.avisoDeIsla.collectAsState()
    val rememberedTab by viewModel.rememberedTab.collectAsState()
    // Tablet con plano ⇒ el lienzo; tablet sin plano y teléfono ⇒ la lista con pestañas (spec 2026-10-09 §4.2-4.3).
    val showPlan = isTablet && layout.hasPlan
    val activeTabKey = FloorLayoutBuilder.pickActiveTab(if (showPlan) layout.tabs else layout.listTabs, rememberedTab)
    // El plano se arma fuera del hilo principal: si las mesas ya llegaron y el armado todavía no (un cuadro), no se pinta
    // «No hay mesas en esta área» ni el aviso de armar el plano. Con mesas, la lista siempre tiene al menos una pestaña.
    val layoutAlDia = layoutAlDia(tables, layout)
    var showUnplaced by remember { mutableStateOf(false) }
    // La hoja «sin acomodar» no se queda abierta y vacía (se acomodaron todas, o ya no hay plano).
    val hayQueAcomodar = showPlan && layout.unplaced.isNotEmpty()
    LaunchedEffect(hayQueAcomodar) { if (!hayQueAcomodar) showUnplaced = false }
    // D26: una mesa borrada en el panel con cuenta viva sale del plano: se avisa una vez, con «Ver» que abre «Sin acomodar».
    LaunchedEffect(showPlan, layout.unplaced) { if (showPlan) viewModel.avisarMesasBorradas(layout.unplaced) }
    val mesasBorradas by viewModel.mesasBorradas.collectAsState()
    // Se arma con «Sin acomodar» de ahora: si ya se cobraron o movieron todas, el aviso se va solo (Codex r1 #2).
    val avisoDeMesaBorrada = if (showPlan) MesaBorrada.aviso(mesasBorradas, layout.unplaced) else null
    LaunchedEffect(mesasBorradas, avisoDeMesaBorrada) {
        if (mesasBorradas.isNotEmpty() && avisoDeMesaBorrada == null) viewModel.consumeMesasBorradas()
    }

    // Square's flow: tapping an OCCUPIED table goes STRAIGHT to the
    // table screen (no intermediate sheet); long-press keeps the check
    // sheet (cobrar/imprimir/anular). Free tables still open the covers
    // sheet on tap. (Plano en el POS: mismas dos acciones, ahora también desde la hoja «sin acomodar».)
    val onTableTap: (DiningTable) -> Unit = { t ->
        if (selectionMode) {
            if (t.isOccupied) {
                val clave = t.claveDeSeleccion()
                selectedIds = if (clave in selectedIds) selectedIds - clave else selectedIds + clave
            }
        } else if (t.isOccupied) {
            // Entra SIEMPRE a la cuenta principal de la mesa (Square no
            // interpone un modal): si hay varias, se cambia desde el
            // selector de la barra de contexto dentro del cheque.
            viewModel.startOrdering(t, onReady = onOpenTableOrder)
        } else {
            viewModel.selectTable(t.id)
        }
    }
    // Una tarjeta de ficha abre la hoja de SU cuenta (Arreglo #3); una mesa del plano, la de siempre.
    val onTableLongPress: (DiningTable) -> Unit = { viewModel.selectTable(it.id, it.primaryCheck?.id?.takeIf { _ -> it.isTabSlot }) }

    // Consulta sólo con la pantalla abierta y en primer plano (spec §4.1). Al volver de segundo plano entra de nuevo:
    // pinta lo guardado y pide lo fresco.
    LifecycleResumeEffect(Unit) {
        viewModel.startPolling()
        onPauseOrDispose { viewModel.stopPolling() }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = AvoqadoTheme.spacing.lg),
    ) {
        if (showPlan) {
            FloorTopBar(
                tabs = layout.tabs,
                activeKey = activeTabKey,
                onSelectTab = viewModel::selectTab,
                unplacedCount = layout.unplaced.size,
                onShowUnplaced = { showUnplaced = true },
                selectionMode = selectionMode,
                selectedCount = selectedOccupied.size,
                occupiedCount = mesasDelPlano.count { it.isOccupied },
                totalCount = mesasDelPlano.size,
                isLoading = isLoading,
                onRefresh = { viewModel.refresh() },
                onAcciones = { selectionMode = true },
                onListo = { exitSelection() },
                onAbrirCuenta = abrirCuenta,
            )
        } else {
            TablesHeader(
                selectionMode = selectionMode,
                selectedCount = selectedOccupied.size,
                occupiedCount = mesasDelPlano.count { it.isOccupied },
                totalCount = mesasDelPlano.size,
                isLoading = isLoading,
                onAcciones = { selectionMode = true },
                onListo = { exitSelection() },
                onRefresh = { viewModel.refresh() },
                onAbrirCuenta = abrirCuenta,
            )
            if (tables.isNotEmpty()) {
                FloorAreaTabs(
                    tabs = layout.listTabs,
                    activeKey = activeTabKey,
                    onSelect = viewModel::selectTab,
                    modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
                )
            }
        }

        // D6: gris y sin botones (estado normal del WiFi, no un error); nunca frena nada. Mismo estilo que «Arma el plano…».
        avisoDeIsla?.let { linea ->
            Text(
                text = linea,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
            )
        }

        if (tables.isEmpty() && !isLoading) {
            val fallo = falloSinMesas
            if (fallo != null) {
                // hz:133bb4b6:D2: la sucursal puede tener mesas que este aparato nunca bajó: no se dice «No hay mesas».
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    com.avoqado.pos.designsystem.components.AvisoDeLecturaFallida(
                        fallo = fallo,
                        textos = textosDeMesasSinCargar(fallo),
                        onReintentar = { viewModel.refresh() },
                    )
                }
            } else EmptyFloor()
        } else {
            if (showPlan) {
                if (layout.overLimit) {
                    Text(
                        text = "Este plano tiene más piezas de las que el POS puede mostrar. Revísalo en tu computadora.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
                    )
                }
                val tab = layout.tabs.firstOrNull { it.key == activeTabKey }
                // Cuenta con nombre: el lienzo y, a su derecha, la columna «Sin mesa» con las cuentas de las fichas.
                Row(modifier = Modifier.weight(1f).padding(bottom = AvoqadoTheme.spacing.md)) {
                    if (tab != null) {
                        FloorPlanCanvas(
                            tab = tab,
                            placed = layout.placedByTab[tab.key].orEmpty(),
                            elements = layout.elementsByTab[tab.key].orEmpty(),
                            selectedIds = if (selectionMode) selectedIds else emptySet(),
                            onTap = onTableTap,
                            onLongPress = onTableLongPress,
                            ajuste = ajusteDeColores,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    if (layout.hayFichas) {
                        ColumnaSinMesa(
                            cuentas = layout.cuentasSinMesa,
                            selectedKeys = if (selectionMode) selectedIds else emptySet(),
                            onTap = onTableTap,
                            onLongPress = onTableLongPress,
                            onAbrirCuenta = abrirCuenta,
                            ajuste = ajusteDeColores,
                        )
                    }
                }
            } else {
                if (isTablet && !layout.hasPlan && mesasDelPlano.isNotEmpty() && layoutAlDia && viewModel.canConfigureTables) {
                    Text(
                        text = "Arma el plano en tu computadora: Configuración › Mesas y plano",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
                    )
                }
                if (tables.isEmpty() || !layoutAlDia) {
                    Spacer(modifier = Modifier.weight(1f)) // primera carga sin nada guardado, o el armado va un cuadro atrás
                } else if (activeTabKey == FloorLayoutBuilder.SIN_MESA_KEY) {
                    PestanaSinMesa(
                        cuentas = layout.cuentasSinMesa,
                        selectedKeys = if (selectionMode) selectedIds else emptySet(),
                        onTap = onTableTap,
                        onLongPress = onTableLongPress,
                        onAbrirCuenta = abrirCuenta,
                        ajuste = ajusteDeColores,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    TableAreaList(
                        tables = activeTabKey?.let { layout.listByTab[it] }.orEmpty(),
                        onTap = onTableTap,
                        onLongPress = onTableLongPress,
                        selectedIds = if (selectionMode) selectedIds else emptySet(),
                        ajuste = ajusteDeColores,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            loteEnCurso?.let { LoteEnCurso(it) }
            if (selectionMode) {
                BulkActionBar(
                    selectedCount = selectedOccupied.size,
                    enabled = loteEnCurso == null,
                    onUnir = { seleccionDelDialogo = selectedOccupied; showBulkUnir = true },
                    onMover = { seleccionDelDialogo = selectedOccupied; showBulkMover = true },
                    onAsignar = { seleccionDelDialogo = selectedOccupied; showBulkAsignar = true },
                    onAnular = { seleccionDelDialogo = selectedOccupied; showBulkAnular = true },
                    onCortesia = { seleccionDelDialogo = selectedOccupied; showBulkCortesia = true },
                )
            }
        }
    }

        // El resultado de una acción masiva se ancla abajo, dentro de la app: un
        // Toast lo dibuja el sistema fuera y en la Sunmi con pantalla de cliente
        // no hay garantía de en cuál de las dos aparece.
        actionMessage?.let { mensaje ->
            val numero = numeroDelMensaje
            if (actionIsError) {
                // Como en la mesa: un rojo que llega encima de otro empieza su propio tiempo, aunque diga lo mismo.
                androidx.compose.runtime.key(numero, mensaje) {
                    AvoqadoErrorToast(
                        message = mensaje,
                        subtitle = actionHint,
                        onDismiss = { viewModel.consumeActionMessage(mensaje, numero) },
                        durationMs = duracionDelRojoEnElPlano(actionHint, mensaje),
                    )
                }
            } else if (actionEsAviso) {
                // Ola 8: «Se aplicará al sincronizar» es un estado normal de la cola: gris, ni éxito ni error.
                androidx.compose.runtime.key(numero, mensaje) {
                    com.avoqado.pos.designsystem.components.AvoqadoWarningToast(
                        message = mensaje,
                        onDismiss = { viewModel.consumeActionMessage(mensaje, numero) },
                        durationMs = maxOf(4000L, tiempoDeLeer(mensaje)),
                        sinRed = true,
                    )
                }
            } else {
                // Cada uno monta el suyo: con el reloj del anterior, quitaría un mensaje que ya no es el de la pantalla.
                androidx.compose.runtime.key(mensaje) {
                    AvoqadoSuccessToast(
                        message = mensaje,
                        onDismiss = { viewModel.consumeActionMessage(mensaje, numero) },
                        // H64: al asignar puede llevar los renglones de las mesas con varias cuentas; 1.6 s no alcanzan para leerlos.
                        durationMs = if (mensaje.length > 60) 6000L else 1600L,
                    )
                }
            }
        }
    }

    if (showBulkUnir) {
        // Hay que elegir CUÁL mesa se queda con la cuenta: el server cierra las
        // otras, así que la decisión no puede ser implícita.
        AvoqadoDialog(
            title = "Unir ${seleccionDelDialogo.size} cuentas",
            description = "¿En qué mesa se queda la cuenta? Las otras mesas se liberan y TODOS sus productos pasan a ella, en una sola cuenta.",
            onDismiss = { showBulkUnir = false },
        ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                val seleccion = seleccionDelDialogo
                // Codex r5 #9: dos «Juan» se distinguen por su lugar y folio, como las tarjetas.
                val etiquetas = etiquetasParaElegir(seleccion)
                seleccion.forEachIndexed { i, table ->
                    TextButton(
                        onClick = {
                            showBulkUnir = false
                            val sources = seleccion.filter { it.claveDeSeleccion() != table.claveDeSeleccion() }
                            var enCola = 0
                            var sinConfirmar: Throwable? = null
                            viewModel.bulkUnir(table, sources, alEncolar = { enCola = it }, alNoConfirmar = { sinConfirmar = it }) { ok, fail, err ->
                                val msg = textoDeUnirLote(table.etiqueta, ok, enCola, fail, err)
                                // Ola 8: lo encolado no se anuncia como hecho (aviso neutral).
                                viewModel.avisoDeLote(msg, fail, enCola, sinConfirmar)
                                exitSelection()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(etiquetas[i], modifier = Modifier.fillMaxWidth()) }
                }
            }
        }
    }

    if (showBulkAnular) {
        AnularCuentaDialog(
            etiqueta = seleccionDelDialogo.joinToString(", ") { it.etiqueta },
            avisos = avisosDeUnaSolaCuenta(seleccionDelDialogo, "se cancela"),
            onDismiss = { showBulkAnular = false },
            onConfirm = { reason ->
                showBulkAnular = false
                var enCola = 0
                var sinConfirmar: Throwable? = null
                viewModel.bulkAnular(seleccionDelDialogo, reason, alEncolar = { enCola = it }, alNoConfirmar = { sinConfirmar = it }) { ok, fail, motivo ->
                    val msg = textoDeAnularLote(ok, enCola, fail)
                    // El motivo de la primera que falló va como PISTA: con fila enfrente lo que
                    // hace falta es el siguiente movimiento, no sólo el conteo. Ola 8: lo encolado, aviso neutral.
                    viewModel.avisoDeLote(msg, fail, enCola, sinConfirmar, motivo)
                }
                exitSelection()
            },
        )
    }

    if (showBulkCortesia) {
        CortesiaDialog(
            productName = "lo de ${seleccionDelDialogo.joinToString(", ") { it.etiqueta }}",
            avisos = avisosDeUnaSolaCuenta(seleccionDelDialogo, "se da de cortesía"),
            onDismiss = { showBulkCortesia = false },
            onConfirm = { reason ->
                showBulkCortesia = false
                var enCola = 0
                var sinConfirmar: Throwable? = null
                viewModel.bulkCortesia(seleccionDelDialogo, reason, alEncolar = { enCola = it }, alNoConfirmar = { sinConfirmar = it }) { ok, fail, motivo ->
                    viewModel.avisoDeLote(textoDeCortesiaLote(ok, enCola, fail), fail, enCola, sinConfirmar, motivo)
                }
                exitSelection()
            },
        )
    }

    if (showBulkAsignar) {
        val cartVM: com.avoqado.pos.pos.presentation.cart.CartViewModel = hiltViewModel()
        androidx.compose.runtime.LaunchedEffect(Unit) { cartVM.fetchStaff() }
        val staffOptions by cartVM.staffOptions.collectAsState()
        val isStaffLoading by cartVM.isStaffLoading.collectAsState()
        val staffError by cartVM.staffError.collectAsState()
        com.avoqado.pos.pos.presentation.cart.StaffSelectorSheet(
            staff = staffOptions,
            selectedStaffId = "",
            isLoading = isStaffLoading,
            error = staffError,
            onStaffSelected = { staff ->
                showBulkAsignar = false
                var enCola = 0
                var sinConfirmar: Throwable? = null
                val mesas = seleccionDelDialogo
                viewModel.bulkAsignar(mesas, staff.id, alEncolar = { enCola = it }, alNoConfirmar = { sinConfirmar = it }) { ok, fail, motivo ->
                    val msg = textoDeAsignarLote(staff.fullName, ok, enCola, fail, mesas)
                    // D24: lo encolado (sin red) es aviso neutral, no «asignadas»; un rechazo, fallo.
                    viewModel.avisoDeLote(msg, fail, enCola, sinConfirmar, motivo)
                }
                exitSelection()
            },
            onDismiss = { showBulkAsignar = false },
        )
    }

    if (showBulkMover) {
        val source = seleccionDelDialogo.firstOrNull()
        // Mover nunca ofrece fichas de barra (para eso está Unir).
        val freeTables = destinosDeMover(tables).sortedWith(FloorLayoutBuilder.ordenNatural()) // develop: orden natural (M2 antes que M10)
        if (source != null) {
            AvoqadoDialog(
                title = "Mover cuenta — ${source.etiqueta}",
                description = avisosDeUnaSolaCuenta(listOf(source), "se mueve").firstOrNull(),
                onDismiss = { showBulkMover = false },
            ) {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    freeTables.forEach { t ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showBulkMover = false
                                    var sinConfirmar: Throwable? = null
                                    viewModel.bulkMover(source, t.id, alNoConfirmar = { sinConfirmar = it }) { ok, msg ->
                                        // D19: lo encolado (sin red) es aviso neutral, no «movida»; un rechazo, fallo. D28: sin confirmar, gris.
                                        when {
                                            !ok -> viewModel.showError(msg, causa = sinConfirmar)
                                            msg == com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR -> viewModel.showAviso(msg)
                                            else -> viewModel.showMessage(msg)
                                        }
                                    }
                                    exitSelection()
                                }
                                .padding(vertical = AvoqadoTheme.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(etiquetaDeMesa(t.number) + (t.areaName?.let { " · $it" } ?: ""))
                        }
                    }
                    if (freeTables.isEmpty()) Text("No hay mesas libres.")
                }
            }
        }
    }

    VentanaAbrirCuenta(viewModel, onAbierta = onOpenTableOrder)

    if (showUnplaced && hayQueAcomodar) {
        UnplacedTablesSheet(
            tables = layout.unplaced,
            selectionMode = selectionMode,
            selectedIds = if (selectionMode) selectedIds else emptySet(),
            onTap = onTableTap,
            onLongPress = onTableLongPress,
            onDismiss = { showUnplaced = false },
            ajuste = ajusteDeColores,
        )
    }

    // Codex r1 #4: espera a que se vaya el aviso de acciones (p. ej. el rojo de D20, «No se pudo abrir…»); no se le encima.
    avisoDeMesaBorrada?.takeIf { actionMessage == null }?.let { texto ->
        com.avoqado.pos.designsystem.components.AvoqadoWarningToast(
            message = texto,
            onDismiss = { viewModel.consumeMesasBorradas() },
            primaryLabel = "Ver",
            onPrimary = {
                viewModel.consumeMesasBorradas()
                showUnplaced = true
            },
            secondaryLabel = "Cerrar",
        )
    }

    // hz:ffa5d034:D1: la ronda cuya comanda no salió cuando el mesero ya había regresado al plano. Espera a los otros dos avisos y a
    // que termine de seleccionar cheques; con una hoja o un diálogo abierto, el propio aviso espera.
    if (actionMessage == null && avisoDeMesaBorrada == null && !selectionMode) {
        com.avoqado.pos.printing.presentation.AvisoDeComandaEnElPlano()
    }

    if (selectedTableId != null) {
        val selectedOrderId by viewModel.selectedOrderId.collectAsState()
        val table = mesaSeleccionada(tables, selectedTableId, selectedOrderId)
        if (table != null) {
            AvoqadoModalBottomSheet(
                onDismissRequest = { viewModel.selectTable(null) },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            ) {
                com.avoqado.pos.designsystem.components.ImmersiveWindow()
                TableCheckSheet(
                    table = table,
                    viewModel = viewModel,
                    onGoToCheckout = onGoToCheckout,
                    onOpenTableOrder = onOpenTableOrder,
                )
            }
        }
    }
}

private fun seAplicaran(enCola: Int) = Plurales.contar(enCola, "se aplicará al sincronizar", "se aplicarán al sincronizar")

/** El resultado de un lote: «2 cuentas canceladas, 1 se aplicará al sincronizar, 1 falló». Lo encolado se cuenta aparte, nunca como hecho. */
private fun textoDeLote(una: String, varias: String, ok: Int, enCola: Int, fail: Int): String = listOfNotNull(
    Plurales.contar(ok, "cuenta $una", "cuentas $varias").takeIf { ok > 0 || enCola == 0 },
    seAplicaran(enCola).takeIf { enCola > 0 },
    Plurales.contar(fail, "falló", "fallaron").takeIf { fail > 0 },
).joinToString(", ")

/**
 * D24: «2 cuentas asignadas a Ana, 1 se aplicará al sincronizar»; sin respuesta del SERVIDOR no se dice «asignadas». H64: al final, los
 * [avisosDeUnaSolaCuenta] de [mesas], si todas pasaron (con un fallo no se sabe cuál fue).
 */
internal fun textoDeAsignarLote(nombre: String, ok: Int, enCola: Int, fail: Int, mesas: List<DiningTable> = emptyList()): String {
    val resultado = textoDeLote("asignada a $nombre", "asignadas a $nombre", ok, enCola, fail)
    val avisos = if (ok + enCola < mesas.size) emptyList() else avisosDeUnaSolaCuenta(mesas, if (enCola > 0) "se asigna" else "se asignó")
    return if (avisos.isEmpty()) resultado else "$resultado. ${avisos.joinToString(" ")}"
}

/** hz:95925cb6:D2: el resultado de «Cortesía» en lote; lo encolado sin red se cuenta aparte, nunca como cortesía ya dada. */
internal fun textoDeCortesiaLote(ok: Int, enCola: Int, fail: Int): String = textoDeLote("de cortesía", "de cortesía", ok, enCola, fail)

/** Ola 8: el resultado de «Anular» en lote; lo encolado se cuenta aparte (se aplicará al sincronizar), nunca como anulado. */
internal fun textoDeAnularLote(ok: Int, enCola: Int, fail: Int): String = textoDeLote("cancelada", "canceladas", ok, enCola, fail)

/**
 * El aviso de un lote del plano (Unir, Anular, Cortesía, Asignar). hz:a3cf9914:D28: gana el fallo real (Dudas #8); si sólo quedó alguna
 * sin confirmar (se mandó con el PIN y se perdió la respuesta), [TablesViewModel.showError] con su causa lo dice en gris y recarga.
 */
internal fun TablesViewModel.avisoDeLote(msg: String, fail: Int, enCola: Int, sinConfirmar: Throwable?, motivo: String? = null) = when {
    fail > 0 -> showError(msg, motivo)
    sinConfirmar != null -> showError(msg, causa = sinConfirmar)
    enCola > 0 -> showAviso(msg)
    else -> showMessage(msg)
}

/** Ola 8: el resultado de «Unir»; lo encolado no se anuncia como unido. La etiqueta del destino ya dice «Mesa 7», «Bar 1» o «Juan». */
internal fun textoDeUnirLote(destino: String, ok: Int, enCola: Int, fail: Int, err: String?): String = when {
    fail == 0 && enCola == 0 -> "Cuentas unidas en $destino"
    fail == 0 && ok == 0 -> com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
    fail == 0 -> "${Plurales.contar(ok, "cuenta unida", "cuentas unidas")} en $destino, ${seAplicaran(enCola)}"
    ok == 0 && enCola == 0 -> err ?: "No se pudieron unir"
    else -> Plurales.contar(ok, "cuenta unida", "cuentas unidas") + (if (enCola > 0) ", ${seAplicaran(enCola)}" else "") + ", $fail no: ${err ?: "error"}"
}

/**
 * El armado del plano ya alcanzó a las mesas (va fuera del hilo principal: un cuadro atrás no pinta «No hay mesas»). Un negocio con
 * SÓLO fichas no tiene renglones en la lista, pero sí su pestaña «Sin mesa».
 */
internal fun layoutAlDia(tables: List<DiningTable>, layout: com.avoqado.pos.tables.domain.FloorLayout): Boolean =
    tables.isEmpty() || layout.listByTab.isNotEmpty() || layout.hayFichas

// MARK: - Empty state

/** hz:133bb4b6:D2: lo que dice Mesas cuando no pudo cargar las mesas de la sucursal y no tiene nada guardado de ella. */
internal fun textosDeMesasSinCargar(fallo: com.avoqado.pos.core.data.network.FalloDeLectura) = when (fallo) {
    com.avoqado.pos.core.data.network.FalloDeLectura.SIN_RED -> com.avoqado.pos.designsystem.components.TextosDeLecturaFallida(
        "Sin conexión", "No se pudieron cargar las mesas de esta sucursal. Toca «Reintentar» cuando vuelva la conexión.")
    com.avoqado.pos.core.data.network.FalloDeLectura.SERVIDOR -> com.avoqado.pos.designsystem.components.TextosDeLecturaFallida(
        "No se pudieron cargar las mesas", "El servidor no respondió bien. Toca «Reintentar» en un momento.")
}

@Composable
private fun EmptyFloor() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Filled.TableRestaurant,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
        )
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
        Text(
            text = "No hay mesas configuradas",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "Crea las mesas de tu restaurante desde el dashboard",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

// MARK: - Encabezado (teléfono y tablet sin plano): el de siempre

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TablesHeader(
    selectionMode: Boolean,
    selectedCount: Int,
    occupiedCount: Int,
    totalCount: Int,
    isLoading: Boolean,
    onAcciones: () -> Unit,
    onListo: () -> Unit,
    onRefresh: () -> Unit,
    /** Null: no se ofrece ([TablesViewModel.muestraAbrirCuenta]). */
    onAbrirCuenta: (() -> Unit)?,
) {
    val angosta = AvoqadoTheme.adaptive.sizeClass == AvoqadoAdaptiveSizeClass.Compact
    val conteo = when {
        !selectionMode -> "$occupiedCount/$totalCount ocupadas".takeIf { totalCount > 0 }
        selectedCount == 0 -> "Ninguna seleccionada"
        selectedCount == 1 -> "1 seleccionada"
        else -> "$selectedCount seleccionadas"
    }
    // hz:9a3fa1e1:D4: en 360 dp el conteo va DEBAJO del título, no en su fila: con los botones al lado, al título no le quedaba ancho y
    // «Mesas» salía una letra por renglón. Con la letra grande del aparato ni así caben: los botones bajan a la fila de abajo.
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (angosta) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.lg),
        horizontalArrangement = Arrangement.End,
    ) {
        Column(modifier = Modifier.weight(1f).align(Alignment.CenterVertically)) {
            Text(
                text = if (selectionMode) "Seleccionar cuentas" else "Mesas",
                style = if (angosta) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                softWrap = selectionMode, // «Mesas» es una palabra: partirla es partir sus letras
            )
            if (angosta && conteo != null) Text(conteo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(modifier = Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically) {
            if (!angosta) {
                if (conteo != null) Text(
                    text = conteo,
                    style = if (selectionMode) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.width(if (selectionMode) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.sm))
            }
            if (selectionMode) {
                // Las acciones viven ABAJO (BulkActionBar): aquí sólo la salida.
                TextButton(onClick = onListo) { Text("Listo") }
            } else {
                if (onAbrirCuenta != null) TextButton(onClick = onAbrirCuenta) { Text(TEXTO_ABRIR_CUENTA) }
                TextButton(onClick = onAcciones) { Text("Acciones") }
                if (isLoading) {
                    // Mide lo mismo que el botón: si no, «Acciones» se movía bajo el dedo al actualizar.
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) }
                } else {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Actualizar")
                    }
                }
            }
        }
    }
}

// MARK: - Acciones masivas

/** hz:95925cb6:D16: lo que dice el plano mientras corre un lote; con una sola cuenta, sin conteo. */
internal fun textoDeLoteEnCurso(i: Int, total: Int): String = if (total <= 1) "Procesando…" else "Procesando $i de $total…"

@Composable
private fun LoteEnCurso(texto: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = AvoqadoTheme.spacing.sm),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
        Text(text = texto, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * Acciones masivas del plano (estilo Square): abajo, con icono y etiqueta, no
 * apretadas contra el título. Cada acción dice POR QUÉ está deshabilitada en
 * vez de solo verse gris — "Mover" pide exactamente una mesa y "Unir" al menos
 * dos, y eso no se adivina viendo un botón apagado.
 */
@Composable
internal fun BulkActionBar(
    selectedCount: Int,
    /** hz:95925cb6:D16: false mientras corre un lote. */
    enabled: Boolean,
    onUnir: () -> Unit,
    onMover: () -> Unit,
    onAsignar: () -> Unit,
    onAnular: () -> Unit,
    onCortesia: () -> Unit,
) {
    val hasSel = enabled && selectedCount > 0
    Column {
        HorizontalDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = AvoqadoTheme.spacing.sm),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BulkAction("Unir", Icons.AutoMirrored.Filled.CallMerge, enabled && selectedCount >= 2, onUnir)
            BulkAction("Mover", Icons.AutoMirrored.Filled.DriveFileMove, enabled && selectedCount == 1, onMover)
            BulkAction("Asignar", Icons.Filled.Person, hasSel, onAsignar)
            BulkAction("Cortesía", Icons.Filled.CardGiftcard, hasSel, onCortesia)
            BulkAction("Cancelar", Icons.Filled.Cancel, hasSel, onAnular, destructive = true)
        }
    }
}

@Composable
private fun BulkAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    destructive: Boolean = false,
) {
    val tint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
        destructive -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    // En 360 dp y con la letra grande, las cinco no caben con 12 dp a cada lado: a «Cancelar» le quedaban dos letras por renglón (hz:9a3fa1e1:D4).
    val angosta = AvoqadoTheme.adaptive.sizeClass == AvoqadoAdaptiveSizeClass.Compact
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .clickable(enabled = enabled, onClick = onClick)
            .widthIn(min = AvoqadoTheme.dimensions.touchTarget)
            .padding(horizontal = if (angosta) AvoqadoTheme.spacing.xxs else AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(AvoqadoTheme.dimensions.iconLarge))
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
        Text(text = label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

// MARK: - Table visuals

private fun statusColor(table: DiningTable, dark: Boolean): Color = when {
    table.isOccupied -> tableColors(occupied = true, dark = dark).fill
    table.isReserved -> ReservedColor
    else -> Success
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TableCard(table: DiningTable, onTap: () -> Unit, onLongPress: () -> Unit = {}, selected: Boolean = false,
    ajuste: TableTimeColors? = null) {
    // Square-style, same language as the canvas nodes: occupied = solid dark
    // card with light text + "total · h:mm"; free = flat light gray.
    val occupied = table.isOccupied
    val nowMs = rememberFloorClock(ajuste)
    val nivel = nivelDeEspera(table, ajuste, nowMs)
    val colors = tableColors(occupied, LocalEsOscuro.current, nivel)
    val content = colors.content
    val label = etiquetaDeTarjetaDeMesa(table, nowMs, ajuste)
    val angosta = AvoqadoTheme.adaptive.sizeClass == AvoqadoAdaptiveSizeClass.Compact
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(colors.fill)
            .border(
                width = if (selected) 3.dp else if (table.isReserved) 2.dp else 1.dp,
                color = if (selected) Success else if (table.isReserved) ReservedColor else colors.border,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
            )
            .semantics(mergeDescendants = true) {
                contentDescription = label
                role = Role.Button
            }
            .clicDerecho(onLongPress)   // mouse: clic derecho = mantener presionado (D9, 20-nov)
            .combinedClickable(onClick = onTap, onLongClick = onLongPress)
            // En angosto lo ocupado lleva tres renglones (mesa, importe, tiempo): las libres miden lo mismo.
            .then(if (angosta) Modifier.heightIn(min = 74.dp) else Modifier)
            // A los lados, menos: con la letra grande «Mesa M11» se partía en dos renglones y las tarjetas salían disparejas.
            .padding(horizontal = if (angosta) AvoqadoTheme.spacing.xs else AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = etiquetaDeMesa(table.number),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            color = content,
            modifier = Modifier.clearAndSetSemantics { },
        )
        Text(
            text = textoDeTarjetaDeMesa(table, nowMs, angosta),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            // Sobre naranja o rojo, blanco sin transparencia (contraste).
            color = if (nivel == NivelDeEspera.NORMAL) content.copy(alpha = 0.75f) else content,
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

// MARK: - Check sheet (Square's "Check" view)

@Composable
private fun TableCheckSheet(
    table: DiningTable,
    viewModel: TablesViewModel,
    onGoToCheckout: () -> Unit,
    onOpenTableOrder: () -> Unit,
) {
    val actionState by viewModel.actionState.collectAsState()
    val revisandoConCajas by viewModel.revisandoConCajas.collectAsState()
    var covers by remember { mutableIntStateOf(2) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.lg)
            .padding(bottom = AvoqadoTheme.spacing.xxl),
    ) {
        // Header
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = table.etiqueta,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = textoEstadoDeMesa(table, actionState),
                style = MaterialTheme.typography.bodyMedium,
                color = if (!table.isOccupied && !table.isReserved && actionState is TableActionState.OcupadaEnOtraCaja) {
                    tableColors(occupied = true, dark = LocalEsOscuro.current).fill
                } else {
                    statusColor(table, LocalEsOscuro.current)
                },
                fontWeight = FontWeight.SemiBold,
            )
        }
        table.areaName?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

        when (val state = actionState) {
            is TableActionState.Error -> StatusLine(state.message, MaterialTheme.colorScheme.error)
            is TableActionState.OcupadaEnOtraCaja -> StatusLine(state.message, MaterialTheme.colorScheme.error)
            is TableActionState.Success -> StatusLine(state.message, Success)
            else -> {}
        }

        when {
            // ── Free table: covers + open → NORMAL selling flow ─────────
            table.isAvailable -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = AvoqadoTheme.spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Comensales", modifier = Modifier.weight(1f))
                    IconButton(onClick = { if (covers > 1) covers-- }) { Icon(Icons.Filled.Remove, null) }
                    Text("$covers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    IconButton(onClick = { covers++ }) { Icon(Icons.Filled.Add, null) }
                }
                PrimaryButton(
                    text = textoAbrirMesa(actionState, revisandoConCajas),
                    onClick = { viewModel.openTableAndStartOrdering(table, covers, onReady = onOpenTableOrder) },
                    enabled = actionState !is TableActionState.Working,
                    fullWidth = true,
                )
                // Escape de Square: abrir sin contar comensales (barra, para
                // llevar). Sin conteo no hay asientos ni propina por grupo.
                if (ofreceSinComensales(actionState)) {
                    TextButton(
                        onClick = { viewModel.openTableAndStartOrdering(table, 0, onReady = onOpenTableOrder) },
                        enabled = actionState !is TableActionState.Working,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Sin comensales") }
                }
            }

            // ── Occupied: check summary + the 3 Square actions ───────────
            table.isOccupied -> {
                cuentaQueSeUsa(table)?.let {
                    Text("${it.replaceFirstChar(Char::uppercase)}. Para ver las demás, abre la mesa.", style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm))
                }
                val order = table.currentOrder
                // El dinero se lee del resumen, NO del puntero denormalizado: si
                // `currentOrder` viene nulo (M9 con 2 cuentas), el sheet escondía
                // "Cobrar" por completo y decía "Sin productos todavía" sobre una
                // mesa con $364 vivos.
                val check = table.primaryCheck
                // Comp dialog target: the line the user tapped (null = closed).
                var compTarget by remember { mutableStateOf<com.avoqado.pos.tables.data.TableOrderItem?>(null) }

                if (order != null && order.items.isNotEmpty()) {
                    Text(
                        text = "Cuenta (${order.itemCount})" + (order.waiter?.let { " · ${it.name}" } ?: ""),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Square's course grouping: items under their tiempo header
                    // (only when at least one item carries a course).
                    val hasCourses = order.items.any { it.course != null }
                    val grouped = if (hasCourses) {
                        order.items.groupBy { it.course ?: "Inmediato" }
                    } else {
                        mapOf<String?, List<com.avoqado.pos.tables.data.TableOrderItem>>(null to order.items)
                    }
                    grouped.forEach { (course, courseItems) ->
                        if (course != null && hasCourses) {
                            Text(
                                text = course,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm),
                            )
                        }
                        courseItems.forEach { item ->
                            // Tap a line to comp it ("Dar de cortesía", Square-style).
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !item.isCortesia) { compTarget = item }
                                    .padding(vertical = 3.dp),
                            ) {
                                Text("${item.quantity}×", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.productName)
                                    item.extras?.let {
                                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (item.isCortesia) {
                                        Text(
                                            text = "Cortesía" + (item.cortesiaReason?.let { " · $it" } ?: ""),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Success,
                                        )
                                    }
                                }
                                Text(
                                    text = formatMoney(item.total),
                                    color = if (item.isCortesia) Success else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.sm))
                    Row {
                        Text("Total", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(check?.let(::textoTotalDeCuenta) ?: order.totalDisplay, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Text(
                        text = if (check != null && (check.total > 0 || check.isProvisional)) {
                            // Hay cuenta y hay dinero, sólo no llegaron los renglones:
                            // decir "sin productos" sería mentir sobre el saldo.
                            // A6 (D5 · B2a): la abierta sin internet no trae renglones ni total aquí, aunque tenga rondas.
                            "Cuenta ${check.orderNumber} • ${textoCuentaEnPlano(check)} — ábrela para ver el detalle."
                        } else {
                            "Sin productos todavía — agrega la primera ronda."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

                // Square's flow: items are added on the dedicated table screen.
                PrimaryButton(
                    text = "Agregar productos",
                    onClick = { viewModel.startOrdering(table, onReady = onOpenTableOrder) },
                    fullWidth = true,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                if (check != null && check.total > 0) {
                    // D25: con abonos dice lo que falta (el mismo saldo de la cuenta); se relee si cambia la cuenta del plano.
                    val saldoDeLaHoja by viewModel.saldoDeLaHoja.collectAsState()
                    LaunchedEffect(check.id, check.total, check.version) { viewModel.leerSaldoDeLaHoja(table) }
                    // Una sola puerta de cobro (auditoría): el register sembraba el
                    // TOTAL COMPLETO sin restar pagos parciales. Ahora este botón
                    // abre la pantalla de mesa, cuyo Pagar cobra solo lo restante.
                    PrimaryButton(
                        text = textoCobrarCuenta(check, saldoDeLaHoja),
                        onClick = { viewModel.startOrdering(table, onReady = onOpenTableOrder) },
                        fullWidth = true,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                    TextButton(
                        onClick = { viewModel.printPreBill(table) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.Print, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Imprimir cuenta")
                    }
                }

                compTarget?.let { target ->
                    CortesiaDialog(
                        productName = target.productName,
                        extras = target.extras,
                        onDismiss = { compTarget = null },
                        onConfirm = { reason ->
                            compTarget = null
                            viewModel.compItem(table, target.id, reason)
                        },
                    )
                }

                // Square's "Anular cuenta": red text action, reason mandatory.
                // Ola 5 (r9 #1): la mesa con la cuenta que se mostró al ABRIR el diálogo; se anula ésa, aunque la hoja se actualice.
                var fotoParaAnular by remember { mutableStateOf<DiningTable?>(null) }
                TextButton(
                    onClick = { fotoParaAnular = table },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Cancelar cuenta", color = Color(0xFFD32F2F))
                }
                fotoParaAnular?.let { foto ->
                    AnularCuentaDialog(
                        etiqueta = foto.etiqueta,
                        avisos = avisosDeUnaSolaCuenta(listOf(foto), "se cancela"),
                        onDismiss = { fotoParaAnular = null },
                        onConfirm = { reason ->
                            fotoParaAnular = null
                            viewModel.anularCuenta(foto, reason)
                        },
                    )
                }
            }

            else -> {
                Text(
                    text = "Mesa reservada — se abre al marcar la llegada en la reservación.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Square's "Artículo gratuito" dialog: comp one line with a MANDATORY reason
 * (`39_cortesia.png`). Confirm stays disabled until a reason is picked.
 */
@Composable
internal fun CortesiaDialog(
    productName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    avisos: List<String> = emptyList(),
    extras: String? = null,
) {
    val reasons = listOf(
        "Error de entrada",
        "El cliente cambió de parecer",
        "Reclamo del cliente",
        "Amigos y familia",
        "Descuento de empleado",
        "Especial del administrador",
    )
    var selected by remember { mutableStateOf<String?>(null) }

    AvoqadoDialog(
        title = "Dar de cortesía",
        description = extras?.let { "Con: $it.\n" }.orEmpty() + "\"$productName\" se queda en la cuenta pero deja de cobrarse.",
        onDismiss = onDismiss,
        actionButton = {
            PrimaryButton(
                text = "Dar de cortesía",
                onClick = { selected?.let(onConfirm) },
                enabled = selected != null,
                fullWidth = true,
                destructive = true,
            )
        },
    ) {
        // Se desliza: en un teléfono el último motivo quedaba aplastado y no se podía leer (hz:9a3fa1e1:D4).
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            avisos.forEach { Text(it, modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm)) }
            Text("Motivo", fontWeight = FontWeight.SemiBold)
            reasons.forEach { reason ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selected = reason }
                        .padding(vertical = AvoqadoTheme.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.RadioButton(
                        selected = selected == reason,
                        onClick = { selected = reason },
                    )
                    Text(etiquetaDelMotivo(reason), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/**
 * El motivo se GUARDA con su frase histórica (el historial y las apps viejas la conocen), pero se lee
 * con el glosario: «artículo» ya no se dice en pantalla (hz:a08efaeb:D7, Codex r2).
 */
internal fun etiquetaDelMotivo(motivo: String): String =
    if (motivo == "El artículo ya no está disponible") "El producto ya no está disponible" else motivo

/** Motivos de un renglón ya enviado: primero los de anular, luego los de regalar (Square: lo enviado se anula o se regala). */
internal val MOTIVOS_DE_RENGLON_ENVIADO = listOf(
    "Error de entrada",
    "El cliente cambió de parecer",
    "El artículo ya no está disponible",
    "Reclamo del cliente",
    "Amigos y familia",
    "Descuento de empleado",
    "Especial del administrador",
)

/** Anular el único renglón cancelaría la cuenta sin soltar la mesa: el SERVIDOR lo rechaza y aquí sale en gris con la salida. */
internal const val ULTIMO_PRODUCTO_SIN_ANULAR =
    "Es el único producto de la cuenta. Para quitarlo usa «Cancelar cuenta», o manda primero lo que lo reemplaza y luego cancélalo."

/** Una pieza suelta de una promoción dejaría las demás a precio de combo (Codex r1 #2): el SERVIDOR la rechaza con este texto. */
internal const val PROMOCION_SIN_ANULAR =
    "Es parte de una promoción y no se cancela suelto. Puedes darlo de cortesía o cancelar la cuenta completa."

/** Con un cobro en la cuenta el SERVIDOR no anula (Codex r2 #8): el mismo texto, antes de tocar (y antes de pedir un PIN). */
internal const val CUENTA_CON_PAGOS_SIN_ANULAR =
    "Esta cuenta ya tiene pagos registrados y ya no se pueden cancelar sus productos. Si hay que devolver dinero, alguien con permiso lo hace con Reembolso en el POS o en el panel."

/** Por qué «Anular producto» va en gris para [item] de la cuenta [check] (null = se puede). La cortesía no cambia. */
internal fun motivoParaNoAnular(item: com.avoqado.pos.tables.data.OrderDetailItem, check: com.avoqado.pos.tables.data.OrderDetail?): String? =
    when {
        check != null && (check.paymentStatus == "PAID" || check.paymentStatus == "PARTIAL" ||
            check.payments.any { it.status == "COMPLETED" }) -> CUENTA_CON_PAGOS_SIN_ANULAR
        item.orderPromotionId != null -> PROMOCION_SIN_ANULAR
        check?.items?.size == 1 -> ULTIMO_PRODUCTO_SIN_ANULAR
        else -> null
    }

/**
 * Un renglón YA ENVIADO a cocina (Flautas, 20-nov: «un agua de pepino… no, mejor de rompope»): el motivo y dos salidas.
 * «Anular producto» lo quita de la cuenta; «Dar de cortesía» lo deja en la cuenta en $0. Las dos piden motivo.
 * POS de Windows (mouse y teclado): todo con un clic, Esc cierra sin hacer nada (lo atiende el diálogo, como «Atrás») y Enter o
 * Espacio NO confirman (la regla del cobro: «sólo F y mouse cobran»). [sinAnular] ≠ null pone «Anular producto» en gris con esa razón.
 * hz:97e5caff:D4: la cuenta de una cita la usa sin cortesía ([onCortesia] null) y la deja abierta mientras viaja ([anulando]) y con lo que
 * pasó ([aviso]).
 */
@Composable
internal fun RenglonEnviadoDialog(
    productName: String,
    sinAnular: String?,
    onDismiss: () -> Unit,
    onAnular: (String) -> Unit,
    onCortesia: ((String) -> Unit)?,
    anulando: Boolean = false,
    aviso: String? = null,
    extras: String? = null,
) {
    var selected by remember { mutableStateOf<String?>(null) }
    val enWindows = com.avoqado.pos.designsystem.components.LocalEsEscritorio.current

    AvoqadoDialog(
        title = productName,
        // Codex r2 #2: no dice «ya se mandó a cocina»: la TPV puede guardar en la cuenta algo que todavía no manda.
        description = extras?.let { "Con: $it.\n" }.orEmpty() + if (onCortesia == null) "Elige el motivo: «Cancelar producto» lo quita de la cuenta."
        else "Elige el motivo: «Cancelar producto» lo quita de la cuenta; «Dar de cortesía» lo deja sin cobrar.",
        onDismiss = onDismiss,
        actionButton = {
            Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                aviso?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                PrimaryButton(
                    text = if (anulando) "Cancelando…" else "Cancelar producto",
                    onClick = { selected?.let(onAnular) },
                    enabled = selected != null && sinAnular == null && !anulando,
                    fullWidth = true,
                    destructive = true,
                    modifier = Modifier.sinTeclasDeClic(enWindows),
                )
                if (sinAnular != null) {
                    Text(sinAnular, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (onCortesia != null) androidx.compose.material3.OutlinedButton(
                    onClick = { selected?.let(onCortesia) },
                    enabled = selected != null,
                    modifier = Modifier.fillMaxWidth().height(AvoqadoTheme.dimensions.buttonLarge).sinTeclasDeClic(enWindows),
                    shape = RoundedCornerShape(50),
                ) { Text("Dar de cortesía") }
            }
        },
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            Text("Motivo", fontWeight = FontWeight.SemiBold)
            MOTIVOS_DE_RENGLON_ENVIADO.forEach { reason ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selected = reason }
                        .padding(vertical = AvoqadoTheme.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.RadioButton(
                        selected = selected == reason,
                        onClick = { selected = reason },
                    )
                    Text(etiquetaDelMotivo(reason), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/**
 * Square's "Anular 1 cuenta" dialog: warning + mandatory reason (radio) —
 * confirm stays disabled until a reason is picked (`53_anular_dialog.png`).
 */
@Composable
internal fun AnularCuentaDialog(
    /** «Mesa 5», «Juan» o «Mesa 3, Juan»: la etiqueta completa de cada cuenta. */
    etiqueta: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    /** H64: [avisosDeUnaSolaCuenta]. */
    avisos: List<String> = emptyList(),
) {
    val reasons = listOf(
        "Error de entrada",
        "El artículo ya no está disponible",
        "El cliente cambió de parecer",
    )
    var selected by remember { mutableStateOf<String?>(null) }

    AvoqadoDialog(
        title = "Cancelar cuenta — $etiqueta",
        description = "Se cancelarán todos los productos y se cerrará la cuenta inmediatamente.",
        onDismiss = onDismiss,
        // Destructivo e irreversible: fuera del click al vacío. Se sale por la X
        // o por Atrás, nunca por un toque accidental en el fondo.
        dismissOnClickOutside = false,
        actionButton = {
            PrimaryButton(
                text = "Sí, cancelar cuenta",
                onClick = { selected?.let(onConfirm) },
                enabled = selected != null,
                fullWidth = true,
                destructive = true,
            )
        },
    ) {
        // Con varias mesas pueden salir varios avisos: se desliza, y los motivos se alcanzan.
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            avisos.forEach { Text(it, modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm)) }
            Text("Motivo de la cancelación", fontWeight = FontWeight.SemiBold)
            reasons.forEach { reason ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selected = reason }
                        .padding(vertical = AvoqadoTheme.spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.RadioButton(
                        selected = selected == reason,
                        onClick = { selected = reason },
                    )
                    Text(etiquetaDelMotivo(reason), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun StatusLine(message: String, color: Color) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
    )
}

/** Lo que dice la tarjeta de la lista debajo del número. Con varias cuentas, cuántas hay, como el plano: el importe de una no es lo que debe la mesa. En pantalla [angosta], el tiempo va en su propio renglón. */
internal fun textoDeTarjetaDeMesa(table: DiningTable, nowMs: Long, angosta: Boolean = false): String = when {
    table.isOccupied -> {
        val total = if (table.openOrders.size > 1) "${table.openOrders.size} cuentas" else table.primaryCheck?.let(::textoCuentaEnPlano) ?: "Ocupada"
        // El reloj, como el color, de la cuenta abierta más vieja.
        val elapsed = elapsedLabel(cuentaMasVieja(table)?.let(::horaDeApertura), nowMs)
        if (elapsed != null) total + (if (angosta) "\n" else " · ") + elapsed else total
    }
    table.isReserved -> "Reservada"
    else -> "Libre"
}

/** Lo que dice el lector de pantalla en la tarjeta de la lista: la etiqueta de la mesa y, si tiene una sola cuenta, su importe (Codex código r1 #6). */
internal fun etiquetaDeTarjetaDeMesa(table: DiningTable, nowMs: Long, ajuste: TableTimeColors?): String =
    listOfNotNull(
        FloorLayoutBuilder.tableAccessibilityLabel(table, nowMs, ajuste),
        table.primaryCheck?.takeIf { table.isOccupied && table.openOrders.size <= 1 }?.let(::textoCuentaEnPlano),
    ).joinToString(", ")

/**
 * hz:14c40593:D4 (H64): la hoja y las acciones del plano usan una sola cuenta de la mesa ([DiningTable.primaryCheck]). Con más de una
 * abierta, cuál es: «cuenta 1 de 2», con el lugar que lleva en «Cuentas de la mesa». Con una, null.
 */
internal fun cuentaQueSeUsa(table: DiningTable): String? = table.openOrders.takeIf { it.size > 1 }
    ?.let { "cuenta ${it.indexOf(table.primaryCheck) + 1} de ${it.size}" }

/** H64: un renglón por cada mesa con más de una cuenta; [accion] es «se cancela», «se mueve»… Unir no lo lleva: junta todas. */
internal fun avisosDeUnaSolaCuenta(mesas: List<DiningTable>, accion: String): List<String> = mesas.mapNotNull { mesa ->
    val cuenta = cuentaQueSeUsa(mesa) ?: return@mapNotNull null
    val inicio = if (mesas.size > 1) "${mesa.etiqueta}: sólo" else "Sólo"
    "$inicio $accion la $cuenta${mesa.primaryCheck?.let { " (${textoCuentaEnPlano(it)})" }.orEmpty()}. Las demás siguen abiertas."
}

/** Lo que dice el plano (y las listas de cuentas) de una cuenta: con un abono, lo que falta; si no, su total (hz:403fe421:D3). Sin red, sólo si se sabe. */
internal fun textoCuentaEnPlano(check: com.avoqado.pos.tables.data.OpenCheckSummary): String =
    check.porPagar?.takeUnless { check.isProvisional && !check.importeSabido }?.let { "Por pagar ${formatMoney(it)}" }
        ?: textoTotalDeCuenta(check)

/** El total completo de la cuenta, con o sin abonos: el renglón «Total» de la hoja y su botón sin abonos. Sin red, sólo si se sabe. */
internal fun textoTotalDeCuenta(check: com.avoqado.pos.tables.data.OpenCheckSummary): String =
    if (check.isProvisional && !check.importeSabido) "Por sincronizar" else check.totalDisplay

/** D25: el saldo confirmado de la cuenta de la hoja, leído al día con el total que el plano tenía entonces ([TablesViewModel.leerSaldoDeLaHoja]). */
data class SaldoDeLaHoja(val orderId: String, val totalDelPlanoCents: Int, val pagadoCents: Int, val porPagarCents: Int)

/**
 * D25: el botón de la hoja dice lo mismo que la cuenta. Con su saldo leído al día: sin abonos, el total; con abonos («Ya pagado» > 0,
 * el criterio de la cuenta), lo que FALTA. Sin saldo al día (sin red, leyendo, sin confirmar, o leído de otra cuenta o con otro total
 * del plano), la cuenta diría «Saldo por confirmar»: el botón va sin importe. La mesa abierta sin red aquí sigue «Por sincronizar».
 */
internal fun textoCobrarCuenta(check: com.avoqado.pos.tables.data.OpenCheckSummary, saldo: SaldoDeLaHoja?): String {
    if (check.isProvisional) return "Cobrar cuenta • ${textoTotalDeCuenta(check)}"
    val alDia = saldo?.takeIf { it.orderId == check.id && it.totalDelPlanoCents == Math.round(check.total * 100).toInt() }
        ?: return "Cobrar cuenta"
    return if (alDia.pagadoCents > 0) "Cobrar lo que falta • ${formatMoneyFromCents(alDia.porPagarCents)}"
    else "Cobrar cuenta • ${textoTotalDeCuenta(check)}"
}

/**
 * D48: lo que dice la hoja junto al número. Si el Hub contestó que otra caja la tiene, ya no es «Libre». Lo que dice el SERVIDOR
 * (ocupada, reservada) manda sobre el aviso del Hub (Codex r1 #3: «Reservada» va con «se abre al marcar la llegada»).
 */
internal fun textoEstadoDeMesa(table: DiningTable, estado: TableActionState): String = when {
    table.isOccupied -> "Ocupada"
    table.isReserved -> "Reservada"
    estado is TableActionState.OcupadaEnOtraCaja -> "Ocupada en otra caja"
    else -> "Libre"
}

/** D48: «Sin comensales» no se ofrece mientras otra caja tiene la mesa: el botón de arriba dice «Intentar de nuevo». */
internal fun ofreceSinComensales(estado: TableActionState): Boolean = estado !is TableActionState.OcupadaEnOtraCaja

/**
 * El botón de una mesa libre. Hub D3: mientras el árbitro pide esperar, «Revisando con las otras cajas…». D48: si otra caja la tiene,
 * «Intentar de nuevo» (vuelve a preguntar; no se apaga, Codex r1 #2: una hoja que vuelve con el aviso viejo quedaba trabada).
 */
internal fun textoAbrirMesa(estado: TableActionState, revisandoConCajas: Boolean): String = when {
    estado is TableActionState.OcupadaEnOtraCaja -> "Intentar de nuevo"
    estado !is TableActionState.Working -> "Abrir mesa y ordenar"
    revisandoConCajas -> "Revisando con las otras cajas…"
    else -> "Abriendo..."
}
