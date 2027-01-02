package com.avoqado.pos.sync.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.network.RespuestaProhibida
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.payment.data.CortesiaPersistida
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.kiosk.data.KioskTap
import com.avoqado.pos.reservations.data.PendingReservationActionEntity
import com.avoqado.pos.reservations.data.ReservationApiException
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.reservations.domain.UndoNoShowTexts
import com.avoqado.pos.reservations.presentation.undo.UndoNoShowFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Cuarentena de sincronización: lista las operaciones offline que el server
 * RECHAZÓ al reconectar (cobros/rondas que el reducer refutó) para que el
 * gerente las vea y resuelva. Esta pantalla es la pieza que evita el "rechazo
 * silencioso" — antes el contador se calculaba pero no lo mostraba nadie.
 */
@HiltViewModel
class QuarantineViewModel @Inject constructor(
    private val syncOutbox: SyncOutbox,
    private val secureStorage: SecureStorage,
    private val paymentSyncService: PaymentSyncService,
    private val reservationRepository: ReservationRepository,
    private val roleManager: RoleManager,
    private val cashPaymentRepository: com.avoqado.pos.payment.data.CashPaymentRepository,
    /** «Pagar después» sin red (27-oct). Default para las pruebas que construyen este ViewModel a mano. */
    private val payLaterQueue: com.avoqado.pos.payment.data.PayLaterQueue? = null,
    /** Paquetes cobrados sin entregar (D4, 5-nov). Default para las pruebas que construyen este ViewModel a mano. */
    private val pendingGrantQueue: com.avoqado.pos.customers.data.PendingGrantQueue? = null,
    /** D63: las notas de «Dejar para soporte». Default para las pruebas que construyen este ViewModel a mano. */
    private val cobrosParaSoporte: com.avoqado.pos.payment.data.CobrosParaSoporte? = null,
    /** D68 #5: el catálogo de tipos de pago guardado en el aparato. Default para las pruebas que construyen este ViewModel a mano. */
    private val tenderTypeRepository: com.avoqado.pos.payment.data.TenderTypeRepository? = null,
    /** hz:c17d3715:D1: de qué mesa es cada operación rechazada. Default para las pruebas que construyen este ViewModel a mano. */
    private val mesas: com.avoqado.pos.tables.data.TableServiceRepository? = null,
    /** hz:45c542ef:D4: las checadas hechas sin internet que el SERVIDOR no aceptó. Default para las pruebas que construyen este ViewModel a mano. */
    private val colaDeChecadas: com.avoqado.pos.timeclock.data.ColaDeChecadas? = null,
) : ViewModel() {

    /** hz:c17d3715:D1: operación rechazada → «Mesa 5» o «Juan»; la que no se sabe no viene. */
    private val _mesaDeCadaOperacion = MutableStateFlow<Map<String, String>>(emptyMap())
    val mesaDeCadaOperacion: StateFlow<Map<String, String>> = _mesaDeCadaOperacion.asStateFlow()

    /** «Mesa 5 · 22 dic, 17:41»: la mesa de su cuenta y cuándo se hizo. No dice si la cuenta sigue abierta. */
    fun dondeYCuando(item: SyncOutbox.QuarantinedIntent, hora: String, mesas: Map<String, String> = mesaDeCadaOperacion.value): String =
        listOfNotNull(mesas[item.id], hora).joinToString(" · ")

    /** D68 #5: para que «Cobros interrumpidos» diga «Cobro con Transferencia» y no «Cobro con otro tipo de pago». */
    val tiposDePago: StateFlow<List<com.avoqado.pos.payment.domain.TenderTypeOption>> =
        tenderTypeRepository?.tenderTypes ?: MutableStateFlow(emptyList<com.avoqado.pos.payment.domain.TenderTypeOption>()).asStateFlow()

    /** Checadas de esta sucursal que el SERVIDOR no aceptó: «Reintentar» o «Descartar». Nunca se van solas: son horas de alguien. */
    val checadasPorRevisar: StateFlow<List<com.avoqado.pos.timeclock.data.ChecadaPendienteEntity>> =
        (colaDeChecadas?.porRevisar ?: kotlinx.coroutines.flow.flowOf(emptyList()))
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    private val _reintentandoChecada = MutableStateFlow<String?>(null)
    val reintentandoChecada: StateFlow<String?> = _reintentandoChecada.asStateFlow()

    private fun estaEnLaLista(llave: String) = checadasPorRevisar.value.any { it.llave == llave }

    fun reintentarChecada(llave: String) {
        val cola = colaDeChecadas ?: return
        if (!canResolve || !estaEnLaLista(llave) || _reintentandoChecada.value != null) return
        _reintentandoChecada.value = llave
        viewModelScope.launch {
            try {
                when (val r = cola.reintentar(llave)) {
                    is com.avoqado.pos.timeclock.data.RespuestaDeChecada.Subio -> _successMessage.value =
                        if (r.cerradoA != null) "Ese turno ya estaba cerrado: la salida quedó anotada en Asistencia" else "Checada registrada"
                    is com.avoqado.pos.timeclock.data.RespuestaDeChecada.Rechazada ->
                        _errorMessage.value = com.avoqado.pos.timeclock.data.motivoDeChecada(r.codigo, r.mensaje)
                    else -> _errorMessage.value = "Todavía no se confirma: la checada sigue guardada en este aparato y sube sola."
                }
            } finally {
                _reintentandoChecada.value = null
            }
        }
    }

    /** Ya confirmado en la pantalla. */
    fun descartarChecada(llave: String) {
        val cola = colaDeChecadas ?: return
        if (!canResolve || !estaEnLaLista(llave)) return
        viewModelScope.launch {
            cola.quitar(llave)
            _successMessage.value = "Checada descartada"
        }
    }

    /** D63: las notas de «Dejar para soporte» del aparato, por folio del cobro. */
    val notasParaSoporte: StateFlow<Map<String, com.avoqado.pos.payment.data.CobrosParaSoporte.Nota>> =
        cobrosParaSoporte?.notas ?: MutableStateFlow(emptyMap())

    /** D63: la nota de este cobro, si un gerente ya lo dejó para soporte. */
    fun notaParaSoporte(id: String, notas: Map<String, com.avoqado.pos.payment.data.CobrosParaSoporte.Nota> = notasParaSoporte.value) =
        notas[id]

    /** D63: ¿le enseño «Dejar para soporte» a este cobro fallido? Sólo gerente, de esta sucursal y si la regla lo deja. */
    fun puedeDejarParaSoporte(payment: PendingPaymentEntity): Boolean = canResolve && cobrosParaSoporte != null &&
        secureStorage.venueId?.let { com.avoqado.pos.payment.data.CobrosParaSoporte.aplica(payment, it) } == true

    /** D63: lo mismo para un renglón de «Cobros por revisar» (Q15). El servicio vuelve a revisar la fila real antes de escribir. */
    fun puedeDejarParaSoporte(row: com.avoqado.pos.core.data.local.database.RevisionDelCobroRecord): Boolean = canResolve &&
        cobrosParaSoporte != null && row.origen == "PAYMENT" && row.venueId == secureStorage.venueId && row.q15ReviewedAt == null &&
        row.estado in setOf("FAILED", "EN_VUELO", "PENDING")

    private val _dejandoParaSoporte = MutableStateFlow<String?>(null)
    val dejandoParaSoporte: StateFlow<String?> = _dejandoParaSoporte.asStateFlow()

    /**
     * D63: «Dejar para soporte». Guarda quién, cuándo, qué cobro y lo que dijo el gerente; desde ahí ese cobro ya no frena «Cerrar
     * sesión». 🔴 No lo borra ni lo sube: sigue guardado y a la vista con su nota.
     */
    fun dejarParaSoporte(id: String, declaracion: com.avoqado.pos.payment.data.CobrosParaSoporte.Declaracion) {
        if (!canResolve || _dejandoParaSoporte.value != null) return
        _dejandoParaSoporte.value = id
        viewModelScope.launch {
            try {
                when (paymentSyncService.dejarParaSoporte(id, declaracion)) {
                    com.avoqado.pos.payment.data.CobrosParaSoporte.Resultado.GUARDADA ->
                        _successMessage.value = "Cobro dejado para soporte"
                    com.avoqado.pos.payment.data.CobrosParaSoporte.Resultado.YA_ESTABA ->
                        _errorMessage.value = "Este cobro ya estaba dejado para soporte. Su nota no cambia."
                    com.avoqado.pos.payment.data.CobrosParaSoporte.Resultado.NO_APLICA ->
                        _errorMessage.value = "Este cobro cambió mientras lo revisabas. Revisa la lista otra vez. No vuelvas a cobrar."
                    com.avoqado.pos.payment.data.CobrosParaSoporte.Resultado.SIN_PERMISO ->
                        _errorMessage.value = "Sólo un gerente puede dejarlo para soporte."
                    com.avoqado.pos.payment.data.CobrosParaSoporte.Resultado.NO_SE_PUDO ->
                        _errorMessage.value = "No se pudo guardar la nota. Libera espacio en el aparato e intenta de nuevo. El cobro sigue guardado."
                }
                load()
            } finally {
                _dejandoParaSoporte.value = null
            }
        }
    }

    /**
     * Paquetes que una persona tiene que ver: los que el servidor rechazó («Reintentar» o «Descartar») y aquéllos de cuyo cobro no se
     * sabe («Sí se cobró» o «No se cobró»). El dinero pudo haber entrado: nunca se van solos.
     */
    val paquetesPorRevisar: StateFlow<List<com.avoqado.pos.customers.data.PendingGrant>> =
        (pendingGrantQueue?.porRevisarEnLaSucursal ?: kotlinx.coroutines.flow.flowOf(emptyList()))
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    /** El paquete que se está mandando ahora (el botón espera el desenlace real). */
    private val _entregandoPaquete = MutableStateFlow<String?>(null)
    val entregandoPaquete: StateFlow<String?> = _entregandoPaquete.asStateFlow()

    private fun entregarPaquete(id: String, envio: suspend (com.avoqado.pos.customers.data.PendingGrantQueue, String) -> com.avoqado.pos.customers.data.DesenlaceDeEntrega?) {
        val cola = pendingGrantQueue ?: return
        if (!canResolve || _entregandoPaquete.value != null) return
        _entregandoPaquete.value = id
        viewModelScope.launch {
            try {
                when (envio(cola, id)) {
                    com.avoqado.pos.customers.data.DesenlaceDeEntrega.ENTREGADA -> _successMessage.value = "Paquete entregado"
                    com.avoqado.pos.customers.data.DesenlaceDeEntrega.RECHAZADA -> _errorMessage.value = cola.motivoDe(id) ?: "El servidor rechazó la entrega"
                    null -> Unit
                    else -> _errorMessage.value = "Sin conexión: el paquete sigue guardado en el aparato y se entrega solo."
                }
            } finally {
                _entregandoPaquete.value = null
            }
        }
    }

    /** De otra sucursal: se enseña para que nadie lo pierda de vista, pero sólo se resuelve con su sucursal activa. */
    fun esDeOtraSucursal(paquete: com.avoqado.pos.customers.data.PendingGrant): Boolean = paquete.venueId != secureStorage.venueId

    fun reintentarPaquete(id: String) = entregarPaquete(id) { cola, fila -> cola.reintentar(fila) }

    /** «Sí se cobró»: ya confirmado en la pantalla. */
    fun paqueteSiSeCobro(id: String) = entregarPaquete(id) { cola, fila -> cola.siSeCobro(fila) }

    /** «Descartar» o «No se cobró»: ya confirmado en la pantalla. */
    fun descartarPaquete(id: String) {
        val cola = pendingGrantQueue ?: return
        if (!canResolve) return
        if (cola.descartar(id)) _successMessage.value = "Paquete descartado"
    }

    /**
     * Cuentas de «Pagar después» de esta sucursal que una persona tiene que ver: RECHAZADA (el servidor no la creó: «Reintentar»
     * o «Descartar») y REVISAR (existe por otro importe, o no se pudo leer: «Descartar» sólo la quita del aparato).
     */
    val cuentasPagarDespues: StateFlow<List<com.avoqado.pos.payment.data.PayLaterRow>> =
        // Sigue a la sucursal de la sesión (Codex A-8); Reintentar y Descartar la revalidan en la fila.
        (payLaterQueue?.porRevisarEnLaSucursal ?: kotlinx.coroutines.flow.flowOf(emptyList()))
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    /** La cuenta que se está reintentando ahora (el botón espera el desenlace real, hasta 15 s). */
    private val _reintentandoCuenta = MutableStateFlow<String?>(null)
    val reintentandoCuenta: StateFlow<String?> = _reintentandoCuenta.asStateFlow()

    fun reintentarCuenta(id: String) {
        val cola = payLaterQueue ?: return
        if (!canResolve || _reintentandoCuenta.value != null) return
        _reintentandoCuenta.value = id
        val cliente = cola.filas.value.firstOrNull { it.id == id }?.customerName
        viewModelScope.launch {
            try {
                when (val d = cola.reintentar(id)) {
                    is com.avoqado.pos.payment.data.DesenlacePagarDespues.Creada -> {
                        val fila = cola.filas.value.firstOrNull { it.id == id }
                        // D9 (Codex código r2): la cuenta existe; si sólo falta retirar su copia (RETIRO_PENDIENTE), quedó
                        // registrada, como en iOS. Antes salía el motivo del rechazo viejo.
                        if (fila == null || fila.estado == com.avoqado.pos.payment.data.PayLaterRow.Estado.RETIRO_PENDIENTE) {
                            _successMessage.value = "Cuenta registrada"
                        } else {
                            _errorMessage.value = d.motivoRevision ?: com.avoqado.pos.payment.data.detalleDePagarDespues(fila)
                        }
                    }
                    // D1: un rechazo que ya no deja su fila es la venta que volvió a «Carritos guardados» (igual que iOS).
                    is com.avoqado.pos.payment.data.DesenlacePagarDespues.Rechazada -> _errorMessage.value =
                        if (cliente != null && cola.filas.value.none { it.id == id }) {
                            com.avoqado.pos.pos.presentation.cart.pagarDespuesACarritosGuardados(cliente)
                        } else {
                            d.mensaje
                        }
                    null -> Unit
                    // Sin red o sin respuesta útil: vuelve a la fila de «por subir» y se sube sola.
                    else -> _errorMessage.value = "Sin conexión: la cuenta sigue guardada en el aparato y se sube sola."
                }
            } finally {
                _reintentandoCuenta.value = null
            }
        }
    }

    /** Una venta que no se dejó para después ni se pudo guardar: a «Carritos guardados», sin mandar nada al servidor. */
    fun pasarACarritosGuardados(id: String) {
        val cola = payLaterQueue ?: return
        if (!canResolve) return
        viewModelScope.launch {
            when (cola.pasarACarritosGuardados(id)) {
                true -> _successMessage.value = "Venta pasada a carritos guardados"
                false -> _errorMessage.value = com.avoqado.pos.pos.presentation.cart.PAGAR_DESPUES_NO_SE_GUARDO
                null -> Unit // ya se está trasladando sola
            }
        }
    }

    /** Ya confirmado en la pantalla. Una REVISAR existe en el servidor: descartarla sólo la quita de este aparato. */
    fun descartarCuenta(id: String) {
        val cola = payLaterQueue ?: return
        if (!canResolve) return
        viewModelScope.launch {
            if (cola.descartar(id)) _successMessage.value = "Cuenta descartada"
        }
    }

    /**
     * Cobros en efectivo que la app guardó ANTES de mandarlos y cuyo intento quedó interrumpido (la
     * app se cerró o murió a media petición). No se sabe si la venta se completó: una persona decide.
     */
    val cobrosInterrumpidos: StateFlow<List<PendingPaymentEntity>> =
        cashPaymentRepository.observarSinConfirmar()
            .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, emptyList())

    /**
     * «Sí, se cobró»: se manda con la MISMA llave del intento. Si el servidor ya lo tenía, lo reconoce
     * y no crea otra venta; si no, lo registra.
     */
    fun confirmarCobroInterrumpido(id: String) {
        if (!canResolve) return
        viewModelScope.launch {
            if(cashPaymentRepository.confirmarQueSeCobro(id)) {
                paymentSyncService.syncNow();_successMessage.value="Cobro enviado a sincronizar"
            } else {_errorMessage.value="El pago se conserva hasta comprobar su resultado. No vuelvas a cobrar."}
        }
    }

    /** «No se cobró»: el cliente no pagó, así que no hay venta que registrar. */
    fun descartarCobroInterrumpido(id: String) {
        if (!canResolve) return
        viewModelScope.launch {
            cashPaymentRepository.descartarPorqueNoSeCobro(id)
            _errorMessage.value="El pago se conserva hasta comprobar su resultado. No vuelvas a cobrar."
        }
    }

    private val _items = MutableStateFlow<List<SyncOutbox.QuarantinedIntent>>(emptyList())
    val items: StateFlow<List<SyncOutbox.QuarantinedIntent>> = _items.asStateFlow()

    private val _deOtrasSucursales = MutableStateFlow<List<CobroDeOtraSucursal>>(emptyList())
    val deOtrasSucursales: StateFlow<List<CobroDeOtraSucursal>> = _deOtrasSucursales.asStateFlow()

    private val _failedPayments = MutableStateFlow<List<PendingPaymentEntity>>(emptyList())
    val failedPayments: StateFlow<List<PendingPaymentEntity>> = _failedPayments.asStateFlow()

    /**
     * Acciones de reserva que agotaron sus reintentos.
     *
     * Antes se borraban en silencio: la mesa se quedaba sin confirmar, o un
     * cliente sin cancelar, y no había dónde enterarse. Van aquí por la misma
     * razón que los cobros rechazados — alguien tiene que resolverlas a mano.
     */
    private val _failedReservationActions = MutableStateFlow<List<PendingReservationActionEntity>>(emptyList())
    val failedReservationActions: StateFlow<List<PendingReservationActionEntity>> = _failedReservationActions.asStateFlow()

    private val _successMessage = MutableStateFlow<String?>(null)
    val successMessage: StateFlow<String?> = _successMessage.asStateFlow()

    /** Un rechazo NO se pinta con palomita verde. Va por su propio canal. */
    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    fun consumeError() {
        _errorMessage.value = null
    }

    /**
     * Cobro que está reintentando AHORA. El reintento espera el desenlace real
     * (hasta 12 s), así que sin esto el gerente toca "Reintentar" y la pantalla
     * no hace absolutamente nada durante 12 segundos — en una pantalla de
     * DINERO eso invita a picarle otra vez. Espejo de `retryingPaymentId` de
     * iOS (QuarantineView.swift), que sí lo tenía desde el primer día.
     */
    private val _retryingPaymentId = MutableStateFlow<String?>(null)
    val retryingPaymentId: StateFlow<String?> = _retryingPaymentId.asStateFlow()
    private val _revisionCancelada = MutableStateFlow<PaymentSyncService.PropuestaRevisionCancelada?>(null)
    val revisionCancelada = _revisionCancelada.asStateFlow()

    val rejectedCount: StateFlow<Int> = syncOutbox.rejectedCount

    /**
     * Resolver/descartar conciliaciones altera caja: gerente o superior.
     *
     * 🔴 Tiene gate PROPIO, no el del reembolso. Las 4 acciones de aquí borran
     * de la base LOCAL y no tienen endpoint detrás, así que **este gate del
     * cliente es el único que existe**: no hay 403 del server que corrija un
     * error. Colgarlo de `canIssueRefund` funcionó mientras ése era una lista de
     * roles; al espejarlo de `payments:refund` (arreglo correcto para el
     * reembolso, medido en la D3) el CAJERO se llevó de regalo el poder de
     * borrar para siempre del aparato el registro de un cobro que no cuadró.
     * Ver `RoleManager.canResolveQuarantine`.
     */
    val canResolve: Boolean
        get() = roleManager.canResolveQuarantine

    /**
     * hz:d4a69b04:D3: [leer] corre al abrir la hoja y cada vez que cambia lo rechazado o lo que está por revisar. El SERVIDOR contesta después
     * del toque: un «Sí, se cobró» rechazado (o un reintento que tardó de más) no estaba en ninguna lista, y la hoja decía «No hay
     * operaciones pendientes de revisión» hasta cerrarla. Durante un «Reintentar» no se lee: ese cobro sale un momento de los rechazados y
     * se iría su tarjeta; al terminar, el reintento ya lee.
     */
    suspend fun alCambiarLoPorRevisar(leer: () -> Unit) =
        combine(paymentSyncService.failedCount, syncOutbox.rejectedCount, syncOutbox.q15ReviewCount) { cobros, mesas, porRevisar ->
            Triple(cobros, mesas, porRevisar)
        }.distinctUntilChanged().collect { if (_retryingPaymentId.value == null) leer() }

    fun load() {
        val venueId = secureStorage.venueId ?: return
        val actor = secureStorage.userId
        val role = secureStorage.userRole
        val epoch = syncOutbox.contextoDeSesionQ15()
        viewModelScope.launch {
            val items = syncOutbox.rejectedIntents(venueId)
            val mesasDeItems = mesas?.nombresDeOperaciones(venueId, items.associate { it.id to it.payloadJson }).orEmpty()
            // D63 (Codex r1 #1, r3 #2): también lo que el freno cuenta y nadie veía (filas viejas sin sucursal, cola sin captura).
            val failed = (paymentSyncService.failedPayments().filter { it.venueId == venueId || it.venueId.isBlank() } +
                paymentSyncService.retenidasSinOtraVista()).distinctBy { it.id }
            val reservations = reservationRepository.quarantinedActions()
            // D52: lo pendiente de OTRAS sucursales de este aparato, con su nombre; se resuelve sólo con su sucursal abierta.
            val nombres = secureStorage.venuesList.associate { it.id to it.name }
            val deOtras = paymentSyncService.pendientesDeOtrasSucursales(venueId).map { CobroDeOtraSucursal(it, nombres[it.venueId]) }
            if (secureStorage.venueId != venueId || secureStorage.userId != actor ||
                secureStorage.userRole != role || syncOutbox.contextoDeSesionQ15() != epoch) return@launch
            _mesaDeCadaOperacion.value = mesasDeItems
            _items.value = items
            _failedPayments.value = failed
            _failedReservationActions.value = reservations
            _deOtrasSucursales.value = deOtras
            // D6 · B (Codex A2 #7): el alta vieja de una clienta registrada sólo guardó su `customerId`; su nombre se lee de su
            // ficha, en paralelo y con su propio tope. Codex A3 #11: DESPUÉS de enseñar la lista, para que una ficha lenta no
            // esconda los cobros y las mesas por revisar.
            val sinNombre = reservations.mapNotNull { altaDe(it) }
                .filter { it.guestName.isNullOrBlank() && it.guestPhone.isNullOrBlank() }
                .mapNotNull { it.customerId }.distinct().filter { !_nombresDeClientes.value.containsKey(it) }
            kotlinx.coroutines.coroutineScope {
                sinNombre.map { id -> async { id to reservationRepository.nombreDelCliente(id) } }.awaitAll()
            }.forEach { (id, nombre) -> if (nombre != null) _nombresDeClientes.update { it + (id to nombre) } }
        }
    }

    /** La cuenta que habría nacido de una separación rechazada; null = no es una separación. */
    private fun cuentaSeparada(item: SyncOutbox.QuarantinedIntent): String? = item.takeIf { it.type == "SPLIT_ORDER" }?.let {
        (kotlinx.serialization.json.Json.parseToJsonElement(it.payloadJson) as? kotlinx.serialization.json.JsonObject)
            ?.get("newLocalOrderId") as? kotlinx.serialization.json.JsonPrimitive
    }?.content

    /** El gerente resolvió el rechazo a mano (recobró, re-comandó) y lo descarta. */
    fun dismiss(id: String) {
        if (!canResolve) return
        val venueId = secureStorage.venueId ?: return
        viewModelScope.launch {
            if(_items.value.firstOrNull {it.id==id}?.type=="PAY_CASH") {
                _errorMessage.value="El pago se conserva hasta comprobar su resultado. No vuelvas a cobrar."
                return@launch
            }
            // D5 · B2b (R5-1) y D29: si no se pudo borrar la foto de su mesa o sacar la ronda de su borrador, la operación se queda.
            val deLaNueva = try {
                // hz:14c40593:D4 (A7): esta fila es lo único que liga la cuenta separada con la original: sin ella, la original se volvería a
                // cobrar completa mientras el efectivo de la separada sigue por subir.
                val suyas = _items.value.firstOrNull { it.id == id }?.let(::cuentaSeparada)
                    ?.let { syncOutbox.filasSinResolverDeLaOrden(venueId, setOf(it)) }.orEmpty()
                if (suyas.any { it.estado != com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED }) {
                    _errorMessage.value = "Falta subir lo que se cobró o agregó en esa cuenta. Márcala cuando termine."
                    return@launch
                }
                suyas.also { syncOutbox.dismissRejected(venueId,id) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { _errorMessage.value = "No se pudo marcar como resuelta. Libera espacio en el aparato e intenta de nuevo."; return@launch }
            _successMessage.value = if (deLaNueva.any { it.tipo == "PAY_CASH" })
                "El cobro de esa cuenta no se registró: revísalo antes de cobrar la original." else "Operación marcada como resuelta"
            load()
        }
    }

    /**
     * Un mensaje que NO depende del desenlace es una mentira con palomita
     * verde: el gerente lee "listo", el cobro sigue en la lista, y esta pantalla
     * existe justo para responder "¿este cobro entró?".
     */
    fun retryPayment(id: String) {
        if (!canResolve) return
        if (_retryingPaymentId.value != null) return // ya hay uno en vuelo
        _retryingPaymentId.value = id
        viewModelScope.launch {
            try {
            when (val outcome = paymentSyncService.retryFailedPayment(id)) {
                is PaymentSyncService.RetryOutcome.Applied ->
                    _successMessage.value = "Cobro sincronizado"
                is PaymentSyncService.RetryOutcome.StillQueued ->
                    _errorMessage.value = "El pago sigue guardado y su resultado no está confirmado. No vuelvas a cobrar."
                is PaymentSyncService.RetryOutcome.ConsultaSinPrueba ->
                    _errorMessage.value = "No se pudo comprobar que esta cuenta esté cancelada y sin cobros. El intento sigue por revisar. No vuelvas a cobrar."
                is PaymentSyncService.RetryOutcome.Rejected ->
                    _errorMessage.value = outcome.error?.let { detalleRechazo(it) }
                        ?: "El servidor volvió a rechazar el cobro"
                is PaymentSyncService.RetryOutcome.CancelledZeroPaymentReview -> {
                    if (canResolve && secureStorage.venueId == outcome.propuesta.original.venueId &&
                        secureStorage.userId == outcome.propuesta.actor && secureStorage.userRole?.uppercase() == outcome.propuesta.rol &&
                        syncOutbox.contextoDeSesionQ15() == outcome.propuesta.contexto) _revisionCancelada.value = outcome.propuesta
                }
            }
            load()
            } finally {
                _retryingPaymentId.value = null
            }
        }
    }

    fun cerrarRevisionCancelada() {
        if (_retryingPaymentId.value == null) _revisionCancelada.value = null
    }

    fun confirmarRevisionCancelada() {
        val proposal = _revisionCancelada.value ?: return
        if (!canResolve || _retryingPaymentId.value != null) return
        _retryingPaymentId.value = proposal.original.id
        viewModelScope.launch {
            try {
                val saved = paymentSyncService.confirmarRevisionCancelada(proposal)
                _revisionCancelada.value = null
                if (saved) _successMessage.value = "Revisión guardada en el historial."
                else _errorMessage.value = "No se pudo comprobar la revisión. El intento sigue conservado; no vuelvas a cobrar."
                load()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) {
                _revisionCancelada.value = null
                _errorMessage.value = "No se pudo guardar la revisión. El intento sigue conservado."
            } finally { _retryingPaymentId.value = null }
        }
    }

    /**
     * "Marcar resuelta" para un COBRO fallido. Existía para operaciones
     * rechazadas y reservas pero no para cobros: la guía decía "márcalo como
     * resuelto" apuntando a un botón inexistente, y un cobro en "ya está
     * pagada" era IRRESOLUBLE — tarjeta y banner eternos (visto en la T3 el
     * 2026-08-09 con el caso real de $129).
     */
    fun dismissPayment(id: String) {
        if (!canResolve) return
        viewModelScope.launch {
            val removed=paymentSyncService.dismissFailedPayment(id)
            if(removed) _successMessage.value="Cobro marcado como resuelto"
            else _errorMessage.value="El pago se conserva hasta comprobar su resultado. No vuelvas a cobrar."
            load()
        }
    }

    /** Ya se resolvió a mano (se volvió a agendar, se llamó al cliente). */
    fun dismissReservationAction(rowId: Long) {
        if (!canResolve) return
        viewModelScope.launch {
            reservationRepository.dismissQuarantined(rowId)
            _successMessage.value = "Acción de reserva marcada como resuelta"
            load()
        }
    }

    // MARK: - D4 · «Sí llegó» en una llegada rechazada, y el aviso cuando el SERVIDOR la corrigió solo

    /**
     * «Sí llegó» y «Marcar resuelta» del aviso piden lo MISMO que en el detalle de la reserva (`reservations:update`, que
     * recepción tiene por omisión), no el candado de gerente de [canResolve]: van al SERVIDOR, que las juzga con su propio
     * permiso, y la fila sólo se borra cuando él ya contestó. Las demás acciones de aquí siguen con [canResolve].
     */
    val canFixArrival: Boolean
        get() = ReservationsCapability.fromPermissions(secureStorage.venuePermissions).canUpdate

    /** La fila de la llegada rechazada que se está corrigiendo: al salir bien, se va de la lista. */
    private var filaPorCorregir: Long? = null

    /**
     * La zona de la sucursal de una fila del kiosco ([KioskTap.venueOf]): su aviso y el título de su «Sí llegó» dicen la
     * hora de ESA sucursal, aunque la sesión ande en otra (Cancún va una hora adelante de CDMX). La toma de la lista de
     * sucursales del usuario (la del selector). Si no la conoce, o la fila no trae sucursal, la de la activa, como antes:
     * no se inventa una zona.
     */
    fun zonaDe(venueId: String?): String? =
        venueId?.takeIf { it != secureStorage.venueId }
            ?.let { v -> secureStorage.venuesList.firstOrNull { it.id == v }?.timezone?.takeIf { it.isNotBlank() } }
            ?: secureStorage.venueTimezone

    val undo = UndoNoShowFlow(reservationRepository, viewModelScope, ::zonaDe) {
        filaPorCorregir?.let { reservationRepository.dismissQuarantined(it) }
        filaPorCorregir = null
        load()
    }

    /**
     * Una llegada del kiosco que el SERVIDOR rechazó porque su «No asistió» le ganó (y no pudo corregirlo solo). La fila
     * guarda el TEXTO del 409, no su código: se reconoce por él (`kioskCheckIn.service.ts`, «…ya estaba como «No asistió»…»).
     * ponytail: si el SERVIDOR cambia ese texto el botón deja de salir y queda «Revisa la reserva en Reservaciones»
     * (falla segura); entonces, guardar el `code` del rechazo en la fila.
     */
    fun canUndoNoShow(entry: PendingReservationActionEntity): Boolean =
        canFixArrival && entry.action == KioskTap.ACTION && entry.lastError?.contains("«No asistió»") == true

    fun undoNoShow(entry: PendingReservationActionEntity) {
        val ui = undo.ui.value
        if (!canUndoNoShow(entry) || ui.busyId != null || ui.prompt != null) return
        filaPorCorregir = entry.rowId
        // Contra la sucursal DE LA LLEGADA (su toque guardado la trae), aunque la sesión ande en otra.
        undo.start(entry.reservationId, venueId = KioskTap.venueOf(entry.payloadJson))
    }

    fun isCorrectionNotice(entry: PendingReservationActionEntity): Boolean = entry.action == KioskTap.CORRECTION

    /** «Karla R. llegó a las 08:49 sin conexión; su «No se presentó» ya quedó como «Llegó».» y un «Pendiente: …» por cada cosa que falta. */
    fun correctionNoticeLines(entry: PendingReservationActionEntity): List<String> {
        val c = KioskTap.parseCorrection(entry.payloadJson)
        val hora = UndoNoShowTexts.hhmm(c?.tappedAt, zonaDe(KioskTap.venueOf(entry.payloadJson)))
        return listOf(UndoNoShowTexts.kioskNotice(c?.name, hora)) +
            c?.pending.orEmpty().map { "Pendiente: ${UndoNoShowTexts.pending(it)}" }
    }

    private val _resolviendoAviso = MutableStateFlow<Long?>(null)
    val resolviendoAviso: StateFlow<Long?> = _resolviendoAviso.asStateFlow()

    /** «Marcar resuelta» que no salió: sin red en ámbar, un rechazo humanizado; nunca el texto crudo en rojo. */
    private val _resolveNotice = MutableStateFlow<UndoNoShowFlow.Notice?>(null)
    val resolveNotice: StateFlow<UndoNoShowFlow.Notice?> = _resolveNotice.asStateFlow()

    fun consumeResolveNotice() {
        _resolveNotice.value = null
    }

    /** «Marcar resuelta» del aviso: se resuelve en el SERVIDOR (sólo con red) y entonces sale de la franja. */
    fun resolveCorrectionNotice(entry: PendingReservationActionEntity) {
        if (!canFixArrival || !isCorrectionNotice(entry) || _resolviendoAviso.value != null) return
        _resolviendoAviso.value = entry.rowId
        _resolveNotice.value = null
        viewModelScope.launch {
            try {
                // Contra la sucursal DEL AVISO (la de la llegada), aunque la sesión ande en otra; un aviso viejo sin ella va
                // contra la de la sesión, como antes.
                val venueId = KioskTap.venueOf(entry.payloadJson)
                val r = reservationRepository.resolveNoShowCorrection(entry.reservationId, venueId = venueId)
                // 404 en SU sucursal: el SERVIDOR ya no la tiene pendiente. Se quita para que no se atore, sin decir que la
                // resolvimos; allá siguen su registro, la campanita y el correo. Cualquier otro error deja el aviso, y también
                // el 404 de un aviso viejo (sin sucursal): pudo venir de la sucursal equivocada.
                val yaNoEstaba = venueId != null && (r.exceptionOrNull() as? ReservationApiException)?.status == 404
                if (r.isSuccess || yaNoEstaba) {
                    reservationRepository.dismissQuarantined(entry.rowId)
                    _successMessage.value = if (yaNoEstaba) UndoNoShowTexts.NO_LONGER_PENDING else UndoNoShowTexts.RESOLVED
                    load()
                } else {
                    _resolveNotice.value = UndoNoShowFlow.resolveFailure(r.exceptionOrNull())
                }
            } finally {
                _resolviendoAviso.value = null
            }
        }
    }

    /** Qué intentaba hacer el mesero, en palabras. */
    fun describeReservationAction(action: String): String = when (action) {
        "CONFIRM" -> "Confirmar reserva"
        "CHECK_IN" -> "Registrar llegada"
        "COMPLETE" -> "Completar reserva"
        "NO_SHOW" -> "Marcar no presentado"
        "CANCEL" -> "Cancelar reserva"
        "RESCHEDULE" -> "Reagendar"
        "CREATE" -> "Crear reserva"
        "UPDATE" -> "Editar reserva"
        com.avoqado.pos.kiosk.data.KioskTap.ACTION -> "Llegada en el kiosco (sin conexión)"
        com.avoqado.pos.kiosk.data.KioskPhone.ACTION -> "Teléfono tecleado en el kiosco (sin conexión)"
        KioskTap.CORRECTION -> "Llegada del kiosco corregida"
        else -> action
    }

    /**
     * Qué hacer con ella. La diferencia importa: una reserva que nunca se creó
     * deja a alguien sin lugar, y una cancelación que no llegó deja una mesa
     * bloqueada toda la noche.
     */
    /**
     * Lo que dijo el server, si lo dijo: es más útil que cualquier guía nuestra. D6 · A: una fila que nunca tuvo respuesta final
     * la dejó la cola de una versión anterior, y ya no se manda.
     */
    fun reservationRejectionReason(entry: PendingReservationActionEntity): String? =
        ReservationRepository.motivoDeRevision(entry)?.let {
            if (entry.attemptCount < ReservationRepository.MAX_ATTEMPTS) it else ServerErrorText.humanize(it)
        }

    fun reservationResolutionHint(entry: PendingReservationActionEntity): String = when {
        // Codex A1 #6 y A2 #7: la versión anterior pudo mandar el alta y cerrarse antes de anotar el intento, y contaba como
        // intento un tiempo agotado: ningún número de intentos prueba que no quedó. Repetirla a ciegas haría otra cita.
        entry.action == "CREATE" -> "Pudo haberse creado: búscala en la agenda y, si no aparece, agéndala de nuevo."
        // Se intentó sin respuesta final: pudo haber llegado. En una reserva, siempre (Codex A6 #4): la versión anterior pudo
        // mandarla y cerrarse antes de anotar el intento, así que ni cero ni todos los intentos prueban que no llegó.
        entry.action in accionesDeReserva || entry.attemptCount in 1 until ReservationRepository.MAX_ATTEMPTS ->
            "Pudo haber llegado al servidor: revisa la reserva antes de repetirla."
        else -> reservationResolutionHintPorAccion(entry)
    }

    private val accionesDeReserva = com.avoqado.pos.reservations.domain.ReservationAction.entries.map { it.name }.toSet()

    /** customerId → nombre, leído en [load] para las altas viejas de clientas registradas (llega después de la lista). */
    private val _nombresDeClientes = MutableStateFlow<Map<String, String>>(emptyMap())
    val nombresDeClientes: StateFlow<Map<String, String>> = _nombresDeClientes.asStateFlow()

    private fun altaDe(entry: PendingReservationActionEntity): com.avoqado.pos.reservations.data.model.CreateReservationRequest? =
        if (entry.action != "CREATE") null else runCatching {
            jsonDeFilas.decodeFromString(
                com.avoqado.pos.reservations.data.model.CreateReservationRequest.serializer(),
                entry.payloadJson ?: return null,
            )
        }.getOrNull()

    /** Para quién y a qué hora era un alta vieja, para buscarla en la agenda. */
    fun reservationRequestLine(entry: PendingReservationActionEntity, nombres: Map<String, String> = nombresDeClientes.value): String? {
        val alta = altaDe(entry) ?: return null
        val quien = alta.guestName?.takeIf { it.isNotBlank() }
            ?: alta.guestPhone?.takeIf { it.isNotBlank() }
            ?: alta.customerId?.let { nombres[it] ?: "un cliente registrado" }
        return listOfNotNull(quien, horaEnCadaZona(alta.startsAt)).takeIf { it.isNotEmpty() }?.joinToString(" · ", prefix = "Era para ")
    }

    /**
     * Codex A2 #7: la fila vieja no guardó su sucursal. Si las sucursales del usuario están en una sola zona, su hora; si no, la
     * hora en cada zona («10:00 en Centro o 11:00 en Cancún»), sin adivinar cuál era. La de la sucursal abierta va primero.
     */
    private fun horaEnCadaZona(startsAt: String): String? {
        val instante = runCatching { java.time.Instant.parse(startsAt) }.getOrNull() ?: return null
        val sucursales = secureStorage.venuesList
        val activa = zonaDe(null) ?: com.avoqado.pos.core.util.VenueTimeZone.DEFAULT_TZ
        val zonas = (
            listOf(activa to (sucursales.firstOrNull { it.id == secureStorage.venueId }?.name ?: "esta sucursal")) +
                sucursales.mapNotNull { v -> v.timezone?.takeIf { it.isNotBlank() }?.let { it to v.name } }
            ).distinctBy { it.first }
        val conFecha = java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm")
        val primera = com.avoqado.pos.core.util.VenueTimeZone.at(instante, activa)
        if (zonas.size == 1) return primera.format(conFecha)
        return zonas.joinToString(" o ") { (zona, nombre) ->
            val t = com.avoqado.pos.core.util.VenueTimeZone.at(instante, zona)
            val hora = if (zona == activa || t.toLocalDate() != primera.toLocalDate()) t.format(conFecha) else t.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
            "$hora en $nombre"
        }
    }

    private val jsonDeFilas = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }

    private fun reservationResolutionHintPorAccion(entry: PendingReservationActionEntity): String = when (entry.action) {
        // El texto del servidor (renglón de arriba) ya dice quién llegó, a qué hora y qué pasó; aquí sólo a dónde ir.
        com.avoqado.pos.kiosk.data.KioskTap.ACTION -> "Revisa la reserva en Reservaciones."
        // Asistencia verificada: si la alumna sí llegó, se marca a mano (cuenta «a mano por» quien la marque).
        com.avoqado.pos.kiosk.data.KioskPhone.ACTION -> "Si el cliente sí llegó, márcalo a mano en Reservaciones."
        else -> "La operación nunca llegó al servidor. Revisa la reserva y vuelve a hacerla si sigue aplicando."
    }

    fun consumeSuccess() {
        _successMessage.value = null
    }

    /** Texto humano por tipo de operación. */
    fun describeType(type: String): String = when (type) {
        "OPEN_TABLE" -> "Abrir mesa"
        "ADD_ITEMS" -> "Enviar ronda"
        "PAY_CASH" -> "Cobro en efectivo"
        "APPLY_DISCOUNT" -> "Aplicar descuento"
        "APPLY_SERVICE_CHARGE" -> "Cargo por servicio"
        "COMP_ORDER" -> "Cortesía de cuenta"
        "UPDATE_DETAILS" -> "Editar detalles"
        "CANCEL_ORDER" -> "Cancelar cuenta"
        "MOVE_ORDER" -> "Mover mesa"
        "MERGE_ORDERS" -> "Unir cuentas"
        "SPLIT_ORDER" -> "Separar cuenta"
        "SPLIT_BY_SEAT" -> "Separar por puesto"
        "ASSIGN_ORDER" -> "Asignar mesero"
        "CLEAR_TABLE" -> "Liberar mesa"
        "KDS_TICKET_MARK" -> "Marca de comanda en papel"
        "KDS_ITEM_PROGRESS" -> "Avance de cocina"
        else -> type
    }

    /**
     * D5 · B3 (C3): el servidor rechaza «Liberar mesa» con un código genérico (`BUSINESS_RULE`) y el texto en inglés
     * «Cannot clear table with unpaid order ORD-…» (sin el saldo): se traduce por tipo y texto. Lo demás pasa igual.
     */
    fun describeMessage(type: String, message: String?): String? {
        // D7: la ronda que llegó cuando otra caja ya había cobrado la cuenta (SERVIDOR viejo o venta sin mesa; el nuevo la pone aparte).
        if (rondaACuentaCobrada(type, message)) return "Otra caja ya cobró esta cuenta antes de que llegara esta ronda: la ronda no entró a la cuenta."
        if (!mesaConSaldo(type, message)) return message
        val cuenta = message!!.removePrefix(com.avoqado.pos.core.data.local.database.RECHAZO_MESA_CON_SALDO).trim()
        return "La mesa sigue ocupada: la cuenta ${if (cuenta.isEmpty()) "" else "$cuenta "}todavía debe."
    }

    private fun rondaACuentaCobrada(type: String, message: String?) =
        type == "ADD_ITEMS" && message?.startsWith(com.avoqado.pos.core.data.local.database.RECHAZO_RONDA_CUENTA_COBRADA) == true

    private fun mesaConSaldo(type: String, message: String?) = type == "CLEAR_TABLE" && message?.startsWith(com.avoqado.pos.core.data.local.database.RECHAZO_MESA_CON_SALDO) == true

    /** Guía de resolución según la razón del rechazo. */
    fun resolutionHint(errorCode: String?, type: String, message: String? = null): String = if (rondaACuentaCobrada(type, message)) {
        "Lo de esta ronda no se cobró. Avisa a la caja para cobrarlo en una cuenta nueva de la mesa."
    } else if (mesaConSaldo(type, message)) {
        "Si ya se cobró, la mesa se libera sola al subir el cobro. Si sigue ocupada en el plano, cobra lo que falta y libérala."
    } else if(type=="PAY_CASH" && errorCode!="STALE_DEVICE_SEQUENCE") {
        "El resultado de este pago no está confirmado. Conserva su folio y el efectivo registrado. No vuelvas a cobrar."
    } else when (errorCode) {
        // 🔴 Esta cuenta NO se puede anular ni fusionar hasta que su cobro con tarjeta termine:
        // lo que hace falta es resolver el cobro, no volver a intentar la operación.
        com.avoqado.pos.payment.domain.CancelacionDeCobro.ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE ->
            com.avoqado.pos.payment.domain.CancelacionDeCobro.COBRO_EN_CURSO_BLOQUEA_CUENTA
        "TABLE_OWNED_BY_OTHER" -> "Otro mesero ya trabajaba esta mesa. Revisa con él y vuelve a hacer la operación si aplica."
        // Ola 4: Anular / Unir de la cola, rechazado porque la cuenta ya no estaba donde se eligió.
        com.avoqado.pos.tables.domain.ORDER_MOVED -> com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR
        "FEATURE_LOCKED" -> "El plan de la sucursal no tiene esta función activa. Contacta a administración."
        "ORDER_NOT_FOUND" -> "La orden ya no existe (pudo cancelarse). No requiere acción."
        "OUTCOME_UNKNOWN" -> "El servidor evitó repetirla porque su resultado quedó incierto. Revisa la cuenta y la caja antes de hacer cualquier corrección."
        "STALE_DEVICE_SEQUENCE" -> "El dispositivo detectó una numeración anterior. Revisa la cuenta y los cobros antes de repetir esta operación."
        else -> if (type == "PAY_CASH") {
            "El resultado de este pago no está confirmado. Conserva su folio y el efectivo registrado. No vuelvas a cobrar."
        } else {
            "El servidor rechazó esta operación. Revísala y vuelve a hacerla manualmente si sigue aplicando."
        }
    }

    /** D2 (6-nov): si el cobro fue de un paquete, qué se vendió, a quién y si ya se entregó. null = no fue un paquete. */
    fun loVendido(payment: PendingPaymentEntity): String? = pendingGrantQueue?.loVendidoConElCobro(payment.id)

    fun paymentResolutionHint(payment: PendingPaymentEntity): String =
        payment.lastError?.let { detalleRechazo(it) }
            ?: "El cobro no logró confirmarse. Conserva el efectivo registrado y reintenta cuando el servidor esté disponible."

    /**
     * Traduce el error crudo del server a lo que el gerente tiene que DECIDIR.
     *
     * 🔴 El caso que importa es "Order is already paid": NO es un cobro perdido,
     * es un cobro que YA quedó aplicado y cuya respuesta se perdió en el camino
     * (servidor reiniciado, WiFi caído a media respuesta). El texto genérico
     * —"verifica la orden y la caja antes de reintentar"— empuja justo al error
     * contrario: volver a cobrarle al cliente algo que ya pagó.
     *
     * Visto el 2026-08-09: seis reintentos con ese 400 y el dinero ya estaba
     * registrado desde el primero.
     */
    fun detalleRechazo(error: String): String {
        if (error == CortesiaPersistida.AVISO) return CortesiaPersistida.AVISO
        // These are the two persisted HTTP formats from PaymentSyncService. Body amounts and folios are not codes.
        val prefix = error.trimStart()
        val code = Regex("""^(?:Error|HTTP)\s+([1-5]\d{2})(?=$|[\s:])""",RegexOption.IGNORE_CASE)
            .find(prefix)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""^Order recreate (?:failed|server error)\s+\(([1-5]\d{2})\)(?=$|:)""",RegexOption.IGNORE_CASE)
                .find(prefix)?.groupValues?.get(1)?.toIntOrNull()
        return when {
        code == 401 ->
            "La sesión expiró. Inicia sesión de nuevo cuando no queden operaciones pendientes y vuelve a intentar."
        // hz:ddfcd1d0:D5: llegó con las ventas apagadas. No es del puesto de nadie, y se recupera con «Reintentar».
        code == 403 && error.indexOf('{').let { it >= 0 && RespuestaProhibida.esVentasApagadas(error.substring(it)) } ->
            "La sucursal tenía las ventas apagadas y este cobro no se registró. Si aquí sí se vende, pide al dueño que " +
                "prenda las ventas en el panel y después un gerente toca «Reintentar»."
        code == 403 ->
            "El empleado no tenía permiso para registrar este cobro. Un gerente debe revisar el rol y reintentarlo."
        code == 404 ->
            "La orden vinculada ya no existe. Verifica caja y ventas antes de volver a cobrar."
        error.contains("already paid", ignoreCase = true) ->
            "El servidor informa que la cuenta está pagada. Comprueba este pago por su folio; no vuelvas a cobrar."
        code == 400 -> {
            val fallback = "El servidor rechazó los datos. Verifica la orden y la caja antes de reintentar."
            val start = error.indexOf('{')
            // `paraQuienRevisa`: este efectivo ya se recibió; nada de «vuelve a cobrar» (hz:nube0000:na6aaa61).
            val detail = if (start >= 0) ServerErrorText.paraQuienRevisa(ServerErrorText.fromResponseBody(error.substring(start),fallback)) else fallback
            detail.replace(Regex("<[^>]*>"), "").filterNot { it.isISOControl() }
                .replace(Regex("\\s+"), " ").trim().take(500).ifBlank { fallback }
        }
        else ->
            "El cobro no logró confirmarse. Conserva el efectivo registrado y reintenta cuando el servidor esté disponible."
        }
    }
}

/** D52: un cobro pendiente de otra sucursal de este aparato; [sucursal] = su nombre si esta persona la tiene, si no null. */
data class CobroDeOtraSucursal(val cobro: PendingPaymentEntity, val sucursal: String?)

/** D52: qué hacer con un cobro de otra sucursal. Sin botones: los permisos son por sucursal. PURA. */
fun textoDeCobroDeOtraSucursal(sucursal: String?): String =
    if (sucursal != null) "Es de $sucursal. Cambia a $sucursal para resolverla (Más › Sucursal)."
    else "Es de otra sucursal a la que esta sesión no tiene acceso: avisa a un gerente de esa sucursal."
