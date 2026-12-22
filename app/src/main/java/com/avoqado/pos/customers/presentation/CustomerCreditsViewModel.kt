package com.avoqado.pos.customers.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.ResultadoDeCanje
import com.avoqado.pos.articles.data.model.CreditBalanceItem
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.model.CreditPurchaseBalance
import com.avoqado.pos.customers.data.DesenlaceDeEntrega
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Staff-facing prepaid credit-pack ("membresías") operations for a customer:
 * balance, sell in person, redeem. Mirrors iOS CreditPacksRepository usage.
 */
@HiltViewModel
class CustomerCreditsViewModel @Inject constructor(
    private val articlesRepository: ArticlesRepository,
    private val pendingGrantQueue: com.avoqado.pos.customers.data.PendingGrantQueue,
    private val roleManager: com.avoqado.pos.core.domain.RoleManager,
) : ViewModel() {

    /** «Vender paquete» y «Usar» siguen el permiso que pide el SERVIDOR en cada llamada (hz:1c2e2347:D2). */
    val canSell: Boolean get() = roleManager.canVenderPaquetes
    val canRedeem: Boolean get() = roleManager.canUsarPaquetes

    /** Ver el saldo de la clienta: `creditPacks:read`, lo que pide `GET /mobile/.../credit-balance` (hz:b81d3c03:D3). */
    val puedeVerSaldo: Boolean get() = roleManager.canVerSaldoDePaquetes

    private val _balances = MutableStateFlow<List<CreditPurchaseBalance>>(emptyList())
    val balances: StateFlow<List<CreditPurchaseBalance>> = _balances.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _busyBalanceId = MutableStateFlow<String?>(null)
    val busyBalanceId: StateFlow<String?> = _busyBalanceId.asStateFlow()

    private val _sellingPackId = MutableStateFlow<String?>(null)
    val sellingPackId: StateFlow<String?> = _sellingPackId.asStateFlow()

    /**
     * Los paquetes que se pueden vender (reusa la lista de Artículos, que sí trae los apagados para administrarlos). D15: uno que el
     * panel apagó no se ofrece ni en la cuadrícula ni en la ficha; antes se cobraba y el servidor lo rechazaba con el dinero ya cobrado.
     */
    val packs: StateFlow<List<CreditPack>> = articlesRepository
        // hz:5fad4f26:D4: antes de leer el valor compartido se tiran los paquetes que dejó en memoria quien salió.
        .also { it.vaciarSiCambioLaSesion() }
        .creditPacks
        .map(::paquetesVendibles)
        .stateIn(viewModelScope, SharingStarted.Eagerly, paquetesVendibles(articlesRepository.creditPacks.value))

    private val _loadError = MutableStateFlow(false)
    val loadError: StateFlow<Boolean> = _loadError.asStateFlow()

    /** hz:1f4cd856:D2: cómo va la lista de «Vender paquete». Sin esto, sin red decía que el negocio no tiene ninguno. */
    enum class Lista { CARGANDO, LEIDA, FALLO, SIN_PERMISO }

    private val _lista = MutableStateFlow(Lista.CARGANDO)
    val lista: StateFlow<Lista> = _lista.asStateFlow()
    private var cargaDeLaLista: Job? = null

    /** hz:e681e423:D2: los paquetes que esta clienta ya compró hasta su máximo. Null = todavía no se sabe (cargando o sin red). */
    private val _paquetesEnSuMaximo = MutableStateFlow<MaximoDeLaClienta?>(null)
    val paquetesEnSuMaximo: StateFlow<MaximoDeLaClienta?> = _paquetesEnSuMaximo.asStateFlow()

    /**
     * Cuántas membresías YA COBRADAS se quedaron sin entregar en el último
     * intento. Van encoladas (no se pierden), pero el mostrador tiene que
     * enterarse en el momento: la pantalla lo pinta y luego lo limpia.
     */
    private val _undeliveredGrants = MutableStateFlow(0)
    val undeliveredGrants: StateFlow<Int> = _undeliveredGrants.asStateFlow()

    /** Lo que falta sólo espera red: se dice sin alarma. false = el servidor rechazó algo y lo tiene que ver una persona. */
    private val _entregaSoloEsperaRed = MutableStateFlow(false)
    val entregaSoloEsperaRed: StateFlow<Boolean> = _entregaSoloEsperaRed.asStateFlow()

    /** Cómo quedó la venta de la ficha, si no quedó entregada. */
    private val _avisoDeVenta = MutableStateFlow<String?>(null)
    val avisoDeVenta: StateFlow<String?> = _avisoDeVenta.asStateFlow()

    /** Se abrió otra vez «Vender»: lo de la venta anterior ya se leyó. */
    fun limpiarAvisoDeVenta() {
        _avisoDeVenta.value = null
    }

    /** El aviso ya se mostró y el usuario lo acusó de recibo. */
    fun clearUndeliveredGrants() {
        _undeliveredGrants.value = 0
    }

    /**
     * @param background la consulta corre SOLA (la tarjeta del carrito la lanza
     * al adjuntar un cliente). En la ficha del cliente se deja en `false`: ahí
     * el usuario abrió justamente ese expediente, y esa pantalla presenta un
     * saldo vacío como "Sin paquetes activos" — callar el 403 la haría mentir.
     */
    fun load(customerId: String, background: Boolean = false) {
        // Codex r3 #5: la respuesta tardía de la clienta anterior no pinta a la que se abrió después (ni su máximo).
        cargaDelSaldo?.cancel()
        clienteActual = customerId
        // hz:b81d3c03:D3: sin el permiso, el SERVIDOR contesta 403 y la ficha lo decía como falta de red. Ni se pide.
        if (!puedeVerSaldo) {
            _isLoading.value = false
            _loadError.value = false
            _balances.value = emptyList()
            _paquetesEnSuMaximo.value = null
            return
        }
        cargaDelSaldo = viewModelScope.launch {
            _isLoading.value = true
            // Lo de la clienta anterior no vale para ésta: mientras carga, no se sabe.
            _paquetesEnSuMaximo.value = null
            val result = articlesRepository.fetchCustomerCredits(customerId, background = background)
            _loadError.value = result == null
            _balances.value = result?.compras ?: emptyList()
            _paquetesEnSuMaximo.value = result?.let { MaximoDeLaClienta(customerId, it.paquetesEnSuMaximo) }
            _isLoading.value = false
        }
    }

    private var cargaDelSaldo: Job? = null

    /** La última clienta abierta: lo que termina tarde de otra (un canje, una venta) no la vuelve a cargar encima (Codex r4 #3). */
    private var clienteActual: String? = null

    /** Al abrir «Vender»: la lista de paquetes y, otra vez, sus compras (pudo comprar en línea desde que se abrió la ficha; Codex r3 #4). */
    fun abrirVenta(customerId: String) {
        limpiarAvisoDeVenta()
        loadPacks()
        load(customerId)
    }

    fun loadPacks() {
        // Product grids are shared by several roles. Memberships are optional:
        // do not issue a request that the effective venue permissions already
        // tell us will be rejected (and would surface as a global 403 toast).
        // hz:5fad4f26:D4: antes de decidir no pedir nada, se tiran los paquetes que dejó en memoria quien salió.
        articlesRepository.vaciarSiCambioLaSesion()
        // La última lectura manda: una anterior que llega tarde no pisa la lista que ya se enseñó (Codex r1 #5).
        cargaDeLaLista?.cancel()
        if (!roleManager.canReadCreditPacks) { _lista.value = Lista.SIN_PERMISO; return }
        // Y aunque el espejo de permisos del cliente se desfase del server, el
        // 403 tampoco puede saltar: esta precarga la dispara pintar la pantalla.
        _lista.value = Lista.CARGANDO
        cargaDeLaLista = viewModelScope.launch {
            val leida = articlesRepository.fetchCreditPacks(background = true).isSuccess
            ensureActive()   // relevada: su petición pudo fallar ya cancelada, y ese fallo no es de la lectura nueva (Codex r2 #2)
            _lista.value = if (leida) Lista.LEIDA else Lista.FALLO
        }
    }

    /**
     * La venta desde la ficha: la cajera ya cobró a mano. 🔴 D4: la entrega queda en disco con su llave ANTES de la red: si se pierde
     * la respuesta, la cola reintenta con la misma llave y el servidor contesta la misma compra, en vez de vender otra.
     */
    fun sell(pack: CreditPack, customerId: String, customerName: String?, onDone: () -> Unit) {
        // Un doble toque en «Ya cobré: vender» llega dos veces antes de que se cierre la confirmación: la segunda no vende otra.
        if (_sellingPackId.value != null) return
        _sellingPackId.value = pack.id
        viewModelScope.launch {
            _avisoDeVenta.value = null
            val fila = pendingGrantQueue.guardarVentaDeFicha(pack, customerId, customerName)
            if (fila == null) {
                _sellingPackId.value = null
                _avisoDeVenta.value = pendingGrantQueue.avisoSinVentas?.takeIf { it.isNotBlank() } ?: "No se pudo guardar la venta en este aparato. Intenta de nuevo."
                return@launch
            }
            val desenlace = pendingGrantQueue.entregarDeFicha(fila.id)
            _sellingPackId.value = null
            when (desenlace) {
                // null: la cola ya la entregó mientras tanto.
                DesenlaceDeEntrega.ENTREGADA, null -> {
                    if (customerId == clienteActual) load(customerId)
                    onDone()
                }
                // La cajera ya cobró: se queda en «Operaciones por revisar» aunque cierre esta ventana.
                DesenlaceDeEntrega.RECHAZADA -> _avisoDeVenta.value =
                    "${pendingGrantQueue.motivoDe(fila.id) ?: "No se pudo vender el paquete"}. Quedó en «Operaciones por revisar»."
                // Sin red, un 5xx o la sesión vencida: ya está guardada y la cola la entrega. Volver a tocar vendería otra.
                else -> _avisoDeVenta.value = "Sin conexión con Avoqado: la venta quedó guardada y el paquete se entrega solo al volver."
            }
        }
    }

    /**
     * El cobro de esta venta se confirmó: se entrega lo suyo y se le dice a la cajera cómo quedó.
     *
     * ── El criterio del modal global, con sus DOS mitades ──────────
     * El modal crudo de permisos sólo puede salir de una petición que
     *   (a) nació de un TOQUE del usuario en esta pantalla y cuyo
     *       fracaso impide justo lo que pidió, O BIEN
     *   (b) cuyo fracaso deja DINERO YA COBRADO sin su contraparte.
     * Ésta corre sola al confirmarse el cobro, así que (a) no aplica: a un cajero, "activa «creditPacks:sell»" no le sirve de
     * nada y le tapa la pantalla a media venta. Pero (b) SÍ aplica: el cliente pagó su membresía y no la recibió.
     *
     * Por eso el fallo hace las DOS cosas: se queda en la cola (durable, no se pierde la entrega) y se expone para que la pantalla
     * lo avise. No lo vuelvas a silenciar razonando sólo "corre sola": eso es la mitad (a), y aquí manda la (b).
     */
    fun entregarCobradas(venta: String) {
        viewModelScope.launch {
            val desenlaces = pendingGrantQueue.entregarVenta(venta)
            val sinEntregar = desenlaces.count { it != DesenlaceDeEntrega.ENTREGADA }
            if (sinEntregar > 0) {
                _entregaSoloEsperaRed.value = DesenlaceDeEntrega.RECHAZADA !in desenlaces
                _undeliveredGrants.value = sinEntregar
            }
        }
    }

    /** hz:16b4e757:D3: lo que la ventana «Canjear crédito» dice del último intento. */
    private val _avisoDeCanje = MutableStateFlow(AvisoDeCanje())
    val avisoDeCanje: StateFlow<AvisoDeCanje> = _avisoDeCanje.asStateFlow()

    /** Se abrió «Canjear crédito»: enseña los que quedan y, si el último canje de ese saldo sigue sin saberse, lo dice ANTES de tocar. */
    fun abrirCanje(item: CreditBalanceItem) {
        _avisoDeCanje.value = AvisoDeCanje(quedan = item.remainingQuantity, enDuda = articlesRepository.canjeEnDuda(item.id))
    }

    fun redeem(balanceId: String, customerId: String, onHecho: () -> Unit) {
        // hz:73e6a32c:D687: un doble toque llega dos veces antes de que el botón se apague; con un canje en vuelo el segundo no
        // registra otro uso (con un Ilimitado no se nota en la pantalla). Se marca ANTES de lanzar, como `sell`.
        if (_busyBalanceId.value != null) return
        _busyBalanceId.value = balanceId
        viewModelScope.launch {
            try {
                val visto = _avisoDeCanje.value.quedan
                val r = articlesRepository.redeemCredit(balanceId, visto)
                // El número nuevo viene en el rechazo: la ventana lo enseña aunque la lista no se pueda releer.
                val cambio = (r as? ResultadoDeCanje.Error)?.quedan
                _avisoDeCanje.value = AvisoDeCanje(
                    quedan = cambio ?: visto,
                    // Un «no tienes permiso» al terminar uno en duda no la resuelve: se dicen las dos cosas.
                    enDuda = r == ResultadoDeCanje.SinConfirmar || articlesRepository.canjeEnDuda(balanceId),
                    texto = when (r) {
                        ResultadoDeCanje.SinRed -> CANJE_SIN_RED
                        is ResultadoDeCanje.Error -> r.mensaje
                        else -> null
                    },
                    esError = r is ResultadoDeCanje.Error,
                )
                // En la duda también se relee: si sí quedó, el saldo ya lo dice.
                val pudoMoverse = r == ResultadoDeCanje.Hecho || r == ResultadoDeCanje.SinConfirmar || cambio != null
                if (pudoMoverse && customerId == clienteActual) load(customerId)
                if (r == ResultadoDeCanje.Hecho) {
                    onHecho()
                    // En el carrito el renglón sigue a la vista con el número de antes: el siguiente canje (mamá e hija) espera la
                    // relectura, a lo más 10 s. Si no, chocaría contra el propio.
                    withTimeoutOrNull(10_000) { cargaDelSaldo?.join() }
                }
            } finally {
                _busyBalanceId.value = null
            }
        }
    }
}

