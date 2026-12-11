package com.avoqado.pos.inventory.presentation.traslados

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.inventory.data.transfers.CreateTransferInput
import com.avoqado.pos.inventory.data.transfers.CreateTransferItemInput
import com.avoqado.pos.inventory.data.transfers.DispatchItemInput
import com.avoqado.pos.inventory.data.transfers.DispatchTransferBody
import com.avoqado.pos.inventory.data.transfers.TrasladoYaCambio
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferApi
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferDetail
import com.avoqado.pos.inventory.data.transfers.InterVenueTransferListItem
import com.avoqado.pos.inventory.data.transfers.ReceiveItemInput
import com.avoqado.pos.inventory.data.transfers.ReceiveTransferBody
import com.avoqado.pos.inventory.data.transfers.RechazoDelServidor
import com.avoqado.pos.inventory.data.transfers.TransferMode
import com.avoqado.pos.inventory.data.transfers.TransferPickerRawMaterial
import com.avoqado.pos.inventory.data.transfers.TransferStatus
import com.avoqado.pos.inventory.data.transfers.pendienteDeRecibir
import com.avoqado.pos.inventory.data.textoDeRepetida
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.waste.domain.etiquetaDeUnidad
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.math.RoundingMode
import java.util.UUID
import javax.inject.Inject
import com.avoqado.pos.core.data.network.ServerErrorText

/** Sub-pantalla activa dentro de la sección Traslados. */
sealed interface TrasladosScreen {
    data object List : TrasladosScreen
    data class Detail(val transferId: String) : TrasladosScreen
    data object Create : TrasladosScreen
    data class Receive(val transferId: String) : TrasladosScreen
}

/** Renglón del form de crear solicitud. */
data class CreateLine(
    val sourceRawMaterialId: String? = null,
    val destinationRawMaterialId: String? = null,
    // String para que el campo sea CLEARABLE (regla de la casa): "" = vacío, nunca 0 forzado.
    val quantityText: String = "",
)

/** Renglón editable de la recepción. */
data class ReceiveLine(
    val itemId: String,
    val materialName: String,
    val unit: String,
    val dispatched: Double,
    val quantityText: String,
)

