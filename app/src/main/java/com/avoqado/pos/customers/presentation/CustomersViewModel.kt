package com.avoqado.pos.customers.presentation

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.guardarConCandado
import com.avoqado.pos.core.data.network.pedirAutorizacion
import com.avoqado.pos.customers.data.AltaPinOtraVez
import com.avoqado.pos.customers.data.AltaSinConfirmar
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.RechazoAlEditarCliente
import com.avoqado.pos.customers.data.model.CreateCustomerRequest
import com.avoqado.pos.customers.data.model.ContactoOculto
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.domain.AVISO_SERVIDOR_FALLO_CLIENTES
import com.avoqado.pos.customers.domain.AVISO_FALTA_PIN_EDITAR_CLIENTE
import com.avoqado.pos.customers.domain.AVISO_SIN_PERMISO_EDITAR_CLIENTE
import com.avoqado.pos.customers.domain.AVISO_SIN_RED_CLIENTES
import com.avoqado.pos.customers.domain.AVISO_SIN_RED_EDITAR_CLIENTE
import com.avoqado.pos.customers.domain.AccesoAEditarCliente
import com.avoqado.pos.customers.domain.ContactoEditado
import com.avoqado.pos.customers.domain.PERMISO_EDITAR_CLIENTES
import com.avoqado.pos.customers.domain.accesoAEditarCliente
import com.avoqado.pos.customers.domain.cambiosDeContacto
import com.avoqado.pos.customers.domain.erroresDeContacto
import com.avoqado.pos.customers.domain.avisoDeBusquedaEnGuardados
import com.avoqado.pos.customers.domain.avisoDeMasResultados
import com.avoqado.pos.customers.domain.filtrarClientesLocal
import com.avoqado.pos.customers.domain.marcarNombresRepetidos
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CustomersViewModel @Inject constructor(
    private val repository: CustomersRepository,
    private val roleManager: com.avoqado.pos.core.domain.RoleManager,
    /** Para pedir el PIN de un gerente AL TOCAR «Editar», como «Emitir reembolso», y al tocar «Crear» con candado. */
    private val managerOverrideCoordinator: ManagerOverrideCoordinator,
    /** Sólo para saber si el negocio prendió el PIN de gerente: apagado, el teclado no serviría. */
    private val tpvSettingsRepository: TpvSettingsRepository,
    /** hz:a3cf9914:D28: la generación de la sesión, el mismo contador con que sale cada petición (`SecureStorage.selloYAccess`). */
    private val secureStorage: SecureStorage? = null,
) : ViewModel() {

    /// Role gate for money-adjacent customer actions (create, sell/redeem
    /// prepaid credits). WAITER can VIEW customers but must not manage them.
    val canManageCustomers: Boolean get() = roleManager.canManageCustomers

    private val _customers = MutableStateFlow<List<Customer>>(emptyList())
    /** Lo que se pinta: la respuesta del servidor para [query] o —sin red— el filtro local sobre lo guardado. */
    val customers: StateFlow<List<Customer>> = _customers.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _query = MutableStateFlow("")
    /** El texto vigente. Sólo la respuesta de ESTE texto puede pintar la lista. */
    val query: StateFlow<String> = _query.asStateFlow()

    private val _offline = MutableStateFlow(false)
    /** true = la última búsqueda no llegó al servidor por falta de red: se busca entre lo guardado y se avisa. */
    val offline: StateFlow<Boolean> = _offline.asStateFlow()

    private val _avisoDeGuardados = MutableStateFlow<String?>(null)
    /**
     * El aviso ámbar cuando la lista sale de lo guardado en la tablet y no del servidor: sin red
     * ([AVISO_SIN_RED_CLIENTES]) o porque el servidor contestó con un error ([AVISO_SERVIDOR_FALLO_CLIENTES]).
     * null = la lista es la del servidor. Nunca en silencio: sin aviso, «No se encontraron» + «Crear cliente» mentía.
     */
    val avisoDeGuardados: StateFlow<String?> = _avisoDeGuardados.asStateFlow()

    private val _avisoDeMasResultados = MutableStateFlow<String?>(null)
    /**
     * «2 de 120: escribe más para afinar» cuando el servidor tiene más clientes con ese texto de los que se ven
     * (auditoría A #10; con el total EXACTO aunque el servidor tope en 5000, B3). null = nada que decir; sin red tampoco
     * (no se conoce el total).
     */
    val avisoDeMasResultados: StateFlow<String?> = _avisoDeMasResultados.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private var busqueda: Job? = null

    /**
     * Al abrir la lista: texto vacío y los recientes («Creados recientemente»), sin esperar. Antes se borra lo de la
     * apertura anterior: el ViewModel vive con la pantalla de navegación, así que sus resultados —quizá de OTRA
     * sucursal— se verían bajo «Creados recientemente» hasta que llegaran los recientes. Con la lista vacía y la carga en
     * vuelo se ve el cargador. Tampoco se arrastra el aviso ámbar de la vez anterior: la red pudo volver, y «Sin conexión»
     * se dice cuando ESTA búsqueda falle (revisión final, Minor #6).
     */
    fun abrirLista() {
        _customers.value = emptyList()
        _avisoDeMasResultados.value = null
        _avisoDeGuardados.value = null
        _offline.value = false
        onQueryChange("")
    }

    /**
     * Cada tecla del buscador. Pregunta al servidor [DEBOUNCE_BUSQUEDA_MS] después de la ÚLTIMA tecla (el texto vacío,
     * de inmediato). Filtrar aquí sólo lo que llegó es justo por qué «Dany no aparecía»: busca el servidor.
     */
    fun onQueryChange(texto: String) {
        _query.value = texto
        lanzarBusqueda(texto, esperar = texto.isNotBlank())
    }

    /**
     * hz:99e19f75:D12: cada tecla de «Buscar cliente» en las hojas de Reservas (clase, cita y lista de espera), que filtraban sólo los
     * 50 más nuevos. Es la misma búsqueda, con dos diferencias: sin texto no pregunta (la hoja enseña su lista de siempre) y va en
     * segundo plano, como las otras consultas de clientes de esas hojas: un 403 no abre el PIN de gerente en cada pausa al teclear ni
     * con la hoja ya cerrada; lo dice [avisoDeGuardados]. Cada hoja la llama sin texto al abrir: el aviso de la vez anterior no se arrastra.
     */
    fun buscarEnSelector(texto: String) {
        _query.value = texto
        if (texto.isBlank()) {
            busqueda?.cancel()
            _isLoading.value = false
            _offline.value = false
            _avisoDeGuardados.value = null
        } else {
            lanzarBusqueda(texto, esperar = true, background = true)
        }
    }

    /** «Actualizar»: vuelve a pedir el texto vigente, sin esperar. */
    fun fetchCustomers() = lanzarBusqueda(_query.value, esperar = false)

    private fun lanzarBusqueda(texto: String, esperar: Boolean, background: Boolean = false) {
        busqueda?.cancel()
        _isLoading.value = true
        // Revisión final #1: en WiFi malo el servidor tarda (hasta el plazo del cliente compartido, 30 s) y la lista del
        // texto ANTERIOR se quedaba a la vista. Al instante se ve lo guardado en la tablet que cumple el texto NUEVO (el
        // mismo filtro de sin red) y la barra de carga dice que viene la respuesta. Si no hay nadie, lista vacía + carga =
        // el cargador, nunca «No se encontraron» + «Crear cliente» (duplicado). Sin texto no: «todo lo guardado» no son
        // los recientes y al reabrir se ve el cargador (revisión A2, P2).
        if (texto.isNotBlank()) {
            _customers.value = filtrarClientesLocal(repository.clientesGuardados(), texto)
            _avisoDeMasResultados.value = null
        }
        busqueda = viewModelScope.launch {
            if (esperar) delay(DEBOUNCE_BUSQUEDA_MS)
            val result = repository.buscarClientes(search = texto.trim().ifEmpty { null }, background = background)
            // 🔴 Una respuesta VIEJA no pinta. Si el cajero siguió tecleando, esta corrutina ya se canceló, pero la
            // llamada HTTP no se interrumpe y regresa igual: se revisa aquí, antes de tocar la lista. «Dan» llegando
            // después de «Dany» le enseñaría al cajero a otra gente.
            currentCoroutineContext().ensureActive()
            if (texto != _query.value) return@launch
            result.fold(
                onSuccess = { pagina ->
                    _offline.value = false
                    _avisoDeGuardados.value = null
                    _customers.value = pagina.clientes
                    _avisoDeMasResultados.value =
                        avisoDeMasResultados(texto, pagina.clientes.size, pagina.total, pagina.busquedaTopada)
                },
                onFailure = { e ->
                    _avisoDeMasResultados.value = null
                    // Sin red es un ESTADO (regla todo-funciona-sin-red): se busca entre lo guardado y se dice. Un error
                    // del servidor (5xx, 401, sin sucursal) también cae a lo guardado —la caja no se queda sin lista— y
                    // también se dice, con su propio texto: a una respuesta del servidor no se le llama «sin conexión»
                    // (mismo criterio que `ServerErrorText.isOffline`, espejo de iOS).
                    // 🔴 Nunca como desenlace de un alta: ese lo pinta `CreateCustomerView` (mismo ViewModel) como «No se pudo
                    // crear el cliente», y un fallo de BÚSQUEDA abría ese diálogo falso al tocar «Crear».
                    val sinRed = ServerErrorText.isOffline(e)
                    if (!sinRed) Log.e("👤", "Error buscando clientes: ${e.message}")
                    _offline.value = sinRed
                    val guardados = repository.clientesGuardados()
                    _avisoDeGuardados.value = avisoDeBusquedaEnGuardados(texto, guardados, sinRed)
                    _customers.value = marcarNombresRepetidos(filtrarClientesLocal(guardados, texto), guardados)
                },
            )
            _isLoading.value = false
        }
    }

    /**
     * El desenlace de un alta, como ESTADO y con su número (Codex apps r5): la clienta creada o el motivo del rechazo.
     *
     * 🔴 Invariante: un alta que llega tarde nunca cambia a la destinataria, salvo que el formulario EXACTO que la pidió siga abierto.
     * - No hay callback atado a una composición. Cada pantalla guarda el número del alta que pidió SU formulario, con la misma
     *   persistencia que su bandera de «formulario abierto» (`remember` o `rememberSaveable`), y lo borra al abrir otro formulario.
     * - `CreateCustomerView` aplica el desenlace sólo si trae ese número (`desenlaceDelFormulario`), y lo hace en la composición
     *   VIGENTE: un formulario restaurado tras girar lo recibe; uno cerrado, perdido al girar o reemplazado, no.
     * - Lo que nadie aplica se ignora: la clienta queda creada y arriba de la lista, pero nunca se liga ni se escoge.
     *
     * @param sinAutorizar hz:a3cf9914:D28: con candado, cancelaron el teclado o el PIN renovado tampoco sirvió. No es error: el
     *   formulario sigue abierto con «Se necesita autorización» en gris y «Guardar» lo vuelve a pedir.
     * @param enDuda hz:95925cb6:D3: se mandó y no sabemos si quedó. [error] lo explica; el aviso no dice «No se pudo crear».
     */
    data class AltaTerminada(
        val numero: Long,
        val cliente: Customer? = null,
        val error: String? = null,
        val sinAutorizar: Boolean = false,
        val enDuda: Boolean = false,
    )
    private var altas = 0L
    private val _altaTerminada = MutableStateFlow<AltaTerminada?>(null)
    val altaTerminada: StateFlow<AltaTerminada?> = _altaTerminada.asStateFlow()

    /**
     * Pide el alta y devuelve su número; el desenlace llega en [altaTerminada].
     *
     * Hay UNA guarda por formulario, con candado (hz:a3cf9914:D28) o sin él (hz:95925cb6:D3): un segundo toque mientras el primero
     * espera el PIN, viaja o se renueva devuelve el MISMO número y no hace nada más.
     */
    fun createCustomer(
        firstName: String?,
        lastName: String?,
        phone: String?,
        email: String?,
    ): Long {
        val request = CreateCustomerRequest(
            firstName = firstName,
            lastName = lastName,
            phone = phone,
            email = email,
        )
        if (enCursoDe == apertura) enCurso?.let { return it }
        val conCandado = altaAbierta
        val numero = ++altas
        val miApertura = apertura
        enCurso = numero
        enCursoDe = miApertura
        _isSaving.value = true
        viewModelScope.launch {
            try {
                if (conCandado == null) terminar(numero, repository.createCustomer(request))
                else altaConCandado(numero, request, conCandado, miApertura)
            } finally {
                // El único lugar donde se apaga la guarda, también si cerrar el formulario cancela la espera.
                if (enCurso == numero) {
                    enCurso = null
                    _isSaving.value = false
                }
            }
        }
        return numero
    }

    private fun terminar(numero: Long, result: Result<Customer>) {
        result.fold(
            onSuccess = { customer ->
                // Arriba de la lista y sin repetir: `LazyColumn(key = id)` truena con dos llaves iguales.
                _customers.value = listOf(customer) + _customers.value.filterNot { it.id == customer.id }
                _altaTerminada.value = AltaTerminada(numero, cliente = customer)
            },
            onFailure = {
                _altaTerminada.value = AltaTerminada(numero, error = ServerErrorText.humanize(it.message), enDuda = it === AltaSinConfirmar)
            },
        )
    }

    // MARK: - Crear cliente con candado (hz:a3cf9914:D28)

    /**
     * La autorización del PIN tecleado al tocar «Crear» con candado (sin `customers:create` y con el PIN de gerente prendido).
     * Vive mientras su formulario está abierto; null = el formulario va sin candado, como siempre.
     */
    private var altaAbierta: AutorizacionDeApertura? = null

    /** Sube con cada formulario abierto con PIN y con cada cierre (también sin candado): «Guardar» sabe si SU formulario sigue abierto. */
    private var apertura = 0L

    /** La ÚNICA espera del PIN (al tocar «Crear» o al renovarlo en «Guardar»). Cerrar la cancela. */
    private var espera: Job? = null

    /** El número del «Guardar» en curso y la apertura que lo pidió. */
    private var enCurso: Long? = null
    private var enCursoDe = 0L

    /** Reloj monotónico del token de la apertura (las pruebas lo adelantan). */
    internal var reloj: () -> Long = System::nanoTime

    /** La generación de la sesión: el mismo contador con que sale cada petición (`SecureStorage.selloYAccess`). */
    private val generacion: () -> Long = { secureStorage?.generacion ?: 0L }

    /** «Crear» con candado: primero el PIN; con él se guarda la autorización y, como último paso, se abre el formulario. */
    fun abrirAltaConPin(abrirFormulario: () -> Unit) {
        // El dueño pudo apagar «PIN de gerente» con la lista abierta: el SERVIDOR rechazaría cualquier PIN. Sin teclado.
        if (!tpvSettingsRepository.managerPinOverrideEnabled.value) return
        if (espera?.isActive == true) return // dos toques: un teclado
        espera = viewModelScope.launch {
            val autorizacion = pedirAutorizacion(
                managerOverrideCoordinator, generacion, CustomersRepository.PERMISO_CREAR, ahoraNanos = { reloj() },
            ) ?: return@launch
            altaAbierta = autorizacion
            apertura++
            abrirFormulario()
        }
    }

    /**
     * El formulario se cerró (X, atrás, guardado, la hoja) o se abre uno sin candado: suelta su autorización y retira su teclado.
     * Primero la apertura: una espera que se reanuda ve que su formulario ya no está y no avisa «sin autorizar».
     */
    // hz:95925cb6:D10: girar el aparato no cierra «Clientes» ni su formulario. Viven aquí (no en rememberSaveable) porque en un
    // teléfono girar cambia de rama tablet/teléfono y Compose tira lo guardado por posición; el VM sigue siendo el mismo.
    private var clientesAbiertosEstado by mutableStateOf(false)
    /** La pantalla «Clientes» abierta desde «Más». Cerrarla también cierra su formulario (nunca queda uno viejo escondido). */
    var clientesAbiertos: Boolean
        get() = clientesAbiertosEstado
        set(v) { clientesAbiertosEstado = v; if (!v) cerrarFormulario() }
    var formularioAbierto by mutableStateOf(false)
    /** El alta que pidió el formulario abierto, y se borra al abrir otro (Codex apps r5). */
    var altaDelFormulario by mutableStateOf<Long?>(null)
    var clienteActualizado by mutableStateOf(false)
    val borrador = BorradorDeCliente()
    fun cerrarFormulario() { formularioAbierto = false; borrador.limpiar() }

    fun cerrarAlta() {
        altaAbierta = null
        apertura++
        cancelarEspera()
    }

    /** La lista se cerró con el teclado a la vista: lo retira sin tocar una apertura ya dada. */
    fun cancelarEspera() {
        espera?.cancel()
        espera = null
    }

    /** «Guardar» con candado ([guardarConCandado]); si el formulario ya se cerró, termina sin aviso. */
    private suspend fun altaConCandado(
        numero: Long,
        request: CreateCustomerRequest,
        inicial: AutorizacionDeApertura,
        miApertura: Long,
    ) {
        val pinOtraVez = Result.failure<Customer>(AltaPinOtraVez)
        val r = guardarConCandado(
            inicial, managerOverrideCoordinator, generacion, ahoraNanos = { reloj() }, scope = viewModelScope,
            ponerEspera = { espera = it },
            sigueAbierta = { apertura == miApertura },
            alGastar = { if (apertura == miApertura) altaAbierta = it },
            pinOtraVez = pinOtraVez,
        ) { repository.createCustomer(request, it) } ?: return
        if (r == pinOtraVez) sinAutorizar(numero, miApertura) else terminar(numero, r)
    }

    /** Sólo lo ve el formulario que lo pidió, si sigue abierto. */
    private fun sinAutorizar(numero: Long, miApertura: Long) {
        if (apertura == miApertura) _altaTerminada.value = AltaTerminada(numero, sinAutorizar = true)
    }

    // MARK: - Editar cliente (26-oct-2026)

    private val _clienteEnEdicion = MutableStateFlow<Customer?>(null)
    /** El cliente cuyo formulario «Editar cliente» está abierto; null = cerrado. */
    val clienteEnEdicion: StateFlow<Customer?> = _clienteEnEdicion.asStateFlow()

    private val _avisoSinPermiso = MutableStateFlow<String?>(null)
    /** Quien no puede editar y el PIN de gerente está apagado: por qué no y qué hacer. */
    val avisoSinPermiso: StateFlow<String?> = _avisoSinPermiso.asStateFlow()

    private val _errorDeEdicion = MutableStateFlow<String?>(null)
    /** Lo que impidió guardar (sin red o rechazo del servidor). Se pinta DENTRO del formulario, que sigue abierto. */
    val errorDeEdicion: StateFlow<String?> = _errorDeEdicion.asStateFlow()

    /**
     * Tocaron «Editar» (siempre visible, founder 26-oct). Quien tiene `customers:update` entra directo; quien no, teclea
     * el PIN de un gerente ANTES de llenar nada; con el PIN apagado se le explica, sin teclado que el servidor
     * rechazaría. Si el permiso cambió en el servidor sin que la app lo sepa, el 403 de guardar abre el teclado solo
     * (`ForbiddenInterceptor`).
     */
    fun onEditarTocado(cliente: Customer) {
        // Dos toques antes de que salga el teclado no piden dos PIN (Codex r2 #3).
        if (pidiendoPin || _clienteEnEdicion.value != null) return
        _errorDeEdicion.value = null
        when (accesoAEditarCliente(roleManager.canEditCustomers, tpvSettingsRepository.managerPinOverrideEnabled.value)) {
            AccesoAEditarCliente.DIRECTO -> abrirEdicion(cliente, conPin = false)
            AccesoAEditarCliente.CON_PIN -> {
                pidiendoPin = true
                viewModelScope.launch {
                    try {
                        if (managerOverrideCoordinator.preauthorize(PERMISO_EDITAR_CLIENTES)) abrirEdicion(cliente, conPin = true)
                        // Canceló: no se abre nada. El teclado ya le dijo por qué.
                    } finally {
                        pidiendoPin = false
                    }
                }
            }
            AccesoAEditarCliente.SIN_PERMISO -> _avisoSinPermiso.value = AVISO_SIN_PERMISO_EDITAR_CLIENTE
        }
    }

    /** Hay un teclado de PIN pedido por «Editar» que todavía no se contesta. */
    private var pidiendoPin = false

    /**
     * Cada apertura del formulario lleva su número: una respuesta que llega TARDE (el cajero cerró y abrió a otro
     * cliente) no cierra ni ensucia el formulario nuevo (Codex r2 #2).
     */
    private var edicionVigente = 0L

    /** Esta edición entró con PIN de gerente (decide si un 403 se reintenta para que el teclado vuelva a salir). */
    private var edicionConPin = false

    /**
     * Lo que se mandó a guardar en ESTA edición. Si «Más» (o cambiar de pestaña) quita la pantalla de Clientes a media
     * guardada, el formulario pierde lo que recordaba pero este ViewModel no: al reabrirlo nace con esto y no con el
     * dato viejo (D3, 27-oct). null = el formulario arranca con los datos del cliente.
     */
    var borradorDeEdicion: ContactoEditado? = null
        private set

    private fun abrirEdicion(cliente: Customer, conPin: Boolean) {
        edicionVigente++
        edicionConPin = conPin
        borradorDeEdicion = null
        _clienteEnEdicion.value = cliente
    }

    fun cerrarAvisoSinPermiso() {
        _avisoSinPermiso.value = null
    }

    fun cerrarEdicion() {
        edicionVigente++
        _clienteEnEdicion.value = null
        borradorDeEdicion = null
        _errorDeEdicion.value = null
        _isSaving.value = false
        // El PIN pedido para ESTE cliente no autoriza al siguiente (Codex r2 #1).
        managerOverrideCoordinator.descartarPreautorizado(PERMISO_EDITAR_CLIENTES)
    }

    /**
     * «Guardar». Sólo viaja lo que cambió; con un dato vaciado o sin cambios no se llama al servidor (el botón ya está
     * apagado, esto es la red de seguridad). Online-only: sin red el formulario sigue abierto con lo escrito.
     */
    /** La ficha que el servidor dijo eliminada al editarla: la pantalla la cierra si es la abierta (Codex r1 H3). */
    private val _clienteEliminado = MutableStateFlow<String?>(null)
    val clienteEliminado: StateFlow<String?> = _clienteEliminado.asStateFlow()

    fun guardarEdicion(editado: ContactoEditado, onGuardado: (Customer) -> Unit) {
        val original = _clienteEnEdicion.value ?: return
        if (_isSaving.value) return
        if (erroresDeContacto(original, editado).isNotEmpty()) return
        val cambios = cambiosDeContacto(original, editado) ?: return
        val estaEdicion = edicionVigente
        val conPin = edicionConPin
        borradorDeEdicion = editado
        viewModelScope.launch {
            _isSaving.value = true
            _errorDeEdicion.value = null
            val resultado = repository.updateCustomer(original, cambios)
            // hz:fee4d2f0:D1: la ficha ya no existe (se eliminó en el panel): sale de la lista; el formulario dice por qué.
            if ((resultado.exceptionOrNull() as? RechazoAlEditarCliente)?.yaNoExiste == true) {
                _customers.value = _customers.value.filterNot { it.id == original.id }
                _clienteEliminado.value = original.id
                // «50 de 51» ya no es cierto: se vuelve a pedir, como tras guardar (Codex r3 H8).
                _avisoDeMasResultados.value = null
                fetchCustomers()
            }
            resultado.onSuccess { actualizado ->
                // El cambio YA está en el servidor: la lista lo refleja aunque el formulario ya sea otro, y se vuelve a
                // pedir para que una búsqueda que salió ANTES de guardar no regrese el dato viejo (Codex r3 #3).
                _customers.value = _customers.value.map { if (it.id == actualizado.id) actualizado else it }
                fetchCustomers()
            }
            if (estaEdicion != edicionVigente) return@launch
            resultado.fold(
                onSuccess = { actualizado ->
                    _clienteEnEdicion.value = null
                    borradorDeEdicion = null
                    onGuardado(actualizado)
                },
                onFailure = { e ->
                    // Cualquier corte de conexión (también un EOF a media respuesta) es «Sin conexión», nunca texto
                    // técnico en rojo (Codex r2 #6). Una respuesta del servidor trae su propio texto.
                    _errorDeEdicion.value = if (e !is RechazoAlEditarCliente && (e is java.io.IOException || ServerErrorText.isOffline(e))) {
                        AVISO_SIN_RED_EDITAR_CLIENTE
                    } else if (conPin && e is RechazoAlEditarCliente && e.codigo == 403 && !e.contactoOculto) {
                        AVISO_FALTA_PIN_EDITAR_CLIENTE
                    } else {
                        e.message ?: "No se pudo guardar el cliente. Intenta de nuevo."
                    }
                },
            )
            _isSaving.value = false
        }
    }

    /** Para ofrecer «Enviar al correo del cliente» en un recibo: qué tiene guardado [id] que esta persona no ve. */
    suspend fun contactoOcultoDe(id: String, nombre: String?): ContactoOculto? = repository.contactoOcultoDe(id, nombre)

    companion object {
        /** Espera tras la última tecla antes de preguntar al servidor. */
        internal const val DEBOUNCE_BUSQUEDA_MS = 300L
    }
}
