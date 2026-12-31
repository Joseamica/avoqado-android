package com.avoqado.pos.kds.presentation

import com.avoqado.pos.core.domain.printing.NOTA_SIN_CONFIRMAR
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.ui.zIndex
import com.avoqado.pos.designsystem.components.AvoqadoFullscreenHeader
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.components.ImmersiveWindow
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.domain.*
import com.avoqado.pos.pos.domain.juntarExtrasRepetidos
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.designsystem.components.panelEncima

data class PreparationServiceState(val items: List<PreparationLine> = emptyList(), val total: Int = 0,
    val cursor: String? = null, val hasMore: Boolean = false, val loading: Boolean = false,
    val message: String? = null, val pendingKeys: Set<String> = emptySet(), val history: Boolean = false,
    val sendingUrgent: Boolean = false, val localTotal: Int = 0, val serverTotalKnown: Boolean = false,
    val paperItems: List<PreparationPaperIssue> = emptyList(), val paperTotal: Int = 0,
    val paperCursor: String? = null, val paperHasMore: Boolean = false, val paperLoading: Boolean = false)

/** D68 #3: lo que dice una lectura de cocina que falló por la red (lo que sí se ve es lo guardado en este aparato). */
internal const val SIN_RED_AL_LEER = "Sin conexión: se muestra lo guardado en este aparato."

/**
 * D68 #3 (Codex r2 #2): cualquier corte de la red, también uno a media respuesta (`ProtocolException` «unexpected end of stream», un
 * `IOException` sin clase propia), se dice en español; un rechazo del SERVIDOR o un motivo de la app conservan su texto. PURA.
 */
internal fun textoDeCocina(
    e: Throwable,
    fallback: String,
    sinRed: String = "Sin conexión. Revisa la red e inténtalo de nuevo.",
): String = if (e is java.io.IOException && e !is java.net.SocketTimeoutException) sinRed
    else ServerErrorText.humanize(e, fallback, offlineMessage = sinRed)

/** Cada cuánto se relee la hoja «Servicio y entregas» abierta: lo mismo que el tablero de la cocina. */
internal const val SONDEO_DE_LA_HOJA_MS = 10_000L

