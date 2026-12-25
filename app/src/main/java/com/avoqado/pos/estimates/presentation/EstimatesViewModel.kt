package com.avoqado.pos.estimates.presentation

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.estimates.data.EstimatesRepository
import com.avoqado.pos.estimates.data.PresupuestoSinConfirmar
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import javax.inject.Inject

private const val TAG = "📋 EstimatesVM"

@HiltViewModel
class EstimatesViewModel @Inject constructor(
    private val repository: EstimatesRepository,
    private val secureStorage: SecureStorage,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    // hz:40b5938b:D2: antes de pintar nada se tira la lista de quien salió.
    init {
        repository.vaciarSiCambioLaSesion()
        observarBusqueda()
    }

    /** Quién está adentro: si cambia con la pantalla abierta (tu propio PIN no la rehace), se vuelve a pedir la lista. */
    val generacionDeSesion: StateFlow<Long> get() = secureStorage.generacionDeSesion

    // MARK: - Expose repository flows

    val lista = repository.lista
    val busqueda = repository.busqueda
    val isLoading = repository.isLoading
    val errorMessage = repository.errorMessage
    val falloDeCarga = repository.falloDeCarga

    // MARK: - Local state

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    /** Cuántos se han creado aquí: con cada uno, la lista vuelve arriba para enseñarlo. */
    private val _creados = MutableStateFlow(0)
    val creados: StateFlow<Int> = _creados.asStateFlow()

    /** hz:00e03653:D16: por qué no se creó. Vive aquí, no en la hoja: con la red lenta la cierran antes de que llegue la respuesta. */
    private val _falloAlCrear = MutableStateFlow<Throwable?>(null)
    val falloAlCrear: StateFlow<Throwable?> = _falloAlCrear.asStateFlow()
    fun cerrarFalloAlCrear() { _falloAlCrear.value = null }

    var borrador = BorradorDePresupuesto()
        private set
    private var seMando = false

    /** Lo que ya se mandó y no quedó se conserva una vez, para volver a la hoja tras buscarlo en la lista. Lo demás se tira, como siempre. */
    fun alCerrarLaHoja() {
        if (!seMando && !_isSaving.value) borrador = BorradorDePresupuesto()
        seMando = false
    }

    // MARK: - Inner data classes

    data class EstimateItemInput(
        val productName: String,
        val description: String? = null,
        val quantity: Int = 1,
        val unitPrice: Double = 0.0,
        val taxRate: Double = 0.16,
    )

    // MARK: - Actions

    fun refresh() {
        viewModelScope.launch {
            repository.fetchEstimates()
        }
        if (_searchQuery.value.isNotBlank()) buscarOtraVez()
    }

    fun updateSearch(query: String) {
        _searchQuery.value = query
    }

    fun buscarOtraVez() {
        viewModelScope.launch { repository.buscar(_searchQuery.value.trim()) }
    }

    fun cargarMas() {
        viewModelScope.launch { repository.cargarMas(_searchQuery.value.trim()) }
    }

    /** Se pregunta al dejar de teclear. Cada una en su corrutina: con la red lenta, la anterior no detiene a la que sigue. */
    @OptIn(FlowPreview::class)
    private fun observarBusqueda() {
        viewModelScope.launch {
            _searchQuery.map { it.trim() }.distinctUntilChanged().drop(1)
                .debounce { if (it.isEmpty()) 0L else 400L }
                .collect { buscarOtraVez() }
        }
    }

    // MARK: - Create

    fun createEstimate(
        customerName: String? = null,
        customerEmail: String? = null,
        customerPhone: String? = null,
        notes: String? = null,
        validUntil: String? = null,
        items: List<EstimateItemInput>,
        onSuccess: () -> Unit = {},
    ) {
        viewModelScope.launch {
            _isSaving.value = true
            seMando = true
            try {
                val staffName = listOfNotNull(
                    secureStorage.userFirstName,
                    secureStorage.userLastName,
                ).joinToString(" ").ifBlank {
                    secureStorage.userEmail ?: "Staff"
                }

                val payload = buildJsonObject {
                    put("staffName", staffName)
                    if (customerName != null) put("customerName", customerName)
                    if (customerEmail != null) put("customerEmail", customerEmail)
                    if (customerPhone != null) put("customerPhone", customerPhone)
                    if (notes != null) put("notes", notes)
                    if (validUntil != null) put("validUntil", validUntil)
                    putJsonArray("items") {
                        items.forEach { item ->
                            add(buildJsonObject {
                                put("productName", item.productName)
                                if (item.description != null) put("description", item.description)
                                put("quantity", item.quantity)
                                put("unitPrice", item.unitPrice)
                                put("taxRate", item.taxRate)
                            })
                        }
                    }
                }.toString()
                repository.createEstimate(payload)
                    .onSuccess {
                        borrador = BorradorDePresupuesto()
                        seMando = false
                        _creados.value++
                        onSuccess()
                    }
                    .onFailure {
                        _falloAlCrear.value = it
                        if (it is PresupuestoSinConfirmar) _creados.value++ // si sí quedó, está arriba, que es donde lo va a buscar
                        seMando = true // aunque ya la hubiera cerrado y reabierto mientras se creaba
                    }
                refresh() // aparte: con la red lenta la hoja no espera a la lista. Y si no se supo, es la que va a revisar.
            } finally {
                _isSaving.value = false
            }
        }
    }

    // MARK: - Delete

    fun deleteEstimate(estimateId: String) {
        viewModelScope.launch {
            repository.deleteEstimate(estimateId)
        }
    }
}
