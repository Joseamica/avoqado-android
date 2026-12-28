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
import com.avoqado.pos.reservations.data.InscripcionSinConfirmar
import com.avoqado.pos.reservations.data.YaSeConto
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.data.model.AddAttendeeRequest
import com.avoqado.pos.reservations.data.model.ClassSessionStatus
import com.avoqado.pos.reservations.data.model.ClassSession
import com.avoqado.pos.reservations.data.model.ClassSessionAttendee
import com.avoqado.pos.reservations.data.model.DevolucionesDeLaClase
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.UpdateClassSessionRequest
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.presentation.detail.DestinoDelDeposito
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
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
    private val reservationRepository: ReservationRepository,
    capabilityProvider: Provider<ReservationsCapability>,
    connectivity: ConnectivityMonitor,
) : ViewModel() {
    private val sessionId: String = savedStateHandle.get<String>("sessionId").orEmpty()
    val zone: ZoneId get() = ZoneId.of(secureStorage.venueTimezone ?: "America/Mexico_City")

    private val _session = MutableStateFlow<ClassSession?>(null)
    val session: StateFlow<ClassSession?> = _session.asStateFlow()

    /**
     * D3 (hz:3306cf47:D3): por qué no se pudo leer la clase, mientras no haya ninguna en pantalla ([session] `null`). La
     * pantalla lo dice con «Reintentar»; antes se quedaba en «Cargando clase...» para siempre. Con una clase ya en pantalla,
     * una recarga que falla no cambia nada (como antes).
     */
    data class Aviso(val fallo: FalloDeLectura, val texto: String)

    private val _aviso = MutableStateFlow<Aviso?>(null)
    val aviso: StateFlow<Aviso?> = _aviso.asStateFlow()

    private val _leida = MutableStateFlow<Instant?>(null)
    private val _sinActualizar = MutableStateFlow(false)

    /**
     * Una lectura de la clase a la vez ([refresh]) y una consulta de clientes a la vez ([cargarClientesSiFaltan]). Sólo se
     * tocan en el hilo principal. Van ANTES del `init` a propósito: un inicializador declarado después corre después del
     * `init` y las regresaría a `false` con la primera lectura en camino.
     */
    private var leyendo = false
    private var otraLectura = false
    private var clientesEnCamino = false
    private var clientesFaltanPorLaRed = false

    /**
     * hz:01434b10:D1: si «Editar» abrió con personal o con notas, o ya los mandó (aunque no contestara). Sólo entonces dejarlos vacíos es quitarlos: si
     * no había, otra caja pudo ponerlos con el formulario abierto y no se borran.
     */
    private var habiaPersonal = false
    private var habiaNotas = false

    private val _customers = MutableStateFlow<List<Customer>>(emptyList())
    val customers: StateFlow<List<Customer>> = _customers.asStateFlow()

    private val _staff = MutableStateFlow<List<StaffMember>>(emptyList())
    val staff: StateFlow<List<StaffMember>> = _staff.asStateFlow()

    private val _isSubmitting = MutableStateFlow(false)
    val isSubmitting: StateFlow<Boolean> = _isSubmitting.asStateFlow()

    /** Lo que corre es cancelar la clase entera: puede tardar 35 s y el botón lo dice (hz:0e9fdf20:D4). */
    private val _cancelando = MutableStateFlow(false)
    val cancelando: StateFlow<Boolean> = _cancelando.asStateFlow()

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

    /** hz:2d212ea6:D7: la lista en pantalla puede ser vieja (sin red, o la última lectura falló): se dice de qué hora es. `null` = al día. */
    val listaVieja: StateFlow<String?> = combine(isOnline, _sinActualizar, _leida) { online, sinActualizar, leida ->
        when {
            leida == null || (online && !sinActualizar) -> null
            else -> "${if (online) "No se pudo actualizar" else "Sin conexión"}. Esta lista es de las ${UndoNoShowTexts.hhmm(leida.toString(), secureStorage.venueTimezone)}."
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** El SERVIDOR ya dijo (por el 409 de «Sí llegó» o en una lectura) que esta clase se canceló; una clase cancelada no se reactiva, así que una lectura que salió antes y llega tarde no la deshace. */
    private var claseCancelada = false

    /** Al corregirse (o si ya no aplicaba), la lista se vuelve a pedir: la persona pasa de «No se presentó» a los asistentes. */
    val undo = UndoNoShowFlow(
        reservationRepository,
        viewModelScope,
        { secureStorage.venueTimezone },
        onStale = { refresh() },
        onUndone = { refresh() },
        onClassCancelled = {
            claseCancelada = true
            _session.update { it?.copy(status = ClassSessionStatus.CANCELLED) }
        },
        classCancelled = { claseCancelada },
    )

    /** Con permiso de editar reservaciones; nunca en la falta de un pase (se corrige desde su app). */
    fun canUndo(noShow: ClassSessionAttendee): Boolean =
        capability.canUpdate && noShow.aggregatorBooking == null && _session.value?.status != ClassSessionStatus.CANCELLED

    fun undoNoShow(noShow: ClassSessionAttendee) {
        val s = _session.value ?: return
        if (!canUndo(noShow)) return
        if (_isSubmitting.value || _alInscribir.value != null) return // un toque de más al inscribir a otra (hz:0e9fdf20:D22)
        val time = UndoNoShowTexts.hhmm(s.startsAt, secureStorage.venueTimezone) ?: "--:--"
        undo.start(noShow.id, UndoNoShowTexts.title(UndoNoShowTexts.shortName(noShow.customer, noShow.guestName), s.title, time))
    }

    init {
        refresh()
        pedirClientes()
        viewModelScope.launch { staffRepository.getActiveStaff().onSuccess { _staff.value = it } }
        // Recarga reactiva: la disparó un cambio, no un dedo.
        viewModelScope.launch { repository.changes.collect { refresh(background = true) } }
        // D3: con red y el aviso «Sin conexión» en pantalla, la clase se pide sola, una vez por cada vez que se juntan las dos
        // cosas: también si la red volvió ANTES de que fallara la lectura. En segundo plano: nadie la tocó, así que un 403 no
        // abre el PIN de gerente (quizá ya sobre otra pantalla); lo dice el aviso.
        viewModelScope.launch {
            combine(isOnline, _aviso) { online, aviso -> online && aviso?.fallo == FalloDeLectura.SIN_RED }
                .distinctUntilChanged()
                .collect { pedirla -> if (pedirla) refresh(background = true) }
        }
        // hz:2d212ea6:D7: con la clase ya en pantalla, al VOLVER la red se pide otra vez: si no, el aviso de lista vieja se quitaría sin ponerla al día.
        viewModelScope.launch { isOnline.drop(1).collect { if (it && _session.value != null) refresh(background = true) } }
    }

    /**
     * @param background la recarga corre SOLA (tras un cambio hecho en otro
     * lado). La carga inicial NO va marcada: el usuario abrió ESTA sesión y su
     * fracaso impide exactamente lo que pidió.
     */
    fun refresh(background: Boolean = false) {
        if (sessionId.isBlank()) return
        // D3 (founder, 6-dic: «una lectura a la vez»). «Reintentar», la recarga al volver la red y la de un cambio nunca van
        // juntas: si algo pide la clase mientras otra lectura va en camino, se pide UNA vez más al terminar, en segundo plano
        // (sin PIN). Así cada respuesta es la lectura más nueva del SERVIDOR (no hay una vieja que llegue tarde) y dos toques
        // en «Reintentar» no abren dos PIN de gerente.
        if (leyendo) {
            otraLectura = true
            return
        }
        leyendo = true
        viewModelScope.launch {
            var enFondo = background
            try {
                do {
                    otraLectura = false
                    repository.fetchOne(sessionId, background = enFondo).fold(onSuccess = ::mostrar, onFailure = ::avisar)
                    enFondo = true
                } while (otraLectura)
            } finally {
                leyendo = false
            }
        }
    }

    /**
     * «Reintentar» del aviso: en segundo plano, así que NUNCA abre el PIN de gerente. La persona puede cambiarse de pestaña
     * (la app guarda este ViewModel vivo) o salir antes de la respuesta, y un PIN encima de «Cobrar» o del Calendario no es lo
     * que pidió (Codex r5 #2, r6 #4, r9, r10). Si de verdad le falta un permiso, lo dice el aviso, y el PIN sale al volver a
     * abrir la clase, como antes de D3.
     */
    fun reintentar() = refresh(background = true)

    private fun mostrar(clase: ClassSession) {
        // D1: una clase cancelada no se reactiva (también si sólo lo dijo el 409 de «Sí llegó»).
        if (clase.status == ClassSessionStatus.CANCELLED) claseCancelada = true
        if (_session.value == null) {
            habiaPersonal = clase.assignedStaffId != null
            habiaNotas = !clase.internalNotes.isNullOrBlank()
        }
        _session.value = if (claseCancelada) clase.copy(status = ClassSessionStatus.CANCELLED) else clase
        _aviso.value = null
        _leida.value = Instant.now()
        _sinActualizar.value = false
        if (claseCancelada) undo.closePrompt()
    }

    private fun avisar(error: Throwable) {
        // Con una clase ya en pantalla, una lectura que falla la deja como estaba y dice de qué hora es ([listaVieja]).
        if (_session.value != null) {
            _sinActualizar.value = true
            return
        }
        // «Sin conexión» lo decide ESTA petición, no la bandera del aparato (memoria bandera-de-conexion-vieja-no-decide-el-texto).
        val fallo = FalloDeLectura.de(error)
        _aviso.value = Aviso(
            fallo,
            if (fallo == FalloDeLectura.SIN_RED) {
                SIN_RED
            } else {
                // `ClassSessionApi` ya trae el motivo en español («Sesión no encontrada»); un JSON roto, no.
                (error as? IllegalStateException)?.message ?: "Vuelve a intentarlo en un momento."
            },
        )
    }

    fun addCustomer(customer: Customer, partySize: Int, usarPaquete: Boolean = true) =
        inscribir(peticion(customer, partySize, usarPaquete), customer, yCobrar = false)

    fun addGuest(name: String, phone: String?, email: String?, partySize: Int) = inscribir(peticion(name, phone, email, partySize), clienta = null, yCobrar = false)

    /** «Inscribir y cobrar»: aparta el lugar, pone la clase en el carrito y va a «Cobrar». */
    fun addCustomerAndCharge(customer: Customer, partySize: Int, usarPaquete: Boolean = true) =
        inscribir(peticion(customer, partySize, usarPaquete), customer, yCobrar = true)

    fun addGuestAndCharge(name: String, phone: String?, email: String?, partySize: Int) = inscribir(peticion(name, phone, email, partySize), clienta = null, yCobrar = true)

    private fun peticion(customer: Customer, partySize: Int, usarPaquete: Boolean) = AddAttendeeRequest(
        customerId = customer.id,
        guestName = customer.fullName,
        guestPhone = customer.phone,
        guestEmail = customer.email,
        partySize = partySize,
        usePackage = usarPaquete.takeIf { it },
    )

    private fun peticion(name: String, phone: String?, email: String?, partySize: Int) = AddAttendeeRequest(
        guestName = name,
        guestPhone = phone?.takeIf { it.isNotBlank() },
        guestEmail = email?.takeIf { it.isNotBlank() },
        partySize = partySize,
    )

    /** hz:99e19f75:D3: lo que se dice después de inscribir. */
    sealed interface AlInscribir {
        val titulo: String
        val texto: String

        /** Se usó su paquete: un aviso que se va solo. */
        data class ConSuPaquete(override val titulo: String, override val texto: String) : AlInscribir

        /** Una ventana que alguien cierra. [otro] va debajo, sin fuerza. */
        data class Pregunta(override val titulo: String, override val texto: String, val principal: Boton, val otro: Boton? = null) : AlInscribir
    }

    /** [cobra]: lleva a «Cobrar», así que no sale a quien no tiene esa pestaña. */
    data class Boton(val texto: String, val cobra: Boolean = false, val accion: () -> Unit = {})

    private val _alInscribir = MutableStateFlow<AlInscribir?>(null)
    val alInscribir: StateFlow<AlInscribir?> = _alInscribir.asStateFlow()

    fun cerrarAlInscribir() {
        _alInscribir.value = null
    }

    fun tocar(boton: Boton) {
        cerrarAlInscribir()
        boton.accion()
    }

    private fun llevarACobrar(clase: ClassCheckoutSeed.Seed) {
        classCheckoutSeed.put(clase)
        _navigateToCheckout.tryEmit(Unit)
    }

    /**
     * Aparta los lugares (el SERVIDOR vuelve a contar el cupo con candado) y usa su paquete si tiene uno que sirva.
     * [pidioSuPaquete]: acaban de tocar «No, usar su paquete», así que si no hay cuál usar también se dice.
     * [clienta]: la ficha que se tocó, para que su venta salga a su nombre (hz:2c557f40:D1); null si es una invitada.
     * [repite]: la misma petición que no se supo si quedó; si quedó con el último lugar, aquí la clase ya sale llena.
     */
    private fun inscribir(
        request: AddAttendeeRequest, clienta: Customer?, yCobrar: Boolean, pidioSuPaquete: Boolean = false, repite: Boolean = false,
    ) {
        val s = _session.value
        if (s == null) {
            _message.value = Result.failure(Exception("Clase no disponible"))
            return
        }
        // Local fast-fail; the server still re-checks capacity under a row lock.
        if (!repite && s.enrolled + request.partySize > s.capacity) {
            _message.value = Result.failure(Exception("Sesión llena (${s.enrolled}/${s.capacity})"))
            return
        }
        if (_isSubmitting.value) return
        // D13 (Codex r2 #4): la sucursal de la inscripción se lee AL PEDIR; si la cajera cambia de sucursal mientras viaja, la
        // clase sigue siendo de la sucursal donde se inscribió.
        val sucursalAlInscribir = secureStorage.venueId
        viewModelScope.launch {
            _isSubmitting.value = true
            val quien = UndoNoShowTexts.shortNameFromFull(request.guestName)
            _message.value = null // el mismo texto dos veces seguidas (otra alumna, otro intento) también se enseña
            repository.addAttendee(sessionId, request).fold(
                onSuccess = { attendee ->
                    val clase = ClassCheckoutSeed.Seed(
                        productId = s.productId,
                        quantity = request.partySize,
                        reservationId = attendee.id,
                        // D13: para el aviso «Clase pendiente» y para que no entre en otra sucursal.
                        persona = request.guestName,
                        venueId = sucursalAlInscribir,
                        clienta = clienta,
                    )
                    val paquete = attendee.packageUse
                    when {
                        paquete?.used == true -> _alInscribir.value = AlInscribir.ConSuPaquete(
                            titulo = INSCRITA,
                            texto = if (yCobrar) "${paquete.message} No hay nada que cobrar." else paquete.message,
                        )
                        // Con «Inscribir y cobrar», quien no tiene paquete va directo a la caja; quien sí tiene y no alcanzó, se dice antes.
                        yCobrar && (paquete == null || (paquete.noTiene && !pidioSuPaquete)) -> llevarACobrar(clase)
                        paquete != null -> _alInscribir.value = AlInscribir.Pregunta(
                            titulo = "$quien ya tiene su lugar",
                            texto = paquete.message,
                            principal = Boton("Cobrar", cobra = true) { llevarACobrar(clase) },
                            otro = Boton("Ahora no"),
                        )
                        else -> _message.value = Result.success(INSCRITA)
                    }
                    refresh()
                },
                onFailure = { fallo ->
                    val sigueSinSaberse = repite && fallo is ClassSessionRepository.OfflineRequiredException
                    when (val error = if (sigueSinSaberse) InscripcionSinConfirmar(sinRed = true) else fallo) {
                        is InscripcionSinConfirmar -> {
                            _alInscribir.value = AlInscribir.Pregunta(
                                titulo = "No se pudo confirmar",
                                texto = error.message.orEmpty(),
                                principal = Boton("Intentar otra vez") { inscribir(request, clienta, yCobrar, pidioSuPaquete, repite = true) },
                                otro = Boton("Ahora no"),
                            )
                            refresh(background = true) // pudo quedar: que la lista lo diga
                        }
                        is YaSeConto -> _alInscribir.value = if (error.aMano) {
                            AlInscribir.Pregunta(
                                titulo = "¿Ya se descontó esta clase?",
                                texto = error.message,
                                principal = Boton("Sí, sólo apartar su lugar") { inscribir(request.copy(usePackage = null), clienta, yCobrar = false) },
                                otro = Boton("No, usar su paquete") { inscribir(request.copy(addAnother = true), clienta, yCobrar, pidioSuPaquete = true) },
                            )
                        } else {
                            AlInscribir.Pregunta(
                                titulo = "$quien ya estaba en esta clase",
                                texto = error.message,
                                principal = Boton(ENTENDIDO),
                                otro = Boton("Agregar otro lugar") { inscribir(request.copy(addAnother = true), clienta, yCobrar) },
                            )
                        }
                        else -> _message.value = Result.failure(error)
                    }
                },
            )
            _isSubmitting.value = false
        }
    }

    fun removeAttendee(reservationId: String, deposit: DestinoDelDeposito? = null) {
        submit("¡Asistente eliminado!") { repository.removeAttendee(sessionId, reservationId, deposit?.name) }
    }

    /** hz:0e9fdf20:D4: la lista de la clase no dice si alguien pagó en línea; su ficha sí. */
    suspend fun loQuePago(reservationId: String): Result<Reservation> = reservationRepository.releer(reservationId)

    /**
     * Lo que se mandó devolver al cancelarla. Pudieron pagar más con la ventana abierta: vale lo que contestó el SERVIDOR, no lo que ella decía. En
     * cero sólo si ella había anunciado algo.
     */
    var devuelto: DevolucionesDeLaClase? = null
        private set

    fun cancel() {
        submit("Sesión cancelada") {
            _cancelando.value = true
            val anunciado = (_session.value?.cancelRefunds?.count ?: 0) > 0
            repository.cancel(sessionId)
                .onSuccess { clase -> devuelto = clase.depositRefunds?.takeIf { it.count > 0 || anunciado } }
                .also { _cancelando.value = false }
        }
    }

    fun update(capacity: Int, assignedStaffId: String?, internalNotes: String?) {
        val notas = internalNotes?.takeIf { it.isNotBlank() }
        submit("¡Clase actualizada!") {
            habiaPersonal = habiaPersonal || assignedStaffId != null
            habiaNotas = habiaNotas || notas != null
            repository.update(
                sessionId,
                UpdateClassSessionRequest(
                    capacity = capacity,
                    assignedStaffId = if (habiaPersonal) JsonPrimitive(assignedStaffId) else null,
                    internalNotes = if (habiaNotas) JsonPrimitive(notas) else null,
                ),
            )
        }
    }

    /**
     * D3: al abrir «Agregar asistente», los clientes si no llegaron al abrir la clase (sin red). Si no, «Cliente existente»
     * se quedaba vacío tras recuperar la clase. Lo pide el toque de RECEPCIÓN, así que va en primer plano.
     */
    /**
     * Al abrir «Agregar asistente»: los clientes se vuelven a pedir SÓLO si la última consulta falló por la RED (D3: la clase
     * pudo volver sola y la lista no), en segundo plano: un 403 no abre el PIN de gerente, ni con la hoja ya cerrada (Codex r8
     * #1). Nada se pide solo y un 403 no se repite (Codex r3 #4, r5 #1, r6 #1, r7 #1 y #2). Nunca dos a la vez. La consulta
     * al abrir la clase sigue como antes (en primer plano).
     */
    fun cargarClientesSiFaltan() {
        if (clientesEnCamino || !clientesFaltanPorLaRed) return
        pedirClientes(background = true)
    }

    private fun pedirClientes(background: Boolean = false) {
        clientesEnCamino = true
        viewModelScope.launch {
            try {
                customersRepository.fetchCustomers(background = background)
                    .onSuccess {
                        _customers.value = it
                        clientesFaltanPorLaRed = false
                    }
                    .onFailure { clientesFaltanPorLaRed = FalloDeLectura.de(it) == FalloDeLectura.SIN_RED }
            } finally {
                clientesEnCamino = false
            }
        }
    }

    companion object {
        const val SIN_RED = "La clase se verá sola al volver la red."
        private const val INSCRITA = "¡Asistente agregado!"
        private const val ENTENDIDO = "Entendido"
    }

    private fun <T> submit(success: String, block: suspend () -> Result<T>) {
        if (_isSubmitting.value) return
        viewModelScope.launch {
            _isSubmitting.value = true
            _message.value = null // dos seguidas dicen lo mismo: sin esto, la segunda no se enseña
            val result = block().map { success }
            _message.value = result
            if (result.isSuccess) refresh()
            _isSubmitting.value = false
        }
    }
}