/**
 * hz:16b4e757:D3: lo que enseña la ventana. [quedan] = los que quedan de ese saldo, y el número que viaja con el canje: si ya son
 * otros, el SERVIDOR no descuenta nada. [enDuda] = el siguiente toque termina un canje que ya se mandó ([CANJE_SIN_CONFIRMAR]), no
 * descuenta otro. [texto] = cómo terminó el último toque; [esError] sólo para un «no» del SERVIDOR (la falta de red va en gris).
 */
data class AvisoDeCanje(val quedan: Int = 0, val enDuda: Boolean = false, val texto: String? = null, val esError: Boolean = false)

/** Vale al momento y al reabrir horas después: el toque TERMINA ese canje; el de hoy es otro y va aparte. */
internal const val CANJE_SIN_CONFIRMAR =
    "El último canje quedó sin confirmar. Toca «Canjear» para terminarlo: no se descuenta dos veces. Si va a usar otro, canjéalo después."
internal const val CANJE_SIN_RED = "Sin conexión: para canjear necesitas internet."

/**
 * hz:e681e423:D2: por qué la ficha no deja vender este paquete, o null si se puede. La cajera cobra ANTES de tocar «Ya cobré», y
 * el servidor rechaza la entrega de un paquete que la clienta ya compró hasta su máximo: se frena aquí, antes de cobrar. Un paquete
 * sin máximo se vende siempre (también sin red); uno con máximo, sólo cuando se sabe que no lo ha alcanzado.
 */