@HiltViewModel
class PreparationServiceViewModel @Inject constructor(
    private val repository: KitchenPreparationRepository, private val storage: SecureStorage, outbox: SyncOutbox,
    private val delivery: com.avoqado.pos.kds.data.PreparationDeliveryService? = null,
    private val cuentas: com.avoqado.pos.tables.data.TableServiceRepository? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(PreparationServiceState())
    val state = _state.asStateFlow()
    private var orderId: String? = null
    private var folio: String? = null
    private var visible = false
    private var epoch = 0L
    private var remoteRows = emptyList<PreparationLine>()
    private var localRows = emptyList<PreparationLine>()
    private var localCursor: String? = null
    private var localHasMore = false
    private var remoteHasMore = true
    private var masDeUnaPagina = false
    private fun resetPages() { remoteRows = emptyList(); localRows = emptyList(); localCursor = null; localHasMore = false; remoteHasMore = true; masDeUnaPagina = false }
    private fun appendRows(before: List<PreparationLine>, after: List<PreparationLine>) =
        (before + after).associateBy { it.stableKey }.values.toList()
    init { viewModelScope.launch { outbox.acks.collect {
        if (visible && (it.result?.containsKey("items") == true || it.errorCode?.startsWith("PREPARATION_") == true)) {
            delay(250); refresh()
        }
    } } }
    init {
        delivery?.let { service ->
            viewModelScope.launch { service.changes.debounce(150).collect { venueId ->
                if (visible && storage.venueId == venueId) {
                    try {
                    val generation = epoch
                    val rows = _state.value.items.chunked(100).flatMap { repository.merge(venueId, it, acceptBaseline = false) }
                    if (generation == epoch && storage.venueId == venueId) {
                        val byKey = rows.associateBy { it.stableKey }
                        remoteRows = remoteRows.map { byKey[it.stableKey] ?: it }
                        localRows = localRows.map { byKey[it.stableKey] ?: it }
                        _state.value = _state.value.copy(items = rows, pendingKeys = repository.pendingKeys(venueId, rows),
                            message = service.notice.value ?: _state.value.message)
                    }
                    refreshPaper()
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { _state.value = _state.value.copy(message = textoAlLeer(e, "No se pudo recuperar la preparación guardada")) }
                }
            } }
            viewModelScope.launch {
                var previousNotice: String? = null
                service.notice.collect { message ->
                if (visible && (message != null || _state.value.message == previousNotice)) _state.value = _state.value.copy(message = message)
                previousNotice = message
            } }
        }
    }
    /**
     * QA del conjunto 3 (21-nov): con la hoja abierta, lo que cambia en OTRO aparato (un producto anulado en otra caja, un avance de
     * la cocina que no pasó por aquí) no llegaba hasta reabrirla. Mientras se ve, se relee cada [SONDEO_DE_LA_HOJA_MS], como el
     * tablero de la cocina. Se apaga al cerrarla.
     */
    private var sondeo: kotlinx.coroutines.Job? = null
    /** [folio]: el de la cuenta en pantalla; una mesa abierta sin internet todavía no tiene otro. */
    fun open(order: String?, folio: String? = null) {
        orderId = order; this.folio = folio; visible = true; epoch++; resetPages(); _state.value = PreparationServiceState(); refresh(negotiate = true); refreshPaper()
        sondeo?.cancel()
        // Con «Cargar más» ya abierto no se relee: refresh() vuelve a la primera página y se perderían las demás.
        sondeo = viewModelScope.launch { while (visible) { delay(SONDEO_DE_LA_HOJA_MS); if (visible && !masDeUnaPagina) refresh() } }
    }
    fun showHistory(history: Boolean) {
        epoch++; resetPages(); _state.value = PreparationServiceState(history = history); refresh()
    }
    fun close() { visible = false; epoch++; sondeo?.cancel(); sondeo = null }
    fun refreshPaper(more: Boolean = false) {
        val service = delivery ?: return
        val v = storage.venueId ?: return
        if (!visible || _state.value.paperLoading) return
        val generation = epoch
        val previous = _state.value
        _state.value = previous.copy(paperLoading = true)
        viewModelScope.launch {
            try {
                val page = service.paperPage(v, previous.paperCursor.takeIf { more })
                if (visible && epoch == generation && storage.venueId == v) _state.value = _state.value.copy(
                    paperItems = if (more) (previous.paperItems + page.items).distinctBy { it.intentId } else page.items,
                    paperTotal = page.total, paperCursor = page.cursor, paperHasMore = page.hasMore)
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { if (epoch == generation) _state.value = _state.value.copy(message = textoAlLeer(e, "No se pudieron cargar los envíos a cocina")) }
            finally { if (epoch == generation) _state.value = _state.value.copy(paperLoading = false) }
        }
    }
    fun resolvePaper(issue: PreparationPaperIssue, reprint: Boolean) {
        val service = delivery ?: return
        val v = storage.venueId ?: return
        val generation = epoch
        viewModelScope.launch {
            try { service.resolvePaper(v, issue.intentId, reprint); if (epoch == generation) refreshPaper() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (epoch == generation) _state.value = _state.value.copy(message = textoDeCocina(e, "No se pudo resolver el envío")) }
        }
    }
    fun can(action: PreparationAction) = repository.can(action)

    /**
     * D68 #3 (prueba final del 13-nov): sin internet, «Enviar urgente» abría su hoja con «Connection reset» en inglés: la lectura
     * enseñaba el texto crudo del sistema. Un fallo de red se dice en español y con lo que sí se ve (lo guardado en el aparato);
     * un rechazo del SERVIDOR conserva su motivo ([ServerErrorText.humanize]).
     */
    private fun textoAlLeer(e: Exception, fallback: String = "No se pudieron cargar los productos") =
        textoDeCocina(e, fallback, SIN_RED_AL_LEER)
    private fun selection(row: PreparationLine) = _state.value.items.filter {
        it.orderId == row.orderId && (if (row.orderItemId != null) it.orderItemId == row.orderItemId
            else it.externalId == row.externalId && it.sourceKey?.substringBeforeLast(':') == row.sourceKey?.substringBeforeLast(':'))
    }
    fun limit(row: PreparationLine, action: PreparationAction): Int {
        val rows = selection(row)
        if (action.priority) return if (rows.size != row.stationCount || rows.any { it.unavailableReason != null }) 0 else rows.maxOfOrNull { it.preparation.available(action) } ?: 0
        return if (rows.size != row.stationCount || rows.any { it.unavailableReason != null }) 0 else rows.minOfOrNull { it.preparation.available(action) } ?: 0
    }
    fun refresh(more: Boolean = false, negotiate: Boolean = false) {
        if (_state.value.loading || !visible) return
        val venueId = storage.venueId ?: return
        if (more) masDeUnaPagina = true
        val generation = epoch
        val previous = _state.value
        val remoteCursor = previous.cursor.takeIf { more }
        val draftCursor = localCursor.takeIf { more }
        val readRemote = !more || remoteHasMore
        val readLocal = !more || localHasMore
        _state.value = previous.copy(loading = true)
        viewModelScope.launch {
            fun current() = generation == epoch && storage.venueId == venueId
            suspend fun publish() {
                val rows = (remoteRows + localRows).distinctBy { it.stableKey }
                val pending = repository.pendingKeys(venueId, rows)
                if (current()) _state.value = _state.value.copy(items = rows, hasMore = remoteHasMore || localHasMore, pendingKeys = pending)
            }
            try {
                repository.restoreCapabilities(venueId)
                if (!current()) return@launch
                if (readLocal) try {
                    val page = repository.localPage(venueId, orderId, draftCursor, previous.history, folio)
                    if (!current()) return@launch
                    localRows = if (more) appendRows(localRows, page?.items.orEmpty()) else page?.items.orEmpty()
                    localCursor = page?.nextCursor; localHasMore = page?.hasMore ?: false
                    _state.value = _state.value.copy(localTotal = page?.total ?: 0)
                    publish()
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { if (current()) _state.value = _state.value.copy(message = textoAlLeer(e)) }
                if (readRemote) try {
                    val saved = repository.savedPage(venueId, orderId, remoteCursor, previous.history)
                    if (!current()) return@launch
                    if (saved != null) {
                        remoteRows = if (more) appendRows(remoteRows, saved.items) else saved.items
                        remoteHasMore = saved.hasMore
                        _state.value = _state.value.copy(total = saved.total, cursor = saved.nextCursor, serverTotalKnown = !saved.cachedOnly, message = repository.notice.value)
                        publish()
                    }
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { if (current()) _state.value = _state.value.copy(message = textoAlLeer(e)) }
                if (negotiate || !repository.negotiated(venueId)) repository.refreshCapabilities(venueId)
                if (!current()) return@launch
                if (readRemote) {
                    val page = repository.page(venueId, orderId, remoteCursor, previous.history)
                    if (!current()) return@launch
                    remoteRows = if (more) appendRows(remoteRows, page.items) else page.items
                    remoteHasMore = page.hasMore
                    _state.value = _state.value.copy(total = page.total, cursor = page.nextCursor, serverTotalKnown = !page.cachedOnly, message = repository.notice.value)
                    publish()
                }
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { if (current()) {
                    if (remoteRows.isEmpty() && !_state.value.serverTotalKnown) remoteHasMore = false
                    _state.value = _state.value.copy(message = textoAlLeer(e))
                } }
              finally { if (current()) _state.value = _state.value.copy(loading = false, hasMore = remoteHasMore || localHasMore) }
        }
    }
    fun act(row: PreparationLine, action: PreparationAction, quantity: Int, from: PreparationState?, reason: String?,
        letrero: suspend () -> LetreroDeCocina? = { null }) {
        val venueId = storage.venueId ?: return
        val selected = selection(row).filter { !action.priority || it.preparation.available(action) > 0 }
        val generation = epoch
        viewModelScope.launch {
            try {
                // Salirse de la mesa mientras se lee su letrero no la corta (hz:0dc01bdd:D1).
                val updated = withContext(NonCancellable) { repository.act(venueId, selected, action, quantity, from, reason, letrero = letrero() ?: sinSuMesa(venueId, selected)) }.associateBy { it.stableKey }
                if (generation != epoch || storage.venueId != venueId) return@launch
                remoteRows = remoteRows.map { updated[it.stableKey] ?: it }
                localRows = localRows.map { updated[it.stableKey] ?: it }
                val current = _state.value
                _state.value = current.copy(items = current.items.map { updated[it.stableKey] ?: it },
                    pendingKeys = current.pendingKeys + updated.keys, message = action.label + ": " + quantity + " · " + row.productName + ". Pendiente de sincronizar.")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == epoch) _state.value = _state.value.copy(message = textoDeCocina(e, "No se pudo guardar la acción")) }
        }
    }
    /** hz:15ec4b14:D25: desde Más › «Servicio y entregas» nadie sabe la mesa, pero la nota de la cuenta sí se puede leer. */
    private suspend fun sinSuMesa(venueId: String, selected: List<PreparationLine>): LetreroDeCocina? =
        selected.firstOrNull()?.orderId?.let { id ->
            val repo = cuentas ?: return@let null
            val cuenta = repo.cuentaDeLaNota(venueId, id)
            val nota = repo.notaAhora(venueId, id)
            // Codex r1: con el internet lento o caído, y sin haberla abierto aquí, la hoja lo dice en vez de salir como si no tuviera.
            LetreroDeCocina(etiqueta = null, nota = if (nota == null) NOTA_SIN_CONFIRMAR else nota.texto, cuenta = cuenta)
        }

    fun sendUrgent(keys: Set<String>, letrero: suspend () -> LetreroDeCocina? = { null }, onSuccess: () -> Unit) {
        val venueId = storage.venueId ?: return
        if (_state.value.sendingUrgent) return
        val generation = epoch
        _state.value = _state.value.copy(sendingUrgent = true)
        viewModelScope.launch {
            try {
                val selected = selectUrgentProducts(_state.value.items, keys)
                val updated = withContext(NonCancellable) { repository.act(venueId, selected, PreparationAction.URGENT, 1, letrero = letrero() ?: sinSuMesa(venueId, selected)) }.associateBy { it.stableKey }
                if (generation != epoch || storage.venueId != venueId) return@launch
                remoteRows = remoteRows.map { updated[it.stableKey] ?: it }; localRows = localRows.map { updated[it.stableKey] ?: it }
                _state.value = _state.value.copy(items = _state.value.items.map { updated[it.stableKey] ?: it },
                    pendingKeys = _state.value.pendingKeys + updated.keys, message = "Urgencia guardada. Pendiente de sincronizar.")
                onSuccess()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == epoch) _state.value = _state.value.copy(message = textoDeCocina(e, "No se pudo guardar la urgencia")) }
            finally { if (generation == epoch) _state.value = _state.value.copy(sendingUrgent = false) }
        }
    }
}

/** Cuántos PRODUCTOS se ven (hz:9a3fa1e1:D4): el que va a dos estaciones trae dos renglones y es uno solo. [faltan]: hay más por cargar. PURA. */
internal fun textoDeCuantosProductos(renglones: List<PreparationLine>, consultando: Boolean = false, faltan: Boolean = false): String {
    val productos = renglones.distinctBy { it.urgencyProductKey }.size
    return when {
        consultando -> "Consultando…" // lo guardado en este aparato parecería ser todo
        productos == 0 -> "" // lo dice la lista
        faltan -> "Primeros $productos productos"
        productos == 1 -> "1 producto"
        else -> "$productos productos"
    }
}

/** Codex r1 #7: extras y nota. Sin ellos, dos «1 × Flan» del mismo tiempo son iguales y se libera el que no es. */
@Composable
internal fun ComoLoPidieron(row: PreparationLine) {
    juntarExtrasRepetidos(row.modifiers.orEmpty()).takeIf { it.isNotEmpty() }?.let {
        Text(it.joinToString(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    row.notes?.takeIf { it.isNotBlank() }?.let { Text("Nota: $it", style = MaterialTheme.typography.bodySmall) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PreparationServiceScreen(orderId: String? = null, folio: String? = null, letrero: suspend () -> LetreroDeCocina? = { null }, onDismiss: () -> Unit, urgentSelection: Boolean = false,
    viewModel: PreparationServiceViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsState()
    var urgentKeys by remember { mutableStateOf(emptySet<String>()) }
    val urgentRows = state.items.groupBy { it.urgencyProductKey }.values.mapNotNull { group ->
        group.firstOrNull { it.preparation.available(PreparationAction.URGENT) > 0 }
    }.sortedWith(compareBy({ it.serviceCourse?.sortOrder ?: 0 }, { it.urgencyProductKey }))
    var showPaper by remember { mutableStateOf(false) }
    var retryPaper by remember { mutableStateOf<PreparationPaperIssue?>(null) }
    LaunchedEffect(orderId) { viewModel.open(orderId, folio) }
    DisposableEffect(Unit) { onDispose { viewModel.close() } }
    BackHandler(onBack = onDismiss)
    Surface(Modifier.fillMaxSize().zIndex(10f).panelEncima()) {
        ImmersiveWindow()
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            AvoqadoFullscreenHeader(
                title = if (urgentSelection) "Enviar urgente" else "Servicio y entregas",
                onNav = onDismiss,
                primaryActionText = if (urgentSelection) "Enviar · ${urgentKeys.size}" else null,
                onPrimaryAction = if (urgentSelection) ({ viewModel.sendUrgent(urgentKeys, letrero) { urgentKeys = emptySet() } }) else null,
                primaryActionEnabled = urgentKeys.isNotEmpty() && !state.sendingUrgent && viewModel.can(PreparationAction.URGENT),
                showDivider = true,
            )
            Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = AvoqadoTheme.spacing.lg)) {
                if (urgentSelection) Text("Selecciona los productos. Los retenidos se liberan; los pendientes o en preparación conservan su avance.",
                    style = MaterialTheme.typography.bodyMedium)
                if (orderId == null && !urgentSelection) Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    FilterChip(selected = !state.history, onClick = { viewModel.showHistory(false) }, label = { Text("En servicio") })
                    FilterChip(selected = state.history, onClick = { viewModel.showHistory(true) }, label = { Text("Terminados") })
                }
                state.message?.let { Text(it, Modifier.padding(vertical = AvoqadoTheme.spacing.sm), style = MaterialTheme.typography.bodyMedium) }
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    Text(textoDeCuantosProductos(if (urgentSelection) urgentRows else state.items,
                        consultando = state.loading && !state.serverTotalKnown, faltan = state.hasMore),
                        Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = { viewModel.refresh() }, enabled = !state.loading) { Text("Actualizar") }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                    if (state.paperTotal > 0) item {
                        OutlinedButton(onClick = { showPaper = !showPaper; if (showPaper) viewModel.refreshPaper() }, modifier = Modifier.fillMaxWidth()) {
                            Text("Envíos a cocina · ${state.paperTotal} por revisar en esta sucursal")
                        }
                    }
                    if (showPaper) {
                        items(state.paperItems, key = { "paper:${it.intentId}" }) { issue ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(AvoqadoTheme.spacing.md), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                                    Text("Envío · #${issue.orderNumber}", style = MaterialTheme.typography.titleMedium)
                                    Text(issue.message, style = MaterialTheme.typography.bodyMedium)
                                    if (issue.state in setOf("FAILED", "UNCERTAIN", "REVIEW") && viewModel.can(PreparationAction.RELEASE)) {
                                        Text(if (issue.canRetry) "Antes de reimprimir, revisa si salió el ticket." else "Confirma después de avisar a cocina.", style = MaterialTheme.typography.bodySmall)
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                                            if (issue.canRetry) Button(onClick = { retryPaper = issue }, modifier = Modifier.weight(1f)) { Text("Reimprimir ticket") }
                                            OutlinedButton(onClick = { viewModel.resolvePaper(issue, false) }, modifier = Modifier.weight(1f)) { Text("Ya avisé a cocina") }
                                        }
                                    }
                                }
                            }
                        }
                        if (state.paperHasMore) item {
                            OutlinedButton(onClick = { viewModel.refreshPaper(more = true) }, enabled = !state.paperLoading,
                                modifier = Modifier.fillMaxWidth()) { Text("Cargar más envíos · ${state.paperItems.size} de ${state.paperTotal}") }
                        }
                    }
                    if (urgentSelection) {
                        items(urgentRows, key = { it.urgencyProductKey }) { row ->
                            Card(Modifier.fillMaxWidth()) {
                                Row(Modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.md),
                                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                                    Checkbox(checked = row.urgencyProductKey in urgentKeys, onCheckedChange = { selected ->
                                        urgentKeys = if (selected) urgentKeys + row.urgencyProductKey else urgentKeys - row.urgencyProductKey
                                    }, enabled = !state.sendingUrgent && viewModel.can(PreparationAction.URGENT))
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                                        Text(row.serviceCourse?.label ?: "Inmediato", style = MaterialTheme.typography.labelLarge)
                                        Text("${row.quantity} × ${row.productName}", style = MaterialTheme.typography.titleMedium)
                                        ComoLoPidieron(row)
                                        if (row.orderPromotionId != null) Text("Componente de combo o paquete", style = MaterialTheme.typography.bodySmall)
                                        PreparationBadges(row.preparation, row.stableKey in state.pendingKeys)
                                        row.unavailableReason?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                                    }
                                }
                            }
                        }
                        if (urgentRows.isEmpty() && !state.loading) item {
                            Text("No hay productos pendientes de preparación que puedas enviar urgentes.")
                        }
                    } else items(state.items, key = { it.stableKey }) { row ->
                        Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(AvoqadoTheme.spacing.md), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                            Text("#" + row.orderNumber + " · " + (row.serviceCourse?.label ?: "Inmediato"), style = MaterialTheme.typography.labelLarge)
                            // D2 (un mismo nombre): el SERVIDOR todavía antepone «ANULADO · »; en pantalla se lee «CANCELADO · ».
                            Text(row.quantity.toString() + " × " + row.productName.replaceFirst("ANULADO · ", "CANCELADO · "), style = MaterialTheme.typography.titleMedium)
                            ComoLoPidieron(row)
                            PreparationBadges(row.preparation, row.stableKey in state.pendingKeys)
                            row.unavailableReason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                            if (row.stationCount > 1) Text("${row.stationCount} estaciones · Entregar exige que todas estén listas", style = MaterialTheme.typography.bodySmall)
                            if (state.items.count { it.urgencyProductKey == row.urgencyProductKey } < row.stationCount)
                                Text("Carga las demás estaciones del producto antes de liberarlo o entregarlo.", style = MaterialTheme.typography.bodySmall)
                            // D15: lo anulado en la caja ya no tiene acciones (ni «Reabrir»): el SERVIDOR las rechaza.
                            if (row.removedAt != null) Text("Cancelado en la caja: ya no se prepara ni se entrega.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            else PreparationControls(row.productName, row.preparation,
                                listOf(PreparationAction.RELEASE, PreparationAction.DELIVER, PreparationAction.CANCEL, PreparationAction.REOPEN, PreparationAction.CLEAR_URGENT),
                                can = viewModel::can,
                                onAction = { action, quantity, from, reason -> viewModel.act(row, action, quantity, from, reason, letrero) },
                                limit = { action -> viewModel.limit(row, action) })
                        } }
                    }
                    if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if (state.items.isEmpty() && !state.loading) item {
                        // hz:9a3fa1e1:D1: sin internet y sin nada guardado no se sabe si hay productos; decir que «no hay» sería falso.
                        Text(if (state.serverTotalKnown) "No hay productos con seguimiento de preparación en esta cuenta."
                            else "Sin conexión: este aparato no tiene los productos de esta cuenta. Libéralos desde la caja que los mandó.")
                    }
                    if (state.hasMore) item { OutlinedButton(onClick = { viewModel.refresh(more = true) }, enabled = !state.loading,
                        modifier = Modifier.fillMaxWidth()) { Text("Cargar más") } }
                    item { Spacer(Modifier.height(AvoqadoTheme.spacing.xxl)) }
                }
                if (urgentSelection) {
                    if (!viewModel.can(PreparationAction.URGENT)) Text("Necesitas acceso a tiempos de servicio y permiso para actualizar la cuenta.",
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
                }
            }
        }
    }
    retryPaper?.let { issue ->
        AvoqadoAlertDialog(onDismissRequest = { retryPaper = null }, title = { Text("Reimprimir liberación") },
            text = { Text("Reimprime sólo si falta el ticket y cocina todavía necesita preparar estos productos. Si ya se lo avisaste, usa «Ya avisé a cocina».") },
            confirmButton = { Button(onClick = { retryPaper = null; viewModel.resolvePaper(issue, true) }) { Text("Reimprimir") } },
            dismissButton = { TextButton(onClick = { retryPaper = null }) { Text("Volver") } })
    }
}
