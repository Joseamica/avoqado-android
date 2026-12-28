package com.avoqado.pos.reservations.presentation.create

import com.avoqado.pos.core.util.VenueTimeZone
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.model.CreateCustomerRequest
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.StaffMember
import com.avoqado.pos.pos.data.StaffRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationTimeSlot
import com.avoqado.pos.reservations.data.WaitlistRepository
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.domain.CreateReservationDraft
import com.avoqado.pos.reservations.domain.MesasOcupadas
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.domain.ReservationStateMachine
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.domain.cosaQueSeReserva
import com.avoqado.pos.reservations.domain.minutosAlReservar
import com.avoqado.pos.reservations.domain.seReserva
import com.avoqado.pos.reservations.domain.reservaMesas
import com.avoqado.pos.reservations.presentation.components.displayLabel
import com.avoqado.pos.tables.data.Table
import com.avoqado.pos.tables.data.TablesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@HiltViewModel
class CreateReservationViewModel @Inject constructor(
    private val repository: ReservationRepository,
    private val customersRepository: CustomersRepository,
    private val productsRepository: ProductsRepository,
    private val tablesRepository: TablesRepository,
    private val staffRepository: StaffRepository,
    private val waitlistRepository: WaitlistRepository,
    private val secureStorage: SecureStorage,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    /**
     * D6 · B: la llave del formulario, guardada ANTES de mandar y en el estado guardado (sobrevive si Android cierra la app en
     * segundo plano). Todo «Crear» o «Guardar» de este formulario lleva la misma: el SERVIDOR hace una sola cita.
     */
    private fun llaveDelFormulario(): String =
        savedStateHandle.get<String>(LLAVE_DEL_FORMULARIO)
            ?: java.util.UUID.randomUUID().toString().also { savedStateHandle[LLAVE_DEL_FORMULARIO] = it }

    val zone: ZoneId get() = ZoneId.of(secureStorage.venueTimezone ?: "America/Mexico_City")

    private val _draft = MutableStateFlow(CreateReservationDraft())
    val draft: StateFlow<CreateReservationDraft> = _draft.asStateFlow()

    private val _isSubmitting = MutableStateFlow(false)
    val isSubmitting: StateFlow<Boolean> = _isSubmitting.asStateFlow()

    private val _result = MutableStateFlow<Result<Reservation>?>(null)
    val result: StateFlow<Result<Reservation>?> = _result.asStateFlow()

    private val _isEditing = MutableStateFlow(false)
    val isEditing: StateFlow<Boolean> = _isEditing.asStateFlow()

    /** D6 · A: al editar, si ya se leyó la reserva. Sin ella no se pinta un formulario vacío ni se puede «Guardar». */
    private val _editLoaded = MutableStateFlow(true)
    val editLoaded: StateFlow<Boolean> = _editLoaded.asStateFlow()

    /** Por qué no se pudo leer la reserva a editar (sin red: «para editar necesitas internet»), con «Reintentar». */
    private val _editLoadError = MutableStateFlow<String?>(null)
    val editLoadError: StateFlow<String?> = _editLoadError.asStateFlow()

    // Slots REALMENTE reservables del día seleccionado — el server aplica
    // horario de operación, intervalo, pacing y aviso mínimo, así que el
    // picker no ofrece horas imposibles. null = cargando. En modo legacy la
    // sección conserva su fallback estático; en modo staff-aware una falla se
    // expone por separado para no ofrecer horas que el server no confirmó.
    private val _availableSlots = MutableStateFlow<List<ReservationTimeSlot>?>(null)
    val availableSlots: StateFlow<List<ReservationTimeSlot>?> = _availableSlots.asStateFlow()

    private val _slotLoadError = MutableStateFlow<String?>(null)
    val slotLoadError: StateFlow<String?> = _slotLoadError.asStateFlow()
    private var slotsJob: kotlinx.coroutines.Job? = null

    private val _staffAware = MutableStateFlow(false)
    val staffAware: StateFlow<Boolean> = _staffAware.asStateFlow()

    private val _eligibleStaffAvailable = MutableStateFlow(true)
    val eligibleStaffAvailable: StateFlow<Boolean> = _eligibleStaffAvailable.asStateFlow()

    private val _requiresSlotReselection = MutableStateFlow(false)
    val requiresSlotReselection: StateFlow<Boolean> = _requiresSlotReselection.asStateFlow()

    private val _overCapacityConfirmation = MutableStateFlow<String?>(null)
    val overCapacityConfirmation: StateFlow<String?> = _overCapacityConfirmation.asStateFlow()

    /** hz:fa9494ad:D9: «Puede que esta cita ya exista»: la cita activa de la misma persona, a la misma hora y servicio. */
    data class AvisoDeCitaDuplicada(val id: String, val texto: String)

    private val _citaDuplicada = MutableStateFlow<AvisoDeCitaDuplicada?>(null)
    val citaDuplicada: StateFlow<AvisoDeCitaDuplicada?> = _citaDuplicada.asStateFlow()

    private var allStaff: List<StaffMember> = emptyList()
    private var staffMappingJob: kotlinx.coroutines.Job? = null

    private fun usesStaffAwareAppointment(draft: CreateReservationDraft = _draft.value): Boolean =
        _staffAware.value && draft.productType == "APPOINTMENTS_SERVICE"

    fun loadSlots() {
        val d = _draft.value
        slotsJob?.cancel()
        slotsJob = viewModelScope.launch {
            _availableSlots.value = null
            _slotLoadError.value = null
            if (usesStaffAwareAppointment(d) && !_eligibleStaffAvailable.value) {
                _availableSlots.value = emptyList()
                return@launch
            }
            // Al editar sin agenda por personal, la hora es fija y la lista sólo dice quién está libre: con la persona o el servicio,
            // la propia cita ocuparía su hora.
            val soloQuienEstaLibre = _isEditing.value && !_staffAware.value
            val respuesta = repository.availableSlots(
                date = d.date,
                durationMin = d.durationMinutes,
                zone = zone,
                productId = d.productId.takeUnless { soloQuienEstaLibre },
                staffId = d.assignedStaffId.takeUnless { soloQuienEstaLibre },
                includeFull = usesStaffAwareAppointment(d),
                windowSemantics = "base".takeIf { usesStaffAwareAppointment(d) },
            )
            ensureActive() // la consulta de otro día, ya reemplazada, no deja su falla encima de la nueva
            respuesta
                .onSuccess { _availableSlots.value = it }
                .onFailure {
                    _slotLoadError.value =
                        if (usesStaffAwareAppointment(d)) "No se pudieron cargar los horarios. Reintenta."
                        else "No pudimos comprobar los horarios. Al guardar se revisa si la hora está libre."
                }
            // Legacy: null conserva el fallback estático de la UI, que dice que no se comprobó. Staff-aware:
            // null + slotLoadError bloquea selección y muestra un reintento.
        }
    }

    private var editingId: String? = null
    /** Al editar, la reserva como se leyó la última vez: viaja lo que la persona cambió desde ahí. */
    private var leida: CreateReservationDraft? = null
    private var cargaAlEditar: kotlinx.coroutines.Job? = null
    /** Lo que se aparta sin servicio o con uno sin duración propia. `null`: todavía no se leen los Ajustes, y no se adivina. */
    private val _minutosDeLosAjustes = MutableStateFlow<Int?>(null)
    val minutosDeLosAjustes: StateFlow<Int?> = _minutosDeLosAjustes.asStateFlow()
    /** En qué orden se pidieron los Ajustes, para que una respuesta vieja no pise a la nueva. */
    private var ajustesPedidos = 0
    private var ajustesPuestos = 0
    private var promoteWaitlistId: String? = null

    private val _customers = MutableStateFlow<List<Customer>>(emptyList())
    val customers: StateFlow<List<Customer>> = _customers.asStateFlow()

    /** hz:b0318b41:D7 · `null`: cargando. `false`: no se pudo, y la lista lo dice: no es lo mismo que un negocio sin clientes. */
    private val _clientesLeidos = MutableStateFlow<Boolean?>(null)
    val clientesLeidos: StateFlow<Boolean?> = _clientesLeidos.asStateFlow()

    private val _customerError = MutableStateFlow<String?>(null)
    val customerError: StateFlow<String?> = _customerError.asStateFlow()

    private val _isCreatingCustomer = MutableStateFlow(false)
    val isCreatingCustomer: StateFlow<Boolean> = _isCreatingCustomer.asStateFlow()

    val products: StateFlow<List<Product>> = productsRepository.products

    private val _tables = MutableStateFlow<List<Table>>(emptyList())
    val tables: StateFlow<List<Table>> = _tables.asStateFlow()

    /** `null`: cargando. `false`: no se pudo, y la pantalla lo dice: no es lo mismo que un negocio sin mesas. */
    private val _mesasLeidas = MutableStateFlow<Boolean?>(null)
    val mesasLeidas: StateFlow<Boolean?> = _mesasLeidas.asStateFlow()

    val cosa: String = cosaQueSeReserva(secureStorage.venueType)

    /** Al editar: la reserva ya venía sin servicio (una mesa). El lugar de una clase tampoco lo trae y no es lo mismo. */
    private val _editandoMesa = MutableStateFlow(false)

    /** hz:4088e050:D4: su servicio y su hora son los de la clase; el SERVIDOR no deja cambiarlos. */
    private val _editandoClase = MutableStateFlow(false)
    val editandoClase: StateFlow<Boolean> = _editandoClase.asStateFlow()

    /**
     * hz:c4dc4b15:D1: la hora elegida ya no está libre. Sólo avisa: decide el SERVIDOR al guardar. Sin la lista no se sabe y no dice nada.
     * Con agenda por personal ya se pide volver a elegir la hora; quien llegó sin apartar entra a la hora que es.
     */
    val avisoDeHora: StateFlow<String?> = combine(_draft, _availableSlots, _staffAware, _editandoClase) { d, lista, porPersonal, deClase ->
        val hora = d.time.format(DateTimeFormatter.ofPattern("HH:mm"))
        val enLaLista = lista?.find { it.time == d.time }
        when {
            lista == null || porPersonal || deClase -> null
            // Su propia cita la tiene ocupada: sólo se pregunta por otra persona.
            _isEditing.value -> "${d.assignedStaffName} no está libre a las $hora.".takeIf {
                d.assignedStaffId != null && d.assignedStaffId != leida?.assignedStaffId &&
                    enLaLista?.personalLibre?.contains(d.assignedStaffId) == false
            }
            else -> "Las $hora no están entre los horarios disponibles.".takeIf {
                enLaLista == null && d.channel != ReservationChannel.WALK_IN &&
                    d.date.atTime(d.time).isAfter(VenueTimeZone.now(zone.id).toLocalDateTime())
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * hz:c4dc4b15:D1: la lista viene en camino o no llegó, y las horas de siempre siguen a la vista: se dice que no están comprobadas.
     * `null` en los caminos donde [avisoDeHora] tampoco habla.
     */
    val horasSinComprobar: StateFlow<String?> = combine(
        _draft, _availableSlots, _slotLoadError, _staffAware, _editandoClase,
    ) { d, lista, falla, porPersonal, deClase ->
        val laDeSiempre = _isEditing.value && (d.assignedStaffId == null || d.assignedStaffId == leida?.assignedStaffId)
        if (lista != null || porPersonal || deClase || laDeSiempre || d.channel == ReservationChannel.WALK_IN) null
        else falla ?: "Revisando qué horarios están libres…"
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _seOfreceAnticipo = MutableStateFlow(false)

    /** hz:0e9fdf20:D23: el interruptor «Pedir anticipo», donde hay de dónde descontarlo. Cuánto se le puede pedir lo dice su ficha, ya creada. */
    val ofreceAnticipo: StateFlow<Boolean> = combine(_seOfreceAnticipo, _isEditing, _draft, productsRepository.products) { seOfrece, editando, d, productos ->
        seOfrece && !editando && (productos.find { it.id == d.productId }?.priceInCents ?: 0) > 0 &&
            ReservationsCapability.fromPermissions(secureStorage.venuePermissions).let { it.canUpdate || it.canCharge }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _pedirAnticipo = MutableStateFlow(false)
    val pedirAnticipo: StateFlow<Boolean> = _pedirAnticipo.asStateFlow()

    fun ponerPedirAnticipo(prendido: Boolean) {
        _pedirAnticipo.value = prendido
    }

    /** La cita quedó creada: el id de la ficha que hay que abrir para pedir el anticipo, o null si no se pidió. */
    fun fichaParaPedirAnticipo(): String? =
        _result.value?.getOrNull()?.id?.takeIf { _pedirAnticipo.value && ofreceAnticipo.value }?.also(repository::pedirAnticipoAlAbrir)

    /** hz:b0318b41:D1: una mesa se reserva sin elegir servicio. */
    val servicioOpcional: StateFlow<Boolean> = combine(_isEditing, _editandoMesa) { editando, deMesa ->
        if (editando) deMesa else reservaMesas(secureStorage.venueType)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** El rato de esta reserva. [minutos] `null`: los que el negocio aparta por omisión, que los sabe el SERVIDOR. */
    private data class Rato(val inicio: java.time.LocalDateTime, val minutos: Int?, val productId: String?)

    /** Un alta sin respuesta: si sí entró, la mesa «ocupada» sería la de esta misma reserva. Hasta cerrar el formulario no se sabe. */
    private val _altaEnDuda = MutableStateFlow(false)
    private val _preguntasDeMesas = MutableStateFlow(0)

    /** hz:dfe25992:D27: con otro rato, lo que se sabía ya no dice nada; al volver a preguntar por el mismo, se queda hasta la respuesta. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val mesasOcupadas: StateFlow<MesasOcupadas> = combine(_draft, _tables, _editLoaded, _altaEnDuda) { d, mesas, leida, enDuda ->
        val rato = Rato(d.date.atTime(d.time), d.durationMinutes.takeIf { d.productId != null }, d.productId)
        rato.takeIf { leida && mesas.any { it.seReserva } } to enDuda
    }.distinctUntilChanged().transformLatest { (rato, enDuda) ->
        emit(if (enDuda) MesasOcupadas.NoSeSabe else MesasOcupadas.Revisando)
        if (rato != null && !enDuda) emitAll(_preguntasDeMesas.mapLatest { mesasOcupadasEn(rato) })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, MesasOcupadas.Revisando)

    private suspend fun mesasOcupadasEn(rato: Rato): MesasOcupadas {
        val inicio = VenueTimeZone.fromLocalDateTime(rato.inicio, zone.id).toInstant()
        val respuesta = repository.reservedTables(inicio, rato.minutos, rato.productId, editingId)
        currentCoroutineContext().ensureActive() // el repositorio se traga la cancelación: una pregunta reemplazada no contesta nada
        return respuesta.fold({ MesasOcupadas.Son(it) }, { MesasOcupadas.NoSeSabe })
    }

    /** Otra persona pudo apartar una mesa desde la última vez. Si ni siquiera cargaron las mesas, se piden otra vez. */
    fun preguntarMesas() {
        _preguntasDeMesas.update { it + 1 }
        if (_mesasLeidas.value == false) cargarMesas()
    }

    private fun cargarMesas() {
        _mesasLeidas.value = null
        viewModelScope.launch {
            _mesasLeidas.value = tablesRepository.fetchTables().onSuccess { _tables.value = it }.isSuccess
        }
    }

    private val _staff = MutableStateFlow<List<StaffMember>>(emptyList())
    val staff: StateFlow<List<StaffMember>> = _staff.asStateFlow()

    init {
        seedFromNavArgs(savedStateHandle)
        cargarClientes()
        viewModelScope.launch {
            productsRepository.fetchProducts()
            reconcileSelectedProduct()
        }
        viewModelScope.launch { productsRepository.products.collect { if (ponerMinutosSiFaltan()) loadSlots() } }
        viewModelScope.launch {
            leerAjustes().onFailure { loadSlots() } // si no, la lista no se pide y se quedaría «Revisando…»
        }
        cargarMesas()
        viewModelScope.launch {
            staffRepository.getActiveStaff().onSuccess {
                allStaff = it
                refreshStaffForCurrentProduct()
            }
        }
    }

    private suspend fun leerAjustes(): Result<*> {
        val turno = ++ajustesPedidos
        return repository.reservationSettings().onSuccess { settings ->
            if (turno <= ajustesPuestos) return@onSuccess
            ajustesPuestos = turno
            _staffAware.value = settings.isStaffAware
            _seOfreceAnticipo.value = settings.depositRequestsOffered
            _minutosDeLosAjustes.value = settings.scheduling.defaultDurationMin ?: 60
            ponerMinutosSiFaltan()
            refreshStaffForCurrentProduct()
            loadSlots()
        }
    }

    /**
     * hz:c4dc4b15:D3: la duración se toma al elegir el servicio y no se mueve sola, como en Square: se guarda la que se ve. Cambia si se
     * vuelve a elegir o si el SERVIDOR la rechaza. Aquí sólo se llena si al elegirlo todavía no se sabía.
     * @return si la llenó: los horarios se pidieron sin ella.
     */
    private fun ponerMinutosSiFaltan(): Boolean {
        val d = _draft.value
        if (_isEditing.value || d.durationMinutes != null) return false
        val minutos = minutosAlReservar(d.productId?.let { productsRepository.getProduct(it) }, _minutosDeLosAjustes.value) ?: return false
        _draft.update { it.copy(durationMinutes = minutos) }
        return true
    }

    private fun seedFromNavArgs(handle: SavedStateHandle) {
        val date = handle.get<String>("date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val time = handle.get<String>("time")?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
        val isWalkIn = handle.get<String>("walkin")?.equals("true", ignoreCase = true) ?: false
        val editId = handle.get<String>("editingId")

        if (editId != null) {
            editingId = editId
            _isEditing.value = true
            _editLoaded.value = false
            retryEditLoad()
            return
        }

        val promoteId = handle.get<String>("promoteWaitlistId")
        if (promoteId != null) {
            promoteWaitlistId = promoteId
            val prefillCustomerId = handle.get<String>("prefillCustomerId")
            val prefillGuestName = handle.get<String>("prefillGuestName")
            // Codex p1 #4 de D9: con el teléfono de la lista de espera, el SERVIDOR reconoce a la persona si ya tiene esa cita.
            // Codex r2 #7 y r4 #1: uno de más de 20 caracteres (la lista de espera lo admite; puede traer extensión) el alta lo
            // rechaza: se deja vacío, como antes, en vez de inventar otro número.
            val prefillGuestPhone = handle.get<String>("prefillGuestPhone")?.takeIf { it.length <= 20 }
            val prefillPartySize = handle.get<String>("prefillPartySize")?.toIntOrNull()
            val prefillStart = handle.get<String>("prefillStart")?.let {
                runCatching { VenueTimeZone.at(java.time.Instant.parse(it), zone.id) }.getOrNull()
            }
            _draft.update { d ->
                d.copy(
                    customerId = prefillCustomerId,
                    customerName = prefillGuestName,
                    isGuest = prefillCustomerId == null,
                    guestName = if (prefillCustomerId == null) prefillGuestName else null,
                    guestPhone = if (prefillCustomerId == null) prefillGuestPhone else null,
                    partySize = prefillPartySize ?: d.partySize,
                    date = prefillStart?.toLocalDate() ?: d.date,
                    time = prefillStart?.toLocalTime() ?: d.time,
                    channel = ReservationChannel.WALK_IN,
                )
            }
            return
        }

        if (date == null && time == null && !isWalkIn) return

        _draft.update { d ->
            d.copy(
                date = date ?: d.date,
                time = time ?: if (isWalkIn) nextQuarterHour(VenueTimeZone.now(zone.id).toLocalTime()) else d.time,
                isGuest = if (isWalkIn) true else d.isGuest,
                guestName = if (isWalkIn) "Sin $cosa" else d.guestName,
                channel = if (isWalkIn) ReservationChannel.WALK_IN else d.channel,
            )
        }
    }

    private fun seedFromReservation(r: Reservation): CreateReservationDraft {
        val startInstant = java.time.Instant.parse(r.startsAt)
        val zoned = VenueTimeZone.at(startInstant, zone.id)
        return CreateReservationDraft(
            customerId = r.customerId,
            customerName = r.customer?.fullName,
            guestName = r.guestName,
            guestPhone = r.guestPhone,
            guestEmail = r.guestEmail,
            isGuest = r.customerId == null && !r.guestName.isNullOrBlank(),
            productId = r.productId,
            productName = r.product?.name,
            durationMinutes = r.duration,
            date = zoned.toLocalDate(),
            time = zoned.toLocalTime(),
            partySize = r.partySize,
            tableId = r.tableId,
            tableNumber = r.table?.number,
            assignedStaffId = r.assignedStaffId,
            assignedStaffName = r.assignedStaff?.displayName,
            specialRequests = r.specialRequests,
            internalNotes = r.internalNotes,
        )
    }

    private fun nextQuarterHour(t: LocalTime): LocalTime {
        val minute = t.minute
        val rounded = ((minute / 15) + 1) * 15
        return if (rounded >= 60) t.plusHours(1).withMinute(0).withSecond(0).withNano(0)
        else t.withMinute(rounded).withSecond(0).withNano(0)
    }

    fun update(transform: (CreateReservationDraft) -> CreateReservationDraft) {
        _draft.update(transform)
    }

    /** `null` = «Sin servicio»: sólo donde es opcional. */
    fun selectProduct(product: Product?) {
        _draft.update {
            val conServicio = it.copy(productId = product?.id, productName = product?.name, productType = product?.type)
            val guardada = leida
            when {
                guardada == null -> conServicio.copy(
                    durationMinutes = minutosAlReservar(product, _minutosDeLosAjustes.value),
                    assignedStaffId = null,
                    assignedStaffName = null,
                )
                product?.id == it.productId -> conServicio
                // Al editar, el servidor conserva cuánto dura y quién la atiende: quien se eligió para otro servicio no se queda.
                else -> conServicio.copy(assignedStaffId = guardada.assignedStaffId, assignedStaffName = guardada.assignedStaffName)
            }
        }
        _requiresSlotReselection.value = usesStaffAwareAppointment()
        refreshStaffForCurrentProduct()
        loadSlots()
    }

    fun selectStaff(member: StaffMember?) {
        _draft.update {
            it.copy(
                assignedStaffId = member?.id,
                assignedStaffName = member?.fullName,
            )
        }
        if (usesStaffAwareAppointment()) _requiresSlotReselection.value = true
        loadSlots()
    }

    fun selectDate(date: LocalDate) {
        _draft.update { it.copy(date = date) }
        if (usesStaffAwareAppointment()) _requiresSlotReselection.value = true
        loadSlots()
    }

    fun selectTime(time: LocalTime) {
        _draft.update { it.copy(time = time) }
        _requiresSlotReselection.value = false
    }

    fun updatePartySize(partySize: Int) {
        _draft.update { it.copy(partySize = partySize.coerceIn(1, 50)) }
        if (usesStaffAwareAppointment()) _requiresSlotReselection.value = true
        loadSlots()
    }

    private fun reconcileSelectedProduct() {
        val fresh = _draft.value.productId?.let { productsRepository.getProduct(it) } ?: return
        _draft.update { it.copy(productName = fresh.name, productType = fresh.type) }
        refreshStaffForCurrentProduct()
    }

    private fun refreshStaffForCurrentProduct() {
        staffMappingJob?.cancel()
        val d = _draft.value
        if (!usesStaffAwareAppointment(d) || d.productId == null) {
            _staff.value = allStaff
            _eligibleStaffAvailable.value = true
            return
        }
        staffMappingJob = viewModelScope.launch {
            val lista = repository.productStaff(d.productId)
            ensureActive() // el repositorio se traga la cancelación: la lista de un servicio ya reemplazado no contesta nada
            lista
                .onSuccess { mapping ->
                    val eligibleIds = mapping.staff.mapTo(mutableSetOf()) { it.staffId }
                    val eligible = allStaff.filter { it.id in eligibleIds }
                    _staff.value = eligible
                    // Mapping existence is authoritative. A user without
                    // teams:read may not have names in allStaff, but can still
                    // choose "Cualquiera" and let the server auto-assign.
                    _eligibleStaffAvailable.value = eligibleIds.isNotEmpty()
                    // Quien se eligió antes de que llegara la lista y no lo da, se quita. Al editar regresa quien ya la atiende, que se
                    // queda aunque ya no dé ese servicio.
                    val elegido = _draft.value.assignedStaffId
                    if (elegido != null && elegido !in eligibleIds) {
                        _draft.update { it.copy(assignedStaffId = leida?.assignedStaffId, assignedStaffName = leida?.assignedStaffName) }
                    }
                }
                .onFailure {
                    // Permission/network fallback: keep the legacy roster visible;
                    // the transactional create remains authoritative.
                    _staff.value = allStaff
                    _eligibleStaffAvailable.value = true
                }
        }
    }

    /** Al abrir la lista y con «Reintentar». Al abrirla va en segundo plano: si el SERVIDOR dice que no, no sale el PIN de gerente. */
    fun preguntarClientes(conToque: Boolean = false) {
        if (_clientesLeidos.value == false) cargarClientes(background = !conToque)
    }

    private fun cargarClientes(background: Boolean = false) {
        _clientesLeidos.value = null
        viewModelScope.launch {
            _clientesLeidos.value = customersRepository.fetchCustomers(background = background).onSuccess { leidos ->
                // Quien se creó mientras no cargaban puede no venir en esta respuesta: se queda al frente.
                _customers.update { antes -> antes.filterNot { a -> leidos.any { it.id == a.id } } + leidos }
            }.isSuccess
        }
    }

    fun createCustomer(
        request: CreateCustomerRequest,
        onSuccess: (Customer) -> Unit = {},
    ) {
        if (_isCreatingCustomer.value) return
        _customerError.value = null
        // D7 (hz:95925cb6): lo que tenía elegida la recepcionista al tocar «Guardar». Si al llegar la respuesta ya eligió a otra
        // persona, la clienta nueva sólo entra a la lista: no le reemplaza a la que ella eligió.
        val alTocar = _draft.value.let { Triple(it.customerId, it.isGuest, it.guestName) }
        viewModelScope.launch {
            _isCreatingCustomer.value = true
            customersRepository.createCustomer(request)
                .onSuccess { customer ->
                    // Sin repetir: un alta confirmada al segundo toque puede ya venir en la lista, y `LazyColumn(key = id)` truena.
                    _customers.value = listOf(customer) + _customers.value.filterNot { it.id == customer.id }
                    val ahora = _draft.value.let { Triple(it.customerId, it.isGuest, it.guestName) }
                    if (ahora != alTocar) return@onSuccess
                    update { d ->
                        d.copy(
                            customerId = customer.id,
                            customerName = customer.fullName,
                            isGuest = false,
                            guestName = null,
                            guestPhone = null,
                            guestEmail = null,
                        )
                    }
                    onSuccess(customer)
                }
                .onFailure {
                    _customerError.value = it.message ?: "Error al crear cliente"
                }
            _isCreatingCustomer.value = false
        }
    }

    fun clearCustomerError() {
        _customerError.value = null
    }

    fun retryEditLoad() {
        val id = editingId ?: return
        if (cargaAlEditar?.isActive == true) return // dos toques en «Reintentar»: la segunda lectura borraría lo que ya se escribió
        _editLoadError.value = null
        cargaAlEditar = viewModelScope.launch {
            repository.fetchOne(id)
                .onSuccess { r ->
                    // La ficha abierta en esta tablet puede ir atrás: otra ya marcó la llegada y «Guardar» sólo daría un rechazo.
                    if (!ReservationStateMachine.canExecute(r.status, ReservationAction.UPDATE)) {
                        _editLoadError.value = "Esta $cosa ya está como «${r.status.displayLabel}» y no se puede editar."
                        return@onSuccess
                    }
                    // Lo que se cambie ahora es otro cambio, sobre lo recién leído: otra llave.
                    savedStateHandle.remove<String>(LLAVE_DEL_FORMULARIO)
                    val comoEsta = seedFromReservation(r)
                    leida = comoEsta
                    _draft.value = comoEsta
                    _editandoMesa.value = r.productId == null && r.noEsDeClase
                    _editandoClase.value = !r.noEsDeClase
                    refreshStaffForCurrentProduct() // la lista que venía en camino era del servicio que se había elegido
                    reconcileSelectedProduct()
                    _editLoaded.value = true
                }
                .onFailure { e ->
                    _editLoadError.value = if (com.avoqado.pos.core.data.network.ServerErrorText.isOffline(e)) {
                        ReservationRepository.mensajeSinRed(com.avoqado.pos.reservations.domain.ReservationAction.UPDATE)
                    } else {
                        com.avoqado.pos.core.data.network.ServerErrorText.humanize(e, "No se pudo cargar la $cosa. Reintenta.")
                    }
                }
        }
    }

    /**
     * Codex A5 #5: el formulario tal como estaba cuando la persona tocó «Sobre-agendar». Mientras no cambie nada, cada «Crear»
     * lleva ese permiso: el mismo cuerpo con la misma llave, y el SERVIDOR repite el folio en vez de «Revisa la agenda».
     */
    private var sobrecupoPara: CreateReservationDraft? = null

    /** hz:fa9494ad:D9: igual que [sobrecupoPara], para «Crear otra». */
    private var duplicadaPara: CreateReservationDraft? = null

    fun submit(allowOverCapacity: Boolean = false, allowDuplicate: Boolean = false) {
        if (_isSubmitting.value || !_editLoaded.value) return
        _overCapacityConfirmation.value = null
        _citaDuplicada.value = null
        // 🔴 Cada intento arranca LIMPIO. El gate del final (que protege el
        // fallo de promoción de waitlist de ESTE intento) veía el failure
        // ATORADO del intento anterior y bloqueaba todos los updates: del
        // segundo Crear en adelante no salía ni error ni éxito — la pantalla
        // parecía trabada aunque el POST sí corriera (y un éxito silencioso
        // habría creado la reserva sin cerrar la pantalla).
        _result.value = null
        // Slot en el pasado (p.ej. tocaron las 15:00 del calendario a las 18:52):
        // avisar SIN pegarle al server — el 422 de anticipación mínima igual lo
        // atraparíamos, pero este caso se explica solo y ahorra el round-trip.
        // WALK-IN exento: la persona está aquí AHORA — su hora es "ya" por
        // definición (y con gracia de 5 min para que los segundos que corren
        // entre abrir el form y picar Crear no conviertan "ahora" en "pasado").
        val d = _draft.value
        if (!_isEditing.value && _requiresSlotReselection.value) {
            _result.value = Result.failure(Exception("Selecciona nuevamente un horario disponible."))
            return
        }
        if (!_isEditing.value && usesStaffAwareAppointment(d) && !_eligibleStaffAvailable.value) {
            _result.value = Result.failure(Exception("Este servicio no tiene profesionistas configurados."))
            return
        }
        if (!_isEditing.value &&
            d.channel != ReservationChannel.WALK_IN &&
            java.time.LocalDateTime.of(d.date, d.time)
                .isBefore(VenueTimeZone.now(zone.id).toLocalDateTime().minusMinutes(5))
        ) {
            _result.value = Result.failure(Exception("Ese horario ya pasó — elige una fecha y hora futura."))
            return
        }
        if (allowOverCapacity) sobrecupoPara = d
        val conSobrecupo = allowOverCapacity || sobrecupoPara == d
        if (allowDuplicate) duplicadaPara = d
        val conDuplicada = allowDuplicate || duplicadaPara == d
        viewModelScope.launch {
            _isSubmitting.value = true
            // Con red lenta se puede tocar «Crear» antes de saber cuánto aparta el negocio: no se guarda con otra duración.
            if (!_isEditing.value && d.durationMinutes == null) {
                val error = withTimeoutOrNull(5_000) { leerAjustes() }?.exceptionOrNull()
                if (_draft.value.durationMinutes == null) {
                    val sinRed = error != null && com.avoqado.pos.core.data.network.ServerErrorText.isOffline(error)
                    val texto = ReservationRepository.mensajeSinRed(com.avoqado.pos.reservations.domain.ReservationAction.CREATE)
                    _result.value = Result.failure(
                        if (sinRed) ReservationRepository.OfflineRequiredException(texto)
                        else Exception("No pudimos ver cuánto tiempo apartar. Toca «Crear» otra vez."),
                    )
                    _isSubmitting.value = false
                    return@launch
                }
            }
            val requestDraft = d.copy(durationMinutes = d.durationMinutes ?: _draft.value.durationMinutes)
            val useBaseWindow = usesStaffAwareAppointment(requestDraft)
            val llave = llaveDelFormulario()
            val r = if (_isEditing.value && editingId != null) {
                repository.updateReservation(editingId!!, requestDraft.toUpdateRequest(leida ?: requestDraft), llave)
            } else {
                repository.createReservation(
                    requestDraft.toRequest(
                        zone = zone,
                        useBaseWindow = useBaseWindow,
                        allowOverCapacity = conSobrecupo,
                        allowDuplicate = conDuplicada,
                    ),
                    llave,
                )
            }
            // Al EDITAR, esa llave ya dio su resultado con otros datos: el siguiente intento lleva otra. Al CREAR no (Codex A4 #2):
            // ese resultado es una cita que sí se creó; si la persona regresa a los datos de entonces, la misma llave repite ese
            // folio en vez de hacer otro.
            if (_isEditing.value && r.exceptionOrNull() is ReservationRepository.LlaveYaUsadaException) {
                savedStateHandle.remove<String>(LLAVE_DEL_FORMULARIO)
            }
            if (r.exceptionOrNull() is ReservationRepository.UnknownOutcomeException) {
                if (_isEditing.value) {
                    // El formulario se vuelve a abrir solo, con la misma lectura de la primera vez: aquí no se adivina qué quedó.
                    _editLoaded.value = false
                    retryEditLoad()
                } else {
                    _altaEnDuda.value = true
                }
            }
            if (r.isFailure) preguntarMesas() // si la rechazó porque la acaban de apartar, que ya salga «Ocupada»
            val apiError = r.exceptionOrNull() as? ReservationApiException
            if (apiError?.code == "OVER_CAPACITY_CONFIRMATION_REQUIRED") {
                _isSubmitting.value = false
                _overCapacityConfirmation.value = buildString {
                    append(apiError.message)
                    apiError.preview?.let { append("\nOcupación: $it.") }
                }
                return@launch
            }
            val existente = apiError?.existing
            if (apiError?.code == "POSSIBLE_DUPLICATE_RESERVATION" && existente != null) {
                _isSubmitting.value = false
                _citaDuplicada.value = AvisoDeCitaDuplicada(existente.id, textoDeCitaDuplicada(existente))
                return@launch
            }
            if (apiError?.code == "APPOINTMENT_WINDOW_CHANGED") {
                // Lo que dura ESTA cita. No dice si cambió el servicio o los Ajustes: la lista no enseña un número hasta releer los dos.
                if (!_isEditing.value) _draft.update { it.copy(durationMinutes = apiError.duracionCorrecta) }
                _minutosDeLosAjustes.value = null
                _staffAware.value = true // el SERVIDOR sólo rechaza así con agenda por personal
                ajustesPuestos = ajustesPedidos // los que se pidieron antes del rechazo ya no cuentan
                _requiresSlotReselection.value = true
                loadSlots()
                val releer = viewModelScope.launch {
                    productsRepository.fetchProducts()
                    reconcileSelectedProduct()
                    leerAjustes()
                }
                withTimeoutOrNull(5_000) { releer.join() } // con la lista a medias no se elige otro servicio
                _result.value = Result.failure(
                    Exception("La duración del servicio cambió. Elige un horario disponible nuevamente."),
                )
                _isSubmitting.value = false
                return@launch
            }
            r.onSuccess { created ->
                val pid = promoteWaitlistId
                if (pid != null && created != null) {
                    // Promote failure used to be swallowed: the reservation
                    // exists but the entry stays "Esperando" — re-promoting it
                    // creates a DOUBLE booking. Surface it so staff resolve
                    // the stuck entry instead of re-promoting blindly.
                    waitlistRepository.promoteEntry(pid, created.id).onFailure {
                        _result.value = Result.failure(
                            Exception("${cosa.replaceFirstChar { it.uppercase() }} creada, pero la entrada de lista de espera no se marcó como promovida. NO la vuelvas a promover: revisa la lista de espera."),
                        )
                    }
                }
            }
            // El resultado antes que «ya terminó»: entre los dos, un «Ver» de un pedido en línea le ganaba al aviso (hz:dfe25992:D27).
            if (_result.value?.isFailure != true) {
                _result.value = r.map { it ?: error("Empty reservation") }
            }
            _isSubmitting.value = false
        }
    }

    /** La persona ya leyó cómo terminó: al cambiar de pestaña y regresar no vuelve a salir. */
    fun resultadoLeido() {
        _result.value = null
    }

    fun confirmOverCapacity() {
        if (_overCapacityConfirmation.value == null) return
        submit(allowOverCapacity = true)
    }

    fun dismissOverCapacityConfirmation() {
        _overCapacityConfirmation.value = null
    }

    /** hz:fa9494ad:D9: «Crear otra»: la persona ya vio la que existe y quiere otra igual (dos personas con la misma ficha). */
    fun crearOtra() {
        if (_citaDuplicada.value == null) return
        submit(allowDuplicate = true)
    }

    fun descartarCitaDuplicada() {
        _citaDuplicada.value = null
    }

    /**
     * hz:fa9494ad:D9: «Ver la cita» sólo abre la que ya existe. Si se llegó por «Promover», la entrada de la lista de espera se queda
     * como está (Codex r3 #1): puede ser de otra persona con el mismo teléfono, y quien atiende decide al verla.
     */
    fun verCitaExistente(abrir: (String) -> Unit) {
        val aviso = _citaDuplicada.value ?: return
        _citaDuplicada.value = null
        abrir(aviso.id)
    }

    private fun textoDeCitaDuplicada(c: com.avoqado.pos.reservations.data.CitaQueYaExiste): String {
        val cuando = runCatching { VenueTimeZone.at(java.time.Instant.parse(c.startsAt), zone.id) }.getOrNull()
        val fecha = cuando?.let { " el ${it.dayOfMonth} ${MESES[it.monthValue - 1]} a las %02d:%02d".format(it.hour, it.minute) }.orEmpty()
        val quien = c.nombre?.takeIf { it.isNotBlank() }?.let { " de $it" }.orEmpty()
        return "Ya hay una $cosa$quien$fecha (${c.confirmationCode})."
    }

    companion object {
        const val LLAVE_DEL_FORMULARIO = "d6LlaveDelFormulario"
        private val MESES = listOf("ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic")
    }
}
