package com.avoqado.pos.customers.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.AutorizacionDeApertura
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.guardarConCandado
import com.avoqado.pos.core.data.network.pedirAutorizacion
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.ResultadoDeAjuste
import com.avoqado.pos.customers.data.SellosRepository
import com.avoqado.pos.customers.data.TarjetaDeSellos
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject

/**
 * Una apertura del diálogo «Ajustar sellos»: su identidad, su cliente y la tarjeta que el usuario vio al abrir.
 *
 * @param autorizacion hz:a3cf9914:D28: la del PIN tecleado al tocar. Si no es `null`, la apertura tiene candado: vive y muere con
 *   ella, y «Guardar» sale con su sello.
 */
data class AjusteAbierto(
    val id: Long,
    val customerId: String,
    val foto: TarjetaDeSellos,
    val autorizacion: AutorizacionDeApertura? = null,
)

sealed interface EstadoDeSellos {
    data object Cargando : EstadoDeSellos
    data object Oculto : EstadoDeSellos
    data object SinRed : EstadoDeSellos

    /** @param ajusteConPin hz:a3cf9914:D28: sin `loyalty:adjust` y con el PIN de gerente prendido: el botón sale con candado. */
    data class Listo(val tarjeta: TarjetaDeSellos, val puedeAjustar: Boolean, val ajusteConPin: Boolean = false) : EstadoDeSellos
}

/** Lo que dice el carrito junto al nombre del cliente; null = nada (leyendo, sin plan o programa apagado). */
fun sellosEnElCarrito(estado: EstadoDeSellos): String? = when (estado) {
    is EstadoDeSellos.Listo ->
        "${estado.tarjeta.stampsEarned} de ${estado.tarjeta.stampsRequired} sellos".takeIf { estado.tarjeta.stampsEnabled }
    EstadoDeSellos.SinRed -> "Sellos: sin conexión"
    EstadoDeSellos.Cargando, EstadoDeSellos.Oculto -> null
}

/**
 * hz:797e1cc9:D2: ¿esta venta puede llevar un premio de sellos? (`CartState.premioAplica` y quien crea la orden). Decide si sale el
 * renglón del carrito y si el aviso que abrió sigue en pantalla (Codex código r1 #1 y #2): una sola regla para los dos.
 * @param yaTieneOrden cuenta de mesa o venta a medio cobrar: el premio se canjea al CREAR la venta.
 * @param emiteVale la estación que emite vales: el vale no lleva premios.
 */
fun ventaAdmitePremio(cart: CartState, yaTieneOrden: Boolean, emiteVale: Boolean): Boolean {
    val sinProducto = !cart.isEmpty && cart.items.none { it.type is CartItemType.ProductItem }
    return !yaTieneOrden && !emiteVale && cart.pendingStampReward == null && !sinProducto && cart.items.none { it.locked }
}

/**
 * hz:797e1cc9:D2: «🎁 1 premio por cobrar» bajo el nombre de la clienta; null = no tiene. Sólo cuenta: el premio se lee al tocarlo
 * (`WalletScanRepository.leerPorCliente`).
 * @param premios el último conteo confirmado de ESA clienta ([CustomerStampsViewModel.premiosPorCobrar]).
 */
fun textoDePremiosPorCobrar(premios: Int): String? = when {
    premios <= 0 -> null
    premios == 1 -> "🎁 1 premio por cobrar"
    else -> "🎁 $premios premios por cobrar"
}

