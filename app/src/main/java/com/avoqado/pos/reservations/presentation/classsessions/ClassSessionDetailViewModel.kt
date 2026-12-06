package com.avoqado.pos.reservations.presentation.classsessions

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.AddAttendeeRequest
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionAttendee
import com.avoqado.pos.reservations.data.model.UpdateClassSessionRequest
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Provider

@HiltViewModel
class ClassSessionDetailViewModel @Inject constructor(
    private val repository: ClassSessionRepository,
    private val customersRepository: CustomersRepository,
    private val staffRepository: StaffRepository,
    private val secureStorage: SecureStorage,
    private val classCheckoutSeed: ClassCheckoutSeed,
    savedStateHandle: SavedStateHandle,
    reservationRepository: ReservationRepository,
    capabilityProvider: Provider<ReservationsCapability>,
    connectivity: ConnectivityMonitor,
) : ViewModel() {
    private val sessionId: String = savedStateHandle.get<String>("sessionId").orEmpty()
    val zone: ZoneId get() = ZoneId.of(secureStorage.venueTimezone ?: "America/Mexico_City")

    private val _session = MutableStateFlow<ClassSession?>(null)
    val session: StateFlow<ClassSession?> = _session.asStateFlow()

    /**
     * D3 (hz:3306cf47:D3): por qué la clase en pantalla no está al día, o `null` si lo está. Con [session] es la copia que ya
     * vio el Calendario (sólo para ver: nada se cambia); sin [session], no hay nada que enseñar y la pantalla ofrece
     * «Reintentar». Antes la pantalla se quedaba en «Cargando clase...» para siempre.
     */
    data class Aviso(val fallo: FalloDeLectura, val texto: String)

    private val _aviso = MutableStateFlow<Aviso?>(null)
    val aviso: StateFlow<Aviso?> = _aviso.asStateFlow()

    private val _customers = MutableStateFlow<List<Customer>>(emptyList())
    val customers: StateFlow<List<Customer>> = _customers.asStateFlow()

    private val _staff = MutableStateFlow<List<StaffMember>>(emptyList())
    val staff: StateFlow<List<StaffMember>> = _staff.asStateFlow()

    private val _isSubmitting = MutableStateFlow(false)
    val isSubmitting: StateFlow<Boolean> = _isSubmitting.asStateFlow()

    private val _message = MutableStateFlow<Result<String>?>(null)
    val message: StateFlow<Result<String>?> = _message.asStateFlow()

    /** One-shot signal: a seat was reserved and the cart was seeded — the
     *  screen should navigate to the Checkout tab so the cashier can charge. */
    private val _navigateToCheckout = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val navigateToCheckout: SharedFlow<Unit> = _navigateToCheckout.asSharedFlow()

    // MARK: - D4 · «Sí llegó» desde la lista de la clase (también de una clase que ya pasó)

    private val capability = capabilityProvider.get()

    val isOnline: StateFlow<Boolean> = combine(connectivity.isConnected, connectivity.isServerReachable) { red, servidor -> red && servidor }
        .stateIn(viewModelScope, SharingStarted.Eagerly, connectivity.isFullyConnected)

    /** Al corregirse (o si ya no aplicaba), la lista se vuelve a pedir: la persona pasa de «No se presentó» a los asistentes. */
    val undo = UndoNoShowFlow(reservationRepository, viewModelScope, { secureStorage.venueTimezone }, onStale = { refresh() }) { refresh() }

    /** Con permiso de editar reservaciones; nunca en la falta de un pase (se corrige desde su app). */
    fun canUndo(noShow: ClassSessionAttendee): Boolean = capability.canUpdate && noShow.aggregatorBooking == null

    fun undoNoShow(noShow: ClassSessionAttendee) {
        val s = _session.value ?: return
        if (!canUndo(noShow)) return
        val time = UndoNoShowTexts.hhmm(s.startsAt, secureStorage.venueTimezone) ?: "--:--"
        undo.start(noShow.id, UndoNoShowTexts.title(UndoNoShowTexts.shortName(noShow.customer, noShow.guestName), s.title, time))
    }

    init {
        refresh()
        viewModelScope.launch { customersRepository.fetchCustomers().onSuccess { _customers.value = it } }
        viewModelScope.launch { staffRepository.getActiveStaff().onSuccess { _staff.value = it } }
        // Recarga reactiva: la disparó un cambio, no un dedo.
        viewModelScope.launch { repository.changes.collect { refresh(background = true) } }
        // D3: al VOLVER la red (un cambio, no el valor de ahora), lo que no estaba al día se vuelve a pedir solo.
        viewModelScope.launch { isOnline.drop(1).collect { online -> if (online && _aviso.value != null) refresh() } }
    }

    /**
     * @param background la recarga corre SOLA (tras un cambio hecho en otro
     * lado). La carga inicial NO va marcada: el usuario abrió ESTA sesión y su
     * fracaso impide exactamente lo que pidió.
     */
    fun refresh(background: Boolean = false) {
        if (sessionId.isBlank()) return
        viewModelScope.launch {
            repository.fetchOne(sessionId, background = background).fold(
                onSuccess = {
                    _session.value = it
                    _aviso.value = null
                },
                onFailure = { error ->
                    // Con la clase al día en pantalla, una recarga que falla no cambia nada (como antes).
                    if (_session.value != null && _aviso.value == null) return@fold
                    // «Sin conexión» lo decide ESTA petición, no la bandera del aparato (memoria
                    // bandera-de-conexion-vieja-no-decide-el-texto): un 403 o un 404 dicen su motivo y no enseñan la copia.
                    val fallo = FalloDeLectura.de(error)
                    val copia = if (fallo == FalloDeLectura.SIN_RED) repository.ultimaVista(sessionId) else null
                    _session.value = copia
                    _aviso.value = Aviso(
                        fallo,
                        when {
                            copia != null -> SIN_RED_CON_COPIA
                            fallo == FalloDeLectura.SIN_RED -> SIN_RED_SIN_COPIA
                            // `ClassSessionApi` ya trae el motivo en español («Sesión no encontrada»); un JSON roto, no.
                            else -> (error as? IllegalStateException)?.message ?: "Vuelve a intentarlo en un momento."
                        },
                    )
                },
            )
        }
    }

    fun addCustomer(customer: Customer) {
        addAttendee(
            AddAttendeeRequest(
                customerId = customer.id,
                guestName = customer.fullName,
                guestPhone = customer.phone,
                guestEmail = customer.email,
            ),
            "¡Asistente agregado!",
        )
    }

    fun addGuest(name: String, phone: String?, email: String?) {
        addAttendee(
            AddAttendeeRequest(
                guestName = name,
                guestPhone = phone?.takeIf { it.isNotBlank() },
                guestEmail = email?.takeIf { it.isNotBlank() },
            ),
            "¡Asistente agregado!",
        )
    }

    // ── Walk-in "Inscribir y cobrar" (Square-style: reserve seat → seed cart → go to register) ──

    fun addCustomerAndCharge(customer: Customer, partySize: Int) {
        addAttendeeAndCharge(
            AddAttendeeRequest(
                customerId = customer.id,
                guestName = customer.fullName,
                guestPhone = customer.phone,
                guestEmail = customer.email,
                partySize = partySize,
            ),
        )
    }

    fun addGuestAndCharge(name: String, phone: String?, email: String?, partySize: Int) {
        addAttendeeAndCharge(
            AddAttendeeRequest(
                guestName = name,
                guestPhone = phone?.takeIf { it.isNotBlank() },
                guestEmail = email?.takeIf { it.isNotBlank() },
                partySize = partySize,
            ),
        )
    }

    /**
     * Reserves the seat(s) (server re-checks capacity atomically via FOR UPDATE
     * — this is the no-oversell guarantee), then drops the class product into
     * the cross-screen seed and signals the screen to jump to the Checkout tab.
     * The actual charge happens in the normal register flow.
     */
    private fun addAttendeeAndCharge(request: AddAttendeeRequest) {
        val s = _session.value
        if (s == null) {
            _message.value = Result.failure(Exception("Clase no disponible"))
            return
        }
        // Local fast-fail; the server still re-checks capacity under a row lock.
        if (s.enrolled + request.partySize > s.capacity) {
            _message.value = Result.failure(Exception("Sesión llena (${s.enrolled}/${s.capacity})"))
            return
        }
        if (_isSubmitting.value) return
        // D13 (Codex r2 #4): la sucursal de la inscripción se lee AL PEDIR; si la cajera cambia de sucursal mientras viaja, la
        // clase sigue siendo de la sucursal donde se inscribió.
        val sucursalAlInscribir = secureStorage.venueId
        viewModelScope.launch {
            _isSubmitting.value = true
            repository.addAttendee(sessionId, request).fold(
                onSuccess = { attendee ->
                    classCheckoutSeed.put(
                        ClassCheckoutSeed.Seed(
                            productId = s.productId,
                            quantity = request.partySize,
                            reservationId = attendee.id,
                            // D13: para el aviso «Clase pendiente» y para que no entre en otra sucursal.
                            persona = request.guestName,
                            venueId = sucursalAlInscribir,
                        ),
                    )
                    refresh()
                    _navigateToCheckout.tryEmit(Unit)
                },
                onFailure = { error ->
                    _message.value = Result.failure(error)
                },
            )
            _isSubmitting.value = false
        }
    }

    fun removeAttendee(reservationId: String) {
        submit("¡Asistente eliminado!") { repository.removeAttendee(sessionId, reservationId) }
    }

    fun cancel() {
        submit("Sesión cancelada") { repository.cancel(sessionId) }
    }

    fun update(capacity: Int, assignedStaffId: String?, internalNotes: String?) {
        submit("¡Clase actualizada!") {
            repository.update(
                sessionId,
                UpdateClassSessionRequest(
                    capacity = capacity,
                    assignedStaffId = assignedStaffId,
                    internalNotes = internalNotes?.takeIf { it.isNotBlank() },
                ),
            )
        }
    }

    private fun addAttendee(request: AddAttendeeRequest, success: String) {
        val s = _session.value
        if (s != null && s.enrolled >= s.capacity) {
            _message.value = Result.failure(Exception("Sesión llena (${s.enrolled}/${s.capacity})"))
            return
        }
        submit(success) { repository.addAttendee(sessionId, request) }
    }

    companion object {
        const val SIN_RED_CON_COPIA = "Sin conexión: es lo último que se vio. Para cambiar algo, espera a que vuelva la red."
        const val SIN_RED_SIN_COPIA = "La clase se verá sola al volver la red."
    }

    private fun <T> submit(success: String, block: suspend () -> Result<T>) {
        if (_isSubmitting.value) return
        viewModelScope.launch {
            _isSubmitting.value = true
            val result = block().map { success }
            _message.value = result
            if (result.isSuccess) refresh()
            _isSubmitting.value = false
        }
    }
}