@HiltViewModel
class InterVenueTransfersViewModel @Inject constructor(
    private val api: InterVenueTransferApi,
    private val secureStorage: SecureStorage,
    val roleManager: RoleManager,
    private val stockRefresher: StockRefresher,
) : ViewModel() {

    val currentVenueId: String get() = secureStorage.venueId.orEmpty()

    private val _screen = MutableStateFlow<TrasladosScreen>(TrasladosScreen.List)
    val screen: StateFlow<TrasladosScreen> = _screen.asStateFlow()

    private val _transfers = MutableStateFlow<List<InterVenueTransferListItem>>(emptyList())
    val transfers: StateFlow<List<InterVenueTransferListItem>> = _transfers.asStateFlow()

    private val _detail = MutableStateFlow<InterVenueTransferDetail?>(null)
    val detail: StateFlow<InterVenueTransferDetail?> = _detail.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /** Acción de mutación en vuelo (deshabilita botones — evita doble submit). */
    private val _isMutating = MutableStateFlow(false)
    val isMutating: StateFlow<Boolean> = _isMutating.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _successMessage = MutableStateFlow<String?>(null)
    val successMessage: StateFlow<String?> = _successMessage.asStateFlow()

    private val _onlyActionRequired = MutableStateFlow(false)
    val onlyActionRequired: StateFlow<Boolean> = _onlyActionRequired.asStateFlow()

    // MARK: - Crear

    /** Venues candidatos como ORIGEN de la solicitud PULL: mis otros venues.
     *  Si StoredVenue ya trae organizationId (server futuro) filtra por org;
     *  hoy viene null y se listan todos — el server rechaza cross-org en español. */
    val counterpartVenues: List<StoredVenue>
        get() {
            val venues = secureStorage.venuesList.filter { it.id != currentVenueId }
            val myOrg = secureStorage.venuesList.firstOrNull { it.id == currentVenueId }?.organizationId
            return if (myOrg != null) venues.filter { it.organizationId == null || it.organizationId == myOrg } else venues
        }

    private val _createSourceVenueId = MutableStateFlow<String?>(null)
    val createSourceVenueId: StateFlow<String?> = _createSourceVenueId.asStateFlow()

    private val _createLines = MutableStateFlow(listOf(CreateLine()))
    val createLines: StateFlow<List<CreateLine>> = _createLines.asStateFlow()

    private val _sourceMaterials = MutableStateFlow<List<TransferPickerRawMaterial>>(emptyList())
    val sourceMaterials: StateFlow<List<TransferPickerRawMaterial>> = _sourceMaterials.asStateFlow()

    private val _destinationMaterials = MutableStateFlow<List<TransferPickerRawMaterial>>(emptyList())
    val destinationMaterials: StateFlow<List<TransferPickerRawMaterial>> = _destinationMaterials.asStateFlow()

    // MARK: - Recibir

    private val _receiveLines = MutableStateFlow<List<ReceiveLine>>(emptyList())
    val receiveLines: StateFlow<List<ReceiveLine>> = _receiveLines.asStateFlow()

    /**
     * hz:35560d5d:D1: la captura abierta. Nace con su llave y con la versión del traslado que vio la persona; «Confirmar» otra vez
     * la repite y, si el primero sí entró, el SERVIDOR devuelve lo ya registrado. Una captura sobre una versión vieja no entra
     * (409 `TRANSFER_CHANGED`). Recibir estrena una al abrir la pantalla: volver a abrirla es otra entrega (Codex r2 #2).
     * Despachar es de una sola vez: la misma versión vista es el mismo despacho, así que su llave se queda mientras la versión no cambie.
     */
    private data class Captura(val transferId: String, val llave: String, val version: Int?)
    private var capturaDeRecibir: Captura? = null
    private var capturaDeDespacho: Captura? = null
    /** Lo que se mandó al recibir: «Sí, llegaron otras» repite ESO, aunque el campo se haya cambiado mientras esperaba (Codex r3 #2). */
    private var envioDeRecibir: Pair<String, ReceiveTransferBody>? = null

    /** «¿Son otras?» (la misma regla que compras, founder 8-dic «A»): el SERVIDOR vio esa misma cantidad recibida hace minutos. */
    data class PreguntaRepetida(val transferId: String, val texto: String)
    private val _repetida = MutableStateFlow<PreguntaRepetida?>(null)
    val repetida: StateFlow<PreguntaRepetida?> = _repetida.asStateFlow()

    // MARK: - Navegación interna

    fun openList() {
        _screen.value = TrasladosScreen.List
        _detail.value = null
        lecturaDeDetalle++ // la lectura del detalle que sigue en camino ya no es de nadie
        refresh()
    }

    fun openDetail(transferId: String) {
        _screen.value = TrasladosScreen.Detail(transferId)
        loadDetail(transferId)
    }

    fun openCreate() {
        _createSourceVenueId.value = null
        _createLines.value = listOf(CreateLine())
        _sourceMaterials.value = emptyList()
        _screen.value = TrasladosScreen.Create
        loadDestinationMaterials()
    }

    /**
     * Se arma con el traslado que la pantalla tiene, al instante. Que esté al día lo cuida la versión de la captura
     * (hz:35560d5d:D1): si cambió desde entonces, el SERVIDOR no registra nada y la pantalla se vuelve a leer. Releer aquí
     * abría carreras (dos toques, cambiar de traslado mientras carga: Codex r2 y r3 de hz:385fe583:D3).
     */
    fun openReceive(transferId: String) {
        val d = _detail.value?.takeIf { it.id == transferId } ?: return
        val lines = d.items.map { item ->
            // Sin lo que el panel ya cerró como diferencia (hz:385fe583:D3): el servidor rechazaría proponerlo.
            val pending = pendienteDeRecibir(d, item)
            ReceiveLine(
                itemId = item.id,
                materialName = item.destinationRawMaterial.name,
                unit = item.unit ?: item.destinationRawMaterial.unit.orEmpty(),
                dispatched = pending,
                quantityText = trimNumber(pending),
            )
        }.filter { it.dispatched > 0.0 }
        if (lines.isEmpty()) {
            // Sin decir por qué: pudo cerrarse en el panel o recibirse en otro aparato (Codex r2 #5); el detalle lo enseña.
            _error.value = "De este traslado ya no queda nada por recibir."
            return
        }
        _receiveLines.value = lines
        capturaDeRecibir = Captura(d.id, UUID.randomUUID().toString(), d.version)
        _repetida.value = null
        _screen.value = TrasladosScreen.Receive(transferId)
    }

    // MARK: - Data

    // Gana la lectura más nueva: una respuesta que llega después de otra pedida más tarde (o después de salir del
    // detalle) se descarta y no vuelve a poner un estado viejo (D2, Codex r3-r4).
    private var lecturaDeLista = 0
    private var lecturaDeDetalle = 0

    fun refresh() {
        val mia = ++lecturaDeLista
        viewModelScope.launch {
            _isLoading.value = true
            api.list()
                .onSuccess { page -> if (mia == lecturaDeLista) _transfers.value = page.items }
                // Un aviso que ya está en pantalla (p. ej. «ya está cancelado») no se tapa: se le suma que la lista
                // no se actualizó, para que nadie confíe en las filas viejas.
                .onFailure { e ->
                    if (mia != lecturaDeLista) return@onFailure
                    val previo = _error.value
                    _error.value = if (previo == null) aviso(e) else "$previo\n\nLa lista no se pudo actualizar. ${aviso(e)}"
                }
            if (mia == lecturaDeLista) _isLoading.value = false
        }
    }

    private fun loadDetail(transferId: String) {
        val mia = ++lecturaDeDetalle
        viewModelScope.launch {
            _isLoading.value = true
            api.get(transferId)
                .onSuccess { if (mia == lecturaDeDetalle) _detail.value = it }
                .onFailure { if (mia == lecturaDeDetalle) _error.value = aviso(it) }
            if (mia == lecturaDeDetalle) _isLoading.value = false
        }
    }

    fun setOnlyActionRequired(value: Boolean) { _onlyActionRequired.value = value }

    /** "Requiere mi acción": hay algo que ESTE venue puede hacer ya. */
    fun requiresMyAction(t: InterVenueTransferListItem): Boolean {
        val isSource = t.sourceVenueId == currentVenueId
        val isDestination = t.destinationVenueId == currentVenueId
        return when (t.status) {
            TransferStatus.REQUESTED, TransferStatus.APPROVED -> isSource
            TransferStatus.IN_TRANSIT, TransferStatus.PARTIALLY_RECEIVED -> isDestination
            else -> false
        }
    }

    // MARK: - Acciones de detalle

    fun approve(id: String) = mutate("Traslado aprobado") { api.approve(id) }
    fun reject(id: String, reason: String) = mutate("Traslado rechazado") { api.reject(id, reason) }
    fun cancel(id: String, reason: String) = mutate("Traslado cancelado") { api.cancel(id, reason) }

    /** Al abrir «¿Despachar traslado?»: la captura toma la versión que la persona tiene a la vista (Codex r2). */
    fun abrirDespacho() {
        val d = _detail.value ?: return
        val previa = capturaDeDespacho
        if (previa == null || previa.transferId != d.id || previa.version != d.version) {
            capturaDeDespacho = Captura(d.id, UUID.randomUUID().toString(), d.version)
        }
    }

    /** Despacho v1: manda TODO lo solicitado (short-ship se hace en dashboard). */
    fun dispatchAll(id: String) {
        val d = _detail.value ?: return
        val captura = capturaDeDespacho?.takeIf { it.transferId == id } ?: run { abrirDespacho(); capturaDeDespacho } ?: return
        val body = DispatchTransferBody(
            items = d.items.mapNotNull { item ->
                val qty = item.quantityRequested.toDoubleOrNull() ?: return@mapNotNull null
                DispatchItemInput(itemId = item.id, quantity = qty)
            },
            expectedVersion = captura.version,
        )
        if (body.items.isEmpty()) { _error.value = "El traslado no tiene renglones para despachar"; return }
        // TRANSFER_OUT: el insumo sale de ESTE venue.
        mutate("Traslado despachado", movesStock = true, transferId = id, sinRed = SIN_RED_AL_DESPACHAR) {
            api.dispatch(id, body, captura.llave)
        }
    }

    fun updateReceiveLine(itemId: String, quantityText: String) {
        // Mientras se envía no se edita: «Sí, llegaron otras» manda lo enviado, y es lo que se ve (Codex r4 #3).
        if (_isMutating.value) return
        _receiveLines.value = _receiveLines.value.map {
            if (it.itemId == itemId) it.copy(quantityText = quantityText) else it
        }
    }

    /** Valida y ejecuta la recepción. Si llega menos de lo despachado, el server deja el
     *  traslado en PARTIALLY_RECEIVED con lo faltante pendiente: no registra merma sola
     *  (se cierra en el panel con «Cerrar diferencia» → COMPLETED_WITH_VARIANCE). */
    fun submitReceive(id: String, confirmarRepetida: Boolean = false): Boolean {
        val lines = _receiveLines.value
        val parsed = lines.map { line -> line to line.quantityText.trim().toDoubleOrNull() }
        val invalid = parsed.firstOrNull { (line, qty) -> qty == null || qty < 0.0 || qty > line.dispatched }
        if (invalid != null) {
            val (line, qty) = invalid
            _error.value = when {
                qty == null -> "Captura la cantidad recibida de ${line.materialName}"
                qty < 0.0 -> "La cantidad de ${line.materialName} no puede ser negativa"
                else -> "No puedes recibir más de lo que falta de ${line.materialName} (${cantidadConUnidad(line.dispatched, line.unit)})"
            }
            return false
        }
        val items = parsed.filter { (_, qty) -> (qty ?: 0.0) > 0.0 }
            .map { (line, qty) -> ReceiveItemInput(itemId = line.itemId, quantity = qty!!) }
        if (items.isEmpty()) { _error.value = "Captura al menos una cantidad recibida"; return false }
        val captura = capturaDeRecibir?.takeIf { it.transferId == id }
            ?: Captura(id, UUID.randomUUID().toString(), _detail.value?.takeIf { it.id == id }?.version).also { capturaDeRecibir = it }
        val body = ReceiveTransferBody(
            items = items,
            expectedVersion = captura.version,
            confirmarRepetida = if (confirmarRepetida) true else null,
        )
        mandarRecepcion(id, captura, body)
        return true
    }

    private fun mandarRecepcion(id: String, captura: Captura, body: ReceiveTransferBody) {
        envioDeRecibir = id to body
        // TRANSFER_IN: el insumo entra a ESTE venue.
        mutate("Recepción registrada", movesStock = true, transferId = id, sinRed = SIN_RED_AL_RECIBIR) {
            api.receive(id, body, captura.llave)
        }
    }

    /** «Sí, llegaron otras»: lo mismo que se mandó y por lo que preguntó el SERVIDOR, con la misma llave y la confirmación. */
    fun sonOtras(id: String) {
        _repetida.value = null
        val captura = capturaDeRecibir?.takeIf { it.transferId == id } ?: return
        val enviado = envioDeRecibir?.takeIf { it.first == id }?.second ?: return
        mandarRecepcion(id, captura, enviado.copy(confirmarRepetida = true))
    }

    /** «Volver»: sólo cierra la pregunta; la captura sigue para poner en 0 lo que eran las mismas (Codex r3 #4). */
    fun cerrarRepetida() { _repetida.value = null }

    // MARK: - Crear

    fun selectSourceVenue(venueId: String) {
        _createSourceVenueId.value = venueId
        _sourceMaterials.value = emptyList()
        viewModelScope.launch {
            api.rawMaterials(venueId)
                .onSuccess { _sourceMaterials.value = it }
                .onFailure { _error.value = aviso(it) }
        }
    }

    private fun loadDestinationMaterials() {
        viewModelScope.launch {
            api.rawMaterials(currentVenueId)
                .onSuccess { _destinationMaterials.value = it }
                .onFailure { _error.value = aviso(it) }
        }
    }

    fun updateCreateLine(index: Int, transform: (CreateLine) -> CreateLine) {
        _createLines.value = _createLines.value.mapIndexed { i, line -> if (i == index) transform(line) else line }
    }

    fun addCreateLine() { _createLines.value = _createLines.value + CreateLine() }

    fun removeCreateLine(index: Int) {
        if (_createLines.value.size <= 1) return
        _createLines.value = _createLines.value.filterIndexed { i, _ -> i != index }
    }

    fun submitCreate(): Boolean {
        val sourceVenueId = _createSourceVenueId.value
        if (sourceVenueId == null) { _error.value = "Selecciona la sucursal de origen"; return false }
        val items = mutableListOf<CreateTransferItemInput>()
        for ((i, line) in _createLines.value.withIndex()) {
            val qty = line.quantityText.trim().toDoubleOrNull()
            when {
                line.sourceRawMaterialId == null -> { _error.value = "Renglón ${i + 1}: selecciona el insumo de origen"; return false }
                line.destinationRawMaterialId == null -> { _error.value = "Renglón ${i + 1}: selecciona el insumo de destino"; return false }
                qty == null || qty <= 0.0 -> { _error.value = "Renglón ${i + 1}: la cantidad debe ser mayor que cero"; return false }
                else -> items += CreateTransferItemInput(
                    sourceRawMaterialId = line.sourceRawMaterialId,
                    destinationRawMaterialId = line.destinationRawMaterialId,
                    quantity = qty,
                )
            }
        }
        val input = CreateTransferInput(
            mode = TransferMode.PULL,
            sourceVenueId = sourceVenueId,
            destinationVenueId = currentVenueId,
            items = items,
        )
        mutate("Solicitud enviada") { api.create(input) }
        return true
    }

    // MARK: - Helpers

    /**
     * @param movesStock despachar SACA insumos de este venue y recibir los METE.
     *   Sin refrescar las existencias, la mercancía que acabas de recibir de
     *   otra sucursal no aparece en inventario NI en la pantalla de cobro —
     *   el mismo bug que el conteo que no actualizaba nada.
     *   Aprobar/rechazar/cancelar sólo cambian el estado: no mueven stock.
     */
    private fun mutate(
        successMessage: String,
        movesStock: Boolean = false,
        transferId: String? = null,
        sinRed: String = SIN_RED_AL_CAMBIAR,
        block: suspend () -> Result<InterVenueTransferDetail>,
    ) {
        if (_isMutating.value) return
        val idAlTocar = trasladoEnPantalla() // null en «Nueva solicitud»
        viewModelScope.launch {
            _isMutating.value = true
            block()
                .onSuccess { updated ->
                    _detail.value = updated
                    _successMessage.value = successMessage
                    _screen.value = TrasladosScreen.Detail(updated.id)
                    refresh()
                    if (movesStock) stockRefresher.refreshAfterStockChange()
                }
                .onFailure { e ->
                    alFallar(e, transferId, sinRed)
                    // Otro encargado ya cambió el traslado: lo que la pantalla enseña es viejo (estado y cantidades). Si
                    // sigue en ESE traslado, vuelve a la lista recargada; al abrirlo de nuevo se lee completo. Un 403,
                    // otro 409 (falta existencia), un fallo local o la falta de red NO prueban eso (D2, Codex r1-r3).
                    if (e is TrasladoYaCambio && idAlTocar != null && trasladoEnPantalla() == idAlTocar) openList()
                }
            _isMutating.value = false
        }
    }

    private fun trasladoEnPantalla(): String? = when (val pantalla = _screen.value) {
        is TrasladosScreen.Detail -> pantalla.transferId
        is TrasladosScreen.Receive -> pantalla.transferId
        else -> null
    }

    /**
     * hz:35560d5d:D1: con un rechazo de la captura (`TRANSFER_CHANGED`: el traslado cambió; `IDEMPOTENCY_KEY_REUSED`: esa llave ya
     * entró con otras cantidades) nada de ella se registró: se suelta, se vuelve al traslado al día y se dice por qué. «¿Son otras?»
     * deja la captura como está y pregunta. Cualquier otra falla deja la captura abierta con su llave.
     */
    private fun alFallar(e: Throwable, transferId: String?, sinRed: String) {
        val codigo = (e as? RechazoDelServidor)?.codigo
        when {
            transferId != null && codigo == "RECEIVE_LOOKS_REPEATED" -> _repetida.value = PreguntaRepetida(
                transferId,
                runCatching { textoDeRepetida(org.json.JSONObject((e as RechazoDelServidor).cuerpo)) }.getOrDefault(e.message.orEmpty()),
            )
            // El traslado ya cambió de estado (D2): no se registró nada de la captura; se suelta y `mutate` vuelve a la lista.
            e is TrasladoYaCambio -> {
                capturaDeRecibir = null
                capturaDeDespacho = null
                _error.value = aviso(e, sinRed)
            }
            transferId != null && (codigo == "TRANSFER_CHANGED" || codigo == "IDEMPOTENCY_KEY_REUSED") -> {
                capturaDeRecibir = null
                capturaDeDespacho = null
                openDetail(transferId)
                _error.value = aviso(e, sinRed)
            }
            else -> _error.value = aviso(e, sinRed)
        }
    }

    /**
     * Se decide con la excepción, no con su texto: OkHttp lo escribe en inglés («Failed to connect to…»).
     * Tras una ACCIÓN no se pide repetir a ciegas: la respuesta se pudo perder con el traslado ya movido.
     */
    private fun aviso(e: Throwable, sinRed: String = SIN_RED): String =
        if (e is IOException) sinRed else ServerErrorText.humanize(e)

    /** Cierra sólo el aviso que el encargado vio: si mientras tanto se le sumó algo (la lista no se actualizó), se queda. */
    fun consumeError(visto: String? = null) { if (visto == null || _error.value == visto) _error.value = null }
    fun consumeSuccess() { _successMessage.value = null }

    companion object {
        private const val SIN_RED = "Sin conexión. Revisa la red e inténtalo de nuevo."
        private const val SIN_RED_AL_CAMBIAR = "Sin conexión. Revisa la red y mira cómo quedó el traslado antes de repetir."
        internal const val SIN_RED_AL_RECIBIR =
            "Sin conexión. Cuando vuelva la red, toca otra vez «Confirmar recepción»: no se suma dos veces."
        internal const val SIN_RED_AL_DESPACHAR =
            "Sin conexión. Cuando vuelva la red, toca otra vez «Despachar»: no sale dos veces."

        /** «3 kg», «2 caja»: nunca el código del servidor («KILOGRAM») ni la cantidad sin su unidad. */
        fun cantidadConUnidad(qty: Double, unit: String?): String =
            "${trimNumber(qty)} ${etiquetaDeUnidad(unit.orEmpty())}".trim()

        /**
         * Lo que la ventana de «Despachar» enseña: lo mismo que manda [dispatchAll] (todo lo solicitado), con la cantidad
         * exacta (sin redondear: 1.234 m no puede leerse «1.23 m») y el insumo de ORIGEN, que es el que sale de aquí.
         */
        fun dispatchSummary(d: InterVenueTransferDetail): List<String> = d.items.mapNotNull { item ->
            item.quantityRequested.toDoubleOrNull() ?: return@mapNotNull null
            val qty = java.math.BigDecimal(item.quantityRequested.trim()).stripTrailingZeros().toPlainString()
            val unit = item.unit ?: item.sourceRawMaterial.unit
            "${item.sourceRawMaterial.name} · $qty ${etiquetaDeUnidad(unit.orEmpty())}".trim()
        }

        /** Los 3 decimales que guarda el servidor: sin redondear de más y sin el «0.8999999999999999» de restar. */
        fun trimNumber(value: Double): String =
            if (!value.isFinite()) value.toString() // pegado en el campo: BigDecimal truena
            else value.toBigDecimal().setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    }
}