@HiltViewModel
class CustomerStampsViewModel @Inject constructor(
    private val repo: SellosRepository,
    private val roles: RoleManager,
    private val coordinador: ManagerOverrideCoordinator? = null,
    private val ajustes: TpvSettingsRepository? = null,
    private val secureStorage: SecureStorage? = null,
) : ViewModel() {
    /** hz:a3cf9914:D28: la ÚNICA espera del PIN (al abrir con candado o al renovarlo en «Guardar»). Cerrar la cancela. */
    private var espera: Job? = null

    /** Reloj monotónico del token de la apertura (las pruebas lo adelantan). */
    internal var reloj: () -> Long = System::nanoTime

    /** La generación de la sesión: el mismo contador con que sale cada petición (`SecureStorage.selloYAccess`). */
    private val generacion: () -> Long = { secureStorage?.generacion ?: 0L }

    private val _estado = MutableStateFlow<EstadoDeSellos>(EstadoDeSellos.Cargando)
    val estado: StateFlow<EstadoDeSellos> = _estado.asStateFlow()

    private val _premiosPorCobrar = MutableStateFlow(0)
    /**
     * hz:797e1cc9:D2: cuántos premios tiene sin cobrar según la última lectura que SÍ contestó, de este cliente. Sin red o con el servidor
     * caído (502-504, 500) se queda: el renglón del carrito sigue ahí y al tocarlo dice por qué; lo que se aplica siempre se lee de nuevo.
     */
    val premiosPorCobrar: StateFlow<Int> = _premiosPorCobrar.asStateFlow()

    /** Último desenlace de un ajuste (la pantalla lo pinta y lo acusa con [limpiarResultado]). */
    private val _resultado = MutableStateFlow<ResultadoDeAjuste?>(null)
    val resultado: StateFlow<ResultadoDeAjuste?> = _resultado.asStateFlow()

    fun limpiarResultado() { _resultado.value = null }

    private val _guardando = MutableStateFlow(false)
    /**
     * La apertura vigente tiene su POST en vuelo: Guardar queda deshabilitado (un segundo toque recibiría un falso
     * STAMPS_CHANGED). Es de la apertura: abrir otra lo limpia y el `finally` de una anterior no lo toca.
     */
    val guardando: StateFlow<Boolean> = _guardando.asStateFlow()

    private var clienteActual: String? = null
    private var jobDeCarga: Job? = null
    private var enElCarrito = false

    /** @param enElCarrito el de «Cobrar»: también los premios ya ganados de un programa apagado ([premiosPorCobrar]). */
    fun cargar(customerId: String, enElCarrito: Boolean = false) {
        this.enElCarrito = enElCarrito
        if (clienteActual != customerId) {
            clienteActual = customerId
            _estado.value = EstadoDeSellos.Cargando
            _premiosPorCobrar.value = 0
            _resultado.value = null
            _ajusteAbierto.value = null // una apertura es de UN cliente
        }
        jobDeCarga?.cancel()
        jobDeCarga = viewModelScope.launch { recargar(customerId) }
    }

    /** El carrito soltó al cliente: si lo vuelven a elegir se lee de cero, sin enseñar los sellos de antes de su venta. */
    fun olvidarCliente() {
        clienteActual = null
        _estado.value = EstadoDeSellos.Cargando
        _premiosPorCobrar.value = 0
    }

    /** hz:797e1cc9:D2: el total que acaba de contestar la lectura de su premio: el renglón lo dice ya, sin otra consulta que pueda fallar. */
    fun premiosLeidos(customerId: String, total: Int) {
        if (customerId != clienteActual) return
        lecturasDePremio++
        _premiosPorCobrar.value = total
    }
    private var lecturasDePremio = 0

    private suspend fun recargar(customerId: String) {
        val lecturasAlPedir = lecturasDePremio
        val r = repo.obtener(customerId, aunqueApagado = enElCarrito)
        if (customerId != clienteActual) return // respuesta tardía de otro cliente
        // Si su premio se leyó mientras tanto, aquel total es más nuevo: éste no lo pisa (D2, Codex código r3 #3).
        if (lecturasAlPedir == lecturasDePremio) r.onSuccess { _premiosPorCobrar.value = it?.pendingRewards ?: 0 }
        _estado.value = r.fold(
            onSuccess = { t ->
                if (t == null) {
                    EstadoDeSellos.Oculto
                } else {
                    val puede = roles.canAdjustLoyalty
                    EstadoDeSellos.Listo(t, puede, ajusteConPin = !puede && ajustes?.managerPinOverrideEnabled?.value == true)
                }
            },
            onFailure = { if (it is IOException) EstadoDeSellos.SinRed else EstadoDeSellos.Oculto },
        )
    }

    private val _ajusteAbierto = MutableStateFlow<AjusteAbierto?>(null)
    /**
     * 🔴 La apertura vigente del diálogo (null = cerrado). Es la ÚNICA fuente del cliente y de la foto que se mandan: una
     * recarga, cambiar de cliente o la respuesta de una apertura anterior no la cambian.
     */
    val ajusteAbierto: StateFlow<AjusteAbierto?> = _ajusteAbierto.asStateFlow()
    private var ultimaApertura = 0L
    /** La apertura dueña del «guardando»: un `finally` de otra no lo libera. */
    private var guardandoDe: Long? = null

    /**
     * Captura la tarjeta de la lectura vigente con una identidad nueva. Sin lectura `Listo`, no abre. Con candado
     * (hz:a3cf9914:D28) primero pide el PIN; el diálogo sólo se abre con él y si el cliente y la lectura siguen siendo los mismos.
     */
    fun abrirAjuste() {
        val cliente = clienteActual ?: return
        val e = _estado.value as? EstadoDeSellos.Listo ?: return
        if (e.ajusteConPin) {
            // El dueño pudo apagar «PIN de gerente» con la ficha abierta: el SERVIDOR rechazaría cualquier PIN. Sin teclado ni candado.
            if (ajustes?.managerPinOverrideEnabled?.value != true) {
                _estado.value = e.copy(ajusteConPin = false)
                return
            }
            val c = coordinador ?: return
            if (espera?.isActive == true) return // dos toques: un teclado
            _resultado.value = null
            espera = viewModelScope.launch {
                val autorizacion = pedirAutorizacion(c, generacion, SellosRepository.PERMISO, ahoraNanos = { reloj() }) ?: return@launch
                if (clienteActual == cliente && _estado.value == e) abrir(cliente, e.tarjeta, autorizacion)
            }
            return
        }
        _resultado.value = null // abrir es un acto nuevo del usuario: el aviso anterior ya cumplió
        abrir(cliente, e.tarjeta, null)
    }

    private fun abrir(cliente: String, foto: TarjetaDeSellos, autorizacion: AutorizacionDeApertura?) {
        guardandoDe = null
        _guardando.value = false
        _ajusteAbierto.value = AjusteAbierto(++ultimaApertura, cliente, foto, autorizacion)
    }

    /** Cierra la apertura y retira su teclado si estaba a la vista. Primero la apertura: quien espera ve que ya se cerró. */
    fun cerrarAjuste() {
        _ajusteAbierto.value = null
        espera?.cancel()
        espera = null
    }

    /**
     * La X, «atrás» o tocar fuera. hz:95925cb6:D3: mientras guarda no cierra (a lo más, el plazo de la petición): sin ver el desenlace,
     * una tarjeta completada se ve en 0 y la repetirían, con otro premio.
     */
    fun descartarAjuste() {
        if (_guardando.value) return
        cerrarAjuste()
        limpiarResultado()
    }

    /** Manda [total] para la foto de la apertura vigente. Su desenlace sólo toca esa apertura. */
    fun guardarAjuste(total: Int, motivo: String) {
        val a = _ajusteAbierto.value ?: return
        if (a.customerId != clienteActual) return // la apertura es de otro cliente
        if (_guardando.value) return
        val autorizacion = a.autorizacion
        if (autorizacion != null && espera?.isActive == true) return
        guardandoDe = a.id
        _guardando.value = true
        _resultado.value = null // W4: reintentar es un acto nuevo; el aviso anterior (p. ej. «Sin conexión») ya cumplió
        viewModelScope.launch {
            try {
                val r = if (autorizacion == null) {
                    repo.ajustar(a.customerId, total, motivo, a.foto)
                } else {
                    ajustarConCandado(a, autorizacion, total, motivo) ?: return@launch
                }
                val terminal = r is ResultadoDeAjuste.Hecho || r is ResultadoDeAjuste.Cambio || r is ResultadoDeAjuste.Apagado
                if (_ajusteAbierto.value?.id == a.id) {
                    _resultado.value = r
                    // Decidido: Hecho, y también un 409 propio, cierran el diálogo; reabrir es un acto nuevo.
                    if (terminal) _ajusteAbierto.value = null
                }
                // Leer sí puede, aunque la apertura ya no sea la vigente: es la lectura del cliente actual, no el borrador.
                if (terminal && a.customerId == clienteActual) recargar(a.customerId)
            } finally {
                if (guardandoDe == a.id) {
                    guardandoDe = null
                    _guardando.value = false
                }
            }
        }
    }

    /** hz:a3cf9914:D28: «Guardar» con candado ([guardarConCandado]). `null` = la apertura ya se cerró (termina sin aviso). */
    private suspend fun ajustarConCandado(
        a: AjusteAbierto,
        inicial: AutorizacionDeApertura,
        total: Int,
        motivo: String,
    ): ResultadoDeAjuste? = guardarConCandado(
        inicial, coordinador, generacion, ahoraNanos = { reloj() }, scope = viewModelScope, ponerEspera = { espera = it },
        sigueAbierta = { _ajusteAbierto.value?.id == a.id },
        alGastar = { g -> _ajusteAbierto.value?.takeIf { it.id == a.id }?.let { _ajusteAbierto.value = it.copy(autorizacion = g) } },
        pinOtraVez = ResultadoDeAjuste.PinOtraVez,
    ) { repo.ajustar(a.customerId, total, motivo, a.foto, it) }
        ?.let { if (it == ResultadoDeAjuste.PinOtraVez) ResultadoDeAjuste.SinAutorizar else it }
}