internal fun motivoParaNoVender(pack: CreditPack, enSuMaximo: Set<String>?, sinRespuesta: Boolean): String? = when {
    // Primero el saldo: es más nuevo que la lista de paquetes guardada (la dueña pudo ponerle máximo después; Codex r2 #6).
    enSuMaximo != null && pack.id in enSuMaximo -> "Ya compró el máximo"
    pack.maxPerCustomer == null -> null
    enSuMaximo == null -> if (sinRespuesta) "No se pudo revisar si ya lo compró" else "Revisando sus compras…"
    else -> null
}

/** Lo que se sabe del máximo, con la clienta a la que pertenece. `paquetes` null = el servidor no pudo revisarlo. */
data class MaximoDeLaClienta(val customerId: String, val paquetes: Set<String>?)

/** El motivo de la ficha abierta para [customerId]: lo que se sabe de otra clienta no cuenta (Codex r4 #3). */
internal fun motivoEnLaFicha(pack: CreditPack, customerId: String, maximo: MaximoDeLaClienta?, falloLaCarga: Boolean): String? {
    val deEsta = maximo?.takeIf { it.customerId == customerId }
    // El SERVIDOR no pudo revisar: la copia de los paquetes puede no saber que la dueña le acaba de poner máximo (Codex r5 #3).
    if (deEsta != null && deEsta.paquetes == null) return "No se pudo revisar si ya lo compró"
    return motivoParaNoVender(pack, deEsta?.paquetes, sinRespuesta = falloLaCarga)
}

/**
 * El motivo de la confirmación ya abierta para [pendiente], con la copia MÁS NUEVA del paquete: la dueña pudo ponerle máximo
 * mientras la confirmación estaba abierta, y la fila ya lo sabe (Codex r7 #1). Si ya no viene en la lista, con la que se abrió.
 */
internal fun motivoDeLaConfirmacion(
    pendiente: CreditPack,
    packs: List<CreditPack>,
    customerId: String,
    maximo: MaximoDeLaClienta?,
    falloLaCarga: Boolean,
): String? = motivoEnLaFicha(packs.firstOrNull { it.id == pendiente.id } ?: pendiente, customerId, maximo, falloLaCarga)

/**
 * D15: sólo lo que el panel tiene prendido. `active == null` es un servidor viejo que no lo manda: se ofrece, como antes.
 * hz:3a184f5b:D5: tampoco un paquete con una clase que no acepta paquetes: la clienta pagaría algo que no puede reservar.
 */
internal fun paquetesVendibles(packs: List<CreditPack>): List<CreditPack> =
    packs.filter { it.active != false && it.clasesSinPaquetes.isNullOrEmpty() }
