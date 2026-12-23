package com.avoqado.pos.reservations.presentation.waitlist

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.data.network.nuncaSalio
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.reservations.data.WaitlistRepository
import com.avoqado.pos.reservations.data.model.AddToWaitlistRequest
import com.avoqado.pos.reservations.data.model.WaitlistEntry
import com.avoqado.pos.reservations.data.model.WaitlistStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.ZoneId
import javax.inject.Inject

data class WaitlistUiState(
    val entries: List<WaitlistEntry> = emptyList(),
    val isLoading: Boolean = false,
    val statusFilter: WaitlistStatus? = WaitlistStatus.WAITING,
    /** hz:446f6f48:D5: la lista no se pudo leer; con «No hay solicitudes» se volvía a agregar a quien sí había quedado. */
    val falloAlCargar: FalloDeLectura? = null,
    /** hz:fa9494ad:D9 (Codex r4 #4): «Quitar» que el SERVIDOR rechazó (sin permiso, sin red); antes no decía nada. */
    val avisoAlQuitar: String? = null,
    /** hz:446f6f48:D5: un «Agregar» va en camino; otro toque no manda nada (tres toques dejaban tres filas iguales). */
    val agregando: Boolean = false,
    /** hz:446f6f48:D5: título y texto del aviso cuando «Agregar» falla o se queda sin respuesta; antes no decía nada. */
    val avisoAlAgregar: Pair<String, String>? = null,
)

@HiltViewModel
class WaitlistViewModel @Inject constructor(
    private val repository: WaitlistRepository,
    private val customersRepository: CustomersRepository,
    private val secureStorage: SecureStorage,
) : ViewModel() {

    val zone: ZoneId get() = ZoneId.of(secureStorage.venueTimezone ?: "America/Mexico_City")

    private val _state = MutableStateFlow(WaitlistUiState())
    val state: StateFlow<WaitlistUiState> = _state.asStateFlow()

    private val _customers = MutableStateFlow<List<Customer>>(emptyList())
    val customers: StateFlow<List<Customer>> = _customers.asStateFlow()

    init {
        cargarTodo()
        // Reload whenever a waitlist mutation happens elsewhere — e.g. a promote that finishes
        // through the create-reservation flow — so the row leaves the "Esperando" filter
        // without requiring a manual filter toggle.
        viewModelScope.launch {
            repository.changes.collect { load() }
        }
    }

    fun setFilter(status: WaitlistStatus?) {
        _state.update { it.copy(statusFilter = status) }
        load()
    }

    /** Al abrir y en «Reintentar»: abierta sin internet, sin esto volvía la lista y «Buscar cliente» seguía vacío. */
    fun cargarTodo() {
        load()
        viewModelScope.launch {
            customersRepository.fetchCustomers().onSuccess { _customers.value = it }
        }
    }

    fun load() {
        _state.update { it.copy(isLoading = true, falloAlCargar = null) }
        viewModelScope.launch {
            val r = repository.fetchEntries(_state.value.statusFilter)
            _state.update { ui ->
                if (r.isSuccess) {
                    ui.copy(isLoading = false, entries = r.getOrNull().orEmpty(), falloAlCargar = null)
                } else {
                    ui.copy(isLoading = false, falloAlCargar = r.exceptionOrNull()?.let(FalloDeLectura::de))
                }
            }
        }
    }

    fun addEntry(request: AddToWaitlistRequest, onResult: (Boolean, String?) -> Unit) {
        if (_state.value.agregando) return
        _state.update { it.copy(agregando = true) }
        viewModelScope.launch {
            try {
                repository.addEntry(request)
                    .onSuccess {
                        load()
                        onResult(true, null)
                    }
                    .onFailure { e ->
                        avisarQueNoSeAgrego(e)
                        onResult(false, e.message)
                    }
            } finally {
                // Siempre, también si algo lanza: con la bandera puesta, RECEPCIÓN ya no podría agregar a nadie.
                _state.update { it.copy(agregando = false) }
            }
        }
    }

    private fun avisarQueNoSeAgrego(e: Throwable) {
        // El SERVIDOR pudo anotarlo, y un «inténtalo de nuevo» lo repetiría: se mandó y no hubo respuesta, o contestó un 5xx de un
        // intermediario («HTTP 502: <html>…», `apiErrorMessage`) o un 2xx ilegible. Un 5xx con el JSON del SERVIDOR sí es un «no»: tras
        // guardar la fila sólo escribe la bitácora.
        val sinRespuesta = e is IOException && e !is SesionSinRenovar && e !is SesionCambiada && !nuncaSalio(e)
        val enDuda = sinRespuesta || e is SerializationException || e.message.orEmpty().startsWith("HTTP 5")
        val aviso = if (enDuda) {
            "No se pudo confirmar" to "No hubo respuesta, pero puede que sí haya quedado. Cuando vuelva la conexión, abre otra vez la " +
                "lista de espera y revisa si ya está antes de agregarlo de nuevo."
        } else {
            val respaldo = "No se pudo agregar a la lista de espera. Inténtalo de nuevo."
            // Un «no» sin JSON llega como «HTTP 413: <html>…»: eso no se le enseña a nadie.
            "No se pudo agregar" to ServerErrorText.humanize(e, respaldo).let { if (it.startsWith("HTTP ")) respaldo else it }
        }
        _state.update { it.copy(avisoAlAgregar = aviso) }
        if (enDuda) load()
    }

    fun descartarAvisoAlAgregar() {
        _state.update { it.copy(avisoAlAgregar = null) }
    }

    /** Codex r5 #2: un segundo toque de «Quitar» sobre la misma fila mientras va el primero no se manda. */
    private val quitando = mutableSetOf<String>()

    fun removeEntry(id: String) {
        if (!quitando.add(id)) return
        viewModelScope.launch {
            repository.removeEntry(id)
                // Quitada, se queda apartada: la fila sale al recargar y otro toque antes de eso no se manda.
                .onSuccess { load() }
                .onFailure { e ->
                    quitando.remove(id)
                    _state.update {
                        it.copy(
                            avisoAlQuitar = com.avoqado.pos.core.data.network.ServerErrorText.humanize(
                                e,
                                "No se pudo quitar de la lista de espera. Inténtalo de nuevo.",
                            ),
                        )
                    }
                }
        }
    }

    fun descartarAvisoAlQuitar() {
        _state.update { it.copy(avisoAlQuitar = null) }
    }
}
