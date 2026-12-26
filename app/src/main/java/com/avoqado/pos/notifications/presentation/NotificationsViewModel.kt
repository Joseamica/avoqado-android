package com.avoqado.pos.notifications.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.notifications.data.NotificationsRepository
import com.avoqado.pos.notifications.data.VigilanteDeAvisos
import com.avoqado.pos.notifications.data.model.AppNotification
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class NotificationsViewModel @Inject constructor(
    private val repository: NotificationsRepository,
    private val secureStorage: SecureStorage,
    private val vigilante: VigilanteDeAvisos,
) : ViewModel() {

    /** La reserva de mesa que espera su franja: si ya está en la lista que se ve, no hace falta. */
    val avisoDeMesa: StateFlow<AppNotification?> get() = vigilante.deMesa
    fun yaLaVe(id: String) = vigilante.entendido(id)

    val notifications: StateFlow<List<AppNotification>> = repository.avisos.map { it?.lista.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, repository.avisos.value?.lista.orEmpty())

    /** Sube cada vez que alguien entra, también con su propio PIN. */
    val generacionDeSesion: StateFlow<Long> get() = secureStorage.generacionDeSesion

    /** A dónde lleva el aviso, contra la sucursal activa y las del selector ([decidirDestino]). */
    internal fun destinoDe(aviso: AppNotification): DestinoDelAviso? =
        decidirDestino(aviso, secureStorage.venueId, secureStorage.venuesList)

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    fun refresh() {
        viewModelScope.launch {
            _isLoading.value = true
            repository.fetchNotifications()
            _isLoading.value = false
        }
    }

    fun markAsRead(notificationId: String) {
        viewModelScope.launch {
            repository.markAsRead(notificationId)
        }
    }

    fun markAllAsRead() {
        viewModelScope.launch {
            repository.markAllAsRead()
        }
    }
}
