package com.avoqado.pos.payment.data

import android.util.Log
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.PasadaConSello
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.payment.domain.ChargeStatusProbe
import com.avoqado.pos.payment.domain.CardChargeDecision
import com.avoqado.pos.payment.domain.DesenlaceDeCancelacion
import com.avoqado.pos.payment.domain.PasoTrasBorrar
import com.avoqado.pos.payment.domain.ResultadoDeCancelarOrden
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** El transporte de la cancelación durable. Inyectable para poder probar el ORDEN sin red. */
interface CancelacionDeCobroTransport {
    suspend fun pedirCancelacion(venueId: String, terminalId: String, requestId: String): RespuestaDeCancelacion
    suspend fun consultarEstado(venueId: String, requestId: String): ConsultaDeEstado
    suspend fun cancelarOrden(venueId: String, orderId: String): ResultadoDeCancelarOrden

    /** hz:ca384958:D3: cierra la llave del alta si su venta no nació, o devuelve su folio. Sin respuesta ⇒ [CierreDeLlave.NoSeSabe]. */
    suspend fun cerrarLlaveDelAlta(venueId: String, llave: String): CierreDeLlave

    /** Suelta la llave durable del cobro SÓLO si es la de esta solicitud. */
    suspend fun soltarLlaveSiEs(requestId: String)

    /**
     * Deja un cobro PROBADO (el servidor lo registró) en la lista durable para que la próxima venta lo muestre, aunque
     * el cajero lo hubiera declarado «no se cobró»: el dinero manda sobre la declaración. Sólo para [DesenlaceDeCancelacion.SeCobro].
     * @return `false` si no se pudo dejar ahora: la intención se conserva y se reintenta.
     */
    suspend fun entregarCobro(requestId: String, paymentId: String?): Boolean
}

/** Lo que la pantalla necesita saber de una cancelación. */
sealed class EstadoDeCancelacion {
    data object EnCurso : EstadoDeCancelacion()

    /** No consta el desenlace del cobro: la intención sigue viva y se vuelve a preguntar sola. */
    data class Pendiente(val sinRed: Boolean, val terminalLibre: Boolean = false) : EstadoDeCancelacion()

    /** Consta que no se cobró; falta cancelar la orden, que sigue en cola. */
    data class NoSeCobroOrdenPendiente(val sinRed: Boolean) : EstadoDeCancelacion()

    /**
     * No se cobró y no queda nada por hacer. D9 (hz:cf6cbc51:D9): [ordenAnulada] es la orden que ESTA cancelación borró en el
     * SERVIDOR (o que ya no existía); null si no borró ninguna (mesa, split, o la cuenta ya tenía dinero).
     * D1 (hz:34b8fc6d:D1): [ventaConservada] — la terminal aceptó el cancel y la orden NO se borró: queda para reintentar.
     */
    data class Cerrada(val ordenAnulada: String? = null, val ventaConservada: Boolean = false) : EstadoDeCancelacion()

    /** La terminal sí cobró: la venta queda pagada y la orden NO se borra. */
    data class SeCobro(val paymentId: String?) : EstadoDeCancelacion()
}

/**
 * Reproduce las cancelaciones de cobro hasta que consten, aunque la pantalla muera.
 *
 * 🔴 **El borrado de la orden es BARRERA**: cancel → desenlace acreditado → DELETE, en ese orden y
 * nunca en paralelo. El defecto que lo origina (producción, 11-sep-2026) mandaba el cancel y el
 * DELETE a la vez: cuando el DELETE llegaba primero, el servidor contestaba 409
 * `ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE`, se mostraba un toast genérico y la orden quedaba
 * huérfana — nadie volvía a intentarlo.
 *
 * Vive fuera del ViewModel (scope propio) por la misma razón que la llave durable del cobro: el
 * cajero se va de la pantalla, la app muere, el proceso se reinicia, y la cancelación tiene que
 * seguir su camino.
 */
@Singleton
class CancelacionDeCobroCoordinator internal constructor(
    private val store: CancelacionesDeCobroStore,
    private val transporte: CancelacionDeCobroTransport,
    private val conectado: StateFlow<Boolean>,
    private val servidorAlcanzable: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val reloj: () -> Long = { System.currentTimeMillis() },
    private val esperasDeSondeo: List<Long> = listOf(1_000L, 2_000L),
    private val tickMs: Long = 30_000L,
    private val saldoPendiente: (String, String) -> Boolean = { _, _ -> false },
    /** hz:7f6c365e:D1: las sesiones de esta caja. Hilt y Guice siempre la pasan; null sólo en las pruebas que no tratan de ellas. */
    private val sesiones: com.avoqado.pos.core.data.local.SecureStorage? = null,
) {
    @Inject
    constructor(
        store: CancelacionesDeCobroStore,
        transporte: CancelacionDeCobroTransport,
        connectivityMonitor: ConnectivityMonitor,
        secureStorage: com.avoqado.pos.core.data.local.SecureStorage,
    ) : this(
        store = store,
        transporte = transporte,
        conectado = connectivityMonitor.isConnected,
        servidorAlcanzable = connectivityMonitor.isServerReachable,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        saldoPendiente = { venue, order -> com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.cuentaTrabada(secureStorage.giftCardRequestsJson, venue, order) },
        sesiones = secureStorage,
    )

    /** D1: ids cuya marca de conservar se apagó en este proceso; una corrida en vuelo con la copia vieja no la revive. */
    private val sinConservar: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        // D1: la marca sólo vale mientras la pantalla que la puso siga viva. Al arrancar no hay nadie que ofrezca
        // «Reintentar tarjeta», así que lo guardado con ella borra como hoy.
        store.todas().filter { it.conservarSiCancelAceptado }.forEach {
            if (!store.actualizar(it.copy(conservarSiCancelAceptado = false))) sinConservar.add(it.id)
        }
    }

    private val _pendientes = MutableStateFlow(store.todas())

    /** Lo que queda por cancelar, para el banner de Cobrar y la hoja de pendientes. */
    val pendientes: StateFlow<List<IntencionDeCancelarCobro>> = _pendientes.asStateFlow()

    /**
     * hz:ca384958:D3 (Codex r10 #1): hay una venta con premio combo cancelándose (su intención `alta:<llave>` sigue aquí). Mientras
     * tanto su premio puede no salir al escanear: la caja lo dice en vez de dejar sólo «Listo».
     */
    fun hayAltaConComboPendiente(): Boolean = _pendientes.value.any { it.id.startsWith("alta:") }

    private val _enCurso = MutableStateFlow<Set<String>>(emptySet())
    val enCurso: StateFlow<Set<String>> = _enCurso.asStateFlow()

    private val _estados = MutableStateFlow<Map<String, EstadoDeCancelacion>>(emptyMap())

    /** Desenlaces ya conocidos EN ESTE PROCESO, para que un resultado tardío no los contradiga. */
    private val desenlaces = ConcurrentHashMap<String, DesenlaceDeCancelacion>()

    private val candados = ConcurrentHashMap<String, Mutex>()
    private val cicloDeVida = Any()
    private var sesion: Job? = null

    fun estado(id: String): Flow<EstadoDeCancelacion?> = _estados.map { it[id] }.distinctUntilChanged()

    fun estadoActual(id: String): EstadoDeCancelacion? = _estados.value[id]

    /** Lo que ya se supo de este cobro. Un resultado tardío del POST no puede contradecirlo. */
    fun desenlaceConocido(requestId: String): DesenlaceDeCancelacion? = desenlaces[requestId]

    /**
     * Guarda la intención en DISCO. Devuelve `false` si no quedó guardada: entonces no sale una
     * sola petición — quien llama tiene que decirlo en pantalla.
     */
    fun registrar(intencion: IntencionDeCancelarCobro): Boolean {
        val nueva = store.leer(intencion.id) == null
        val guardada = store.registrar(intencion)
        if (guardada) refrescarPendientes()
        if (guardada && nueva) {
            // D1: el desenlace publicado de una intención anterior con el mismo id no es el de ésta.
            sinConservar.remove(intencion.id)
            _estados.update { it - intencion.id }
        }
        return guardada
    }

    /**
     * D1 (hz:34b8fc6d:D1): la pantalla que iba a ofrecer «Reintentar tarjeta» se fue: si la terminal acepta el cancel, se borra
     * como hoy. `false` si la intención no existe o el disco no aceptó (la marca igual queda apagada en este proceso).
     */
    fun olvidarConservar(id: String): Boolean {
        val intencion = store.leer(id) ?: return false
        sinConservar.add(id)
        val guardada = store.actualizar(intencion.copy(conservarSiCancelAceptado = false))
        if (guardada) refrescarPendientes()
        return guardada
    }

    /** Corre YA esta intención, sin esperar al reloj. Una sola corrida a la vez por intención. */
    fun procesarAhora(id: String) {
        scope.launch { procesar(id, ignorarEspera = true) }
    }

    /** hz:7f6c365e:D1: el sello de quien está en la pantalla. Se toma al tocar: tras esperar a la red puede haber entrado otra persona. */
    fun selloDeQuienToca(): Long = sesiones?.generacion ?: 0L

    /** Como [procesarAhora], pero lo pide una persona («Volver a consultar», «Cancelar la venta»): sale con SU sesión, no con la de quien canceló. */
    fun procesarPorToque(id: String) {
        val sello = selloDeQuienToca()
        scope.launch { procesar(id, ignorarEspera = true, selloDeQuienToca = sello) }
    }

    /**
     * hz:7f6c365e:D1: ¿todavía va a salir sola alguna cancelación de [staffId]? Entonces su sesión se queda en la caja; nunca frena una salida.
     * El aviso de un cobro que sí pasó ya no manda nada, y una de otra sucursal no la puede terminar esa sesión: cambiar de sucursal no espera
     * a las cancelaciones.
     */
    fun faltaSubirDe(staffId: String): Boolean = _pendientes.value.any {
        it.operadorId == staffId && it.faseActual != FaseDeCancelacion.SE_COBRO && sesiones?.sirveLaDe(staffId, en = it.venueId) != false
    }

    /**
     * D19 (Codex r2 #1): intenciones que DEBEN volver a consultarse aunque una corrida en vuelo se coma el `procesarAhora`, con el sello
     * de quien declaró: la corrida que se lleve la marca sale con la sesión de esa persona.
     */
    private val repreguntar = ConcurrentHashMap<String, Long>()

    /**
     * D19: tras una declaración aceptada por el servidor. Si ya había una corrida en vuelo (con la respuesta de ANTES de declarar), su
     * `procesarAhora` se perdía en el `tryLock` y la venta esperaba al siguiente reloj. Ahora queda anotado y corre al soltar el candado.
     */
    fun procesarTrasDeclarar(id: String, selloDeQuienDeclaro: Long = selloDeQuienToca()) {
        repreguntar[id] = selloDeQuienDeclaro
        procesarAhora(id)
    }

    /** El cobro que la terminal sí hizo ya se aplicó en pantalla: el aviso deja de hacer falta. */
    fun cobroAplicado(id: String) {
        if (store.leer(id) != null) {
            store.quitar(id)
            refrescarPendientes()
        }
    }

    /** Arranca los disparadores: al reconectar (con estabilización) y un reloj de seguridad. */
    fun start() = synchronized(cicloDeVida) {
        if (sesion?.isActive == true) return
        sesion = scope.launch {
            launch {
                var estabaCaido = false
                combine(conectado, servidorAlcanzable) { red, servidor -> red && servidor }
                    .distinctUntilChanged()
                    .collect { disponible ->
                        if (!disponible) {
                            estabaCaido = true
                            return@collect
                        }
                        if (estabaCaido) {
                            estabaCaido = false
                            delay(ESTABILIZACION_MS)
                        }
                        procesarTodas(ignorarEspera = true)
                    }
            }
            launch {
                while (isActive) {
                    delay(tickMs)
                    if (conectado.value && servidorAlcanzable.value) procesarTodas(ignorarEspera = false)
                }
            }
        }
        Unit
    }

    fun stop() = synchronized(cicloDeVida) {
        sesion?.cancel()
        sesion = null
    }

    private suspend fun procesarTodas(ignorarEspera: Boolean) {
        for (intencion in store.todas()) {
            procesar(intencion.id, ignorarEspera)
        }
    }

    /**
     * Una corrida completa de una intención. `internal` para que las pruebas la corran sin relojes.
     *
     * Una sola a la vez por intención (`tryLock`): un «Volver a consultar» encima de una corrida en
     * vuelo no dispara otra — duplicaría el cancel y, peor, el borrado.
     */
    internal suspend fun procesar(id: String, ignorarEspera: Boolean = true, selloDeQuienToca: Long? = null) {
        val candado = candadoDe(id)
        if (!candado.tryLock()) return
        // Esta corrida empieza DESPUÉS de la declaración: ella misma cumple lo anotado. Lo que se anote mientras corre, sigue.
        // Codex r3 #1: si quien se lleva la marca es el reloj, consulta YA aunque su espera no haya vencido; si no, se perdía.
        val deQuienDeclaro = repreguntar.remove(id)
        try {
            var intencion = store.leer(id) ?: return
            if (!ignorarEspera && deQuienDeclaro == null && intencion.proximoIntentoEn > reloj()) return
            marcarEnCurso(id, true)
            publicar(id, EstadoDeCancelacion.EnCurso)
            publicar(id, withContext(conLaSesionDe(intencion, deQuienDeclaro ?: selloDeQuienToca)) { correr(intencion) })
        } finally {
            marcarEnCurso(id, false)
            candado.unlock()
            if (repreguntar.containsKey(id)) procesarAhora(id)
        }
    }

    /**
     * hz:7f6c365e:D1: los tres pasos salen con el MISMO sello, el de quien canceló (founder, 21-nov: si la caja ya no tiene su sesión, el de quien
     * está), aunque entre otra persona a la mitad. Si es de alguien que no está en la pantalla va de fondo: su «no» no le abre una ventana a otro.
     * Con [selloDeQuienToca] lo pidió una persona y sale con el suyo: así la termina quien sí tiene el permiso.
     */
    private fun conLaSesionDe(intencion: IntencionDeCancelarCobro, selloDeQuienToca: Long?): CoroutineContext {
        val caja = sesiones ?: return EmptyCoroutineContext
        if (selloDeQuienToca != null) return PasadaConSello(selloDeQuienToca)
        val sello = PasadaConSello(caja.selloDe(intencion.operadorId, caja.generacion, en = intencion.venueId))
        val deOtraPersona = intencion.operadorId != null && intencion.operadorId != caja.userId
        return if (deOtraPersona) sello + CargaDeFondo.enElContexto else sello
    }

    private suspend fun correr(inicial: IntencionDeCancelarCobro): EstadoDeCancelacion {
        var intencion = inicial
        var estadoDeLaRespuesta: ChargeStatusProbe? = null
        var consultas = 0

        repeat(MAX_PASOS) {
            when (intencion.faseActual) {
                FaseDeCancelacion.PEDIR_CANCEL -> {
                    val requestId = intencion.requestId
                    val terminalId = intencion.terminalId
                    if (requestId == null) {
                        // Nunca hubo cobro: sólo queda la orden que creó el flujo.
                        intencion = avanzar(intencion, FaseDeCancelacion.BORRAR_ORDEN)
                        return@repeat
                    }
                    if (terminalId == null) {
                        // Sin terminal no hay a quién pedirle que se detenga; el estado dirá cuál es.
                        intencion = avanzar(intencion, FaseDeCancelacion.ESPERAR_DESENLACE)
                        return@repeat
                    }
                    val respuesta = transporte.pedirCancelacion(intencion.venueId, terminalId, requestId)
                    if (respuesta.esTransitoria) {
                        return quedarPendiente(intencion, sinRed = respuesta.http == null, motivo = respuesta.mensaje)
                    }
                    estadoDeLaRespuesta = respuesta.estado
                    if (respuesta.estado != null) consultas++
                    intencion = avanzar(intencion, FaseDeCancelacion.ESPERAR_DESENLACE).trasPedirElAlto(respuesta)
                }

                FaseDeCancelacion.ESPERAR_DESENLACE -> {
                    val requestId = intencion.requestId
                        ?: return@repeat run { intencion = avanzar(intencion, FaseDeCancelacion.BORRAR_ORDEN) }
                    val desdeLaRespuesta = estadoDeLaRespuesta
                    estadoDeLaRespuesta = null
                    val sinRed: Boolean
                    val probe: ChargeStatusProbe
                    if (desdeLaRespuesta != null) {
                        probe = desdeLaRespuesta
                        sinRed = false
                    } else {
                        val consulta = transporte.consultarEstado(intencion.venueId, requestId)
                        consultas++
                        probe = consulta.probe
                        sinRed = consulta.sinRespuesta
                    }
                    intencion = completarDesde(intencion, probe)

                    when (val desenlace = CancelacionDeCobro.decidir(probe)) {
                        is DesenlaceDeCancelacion.SeCobro -> {
                            desenlaces[requestId] = desenlace
                            return entregarElCobro(intencion, desenlace.paymentId)
                        }
                        is DesenlaceDeCancelacion.NoSeCobro -> {
                            desenlaces[requestId] = desenlace
                            transporte.soltarLlaveSiEs(requestId)
                            val conservar = intencion.conservarSiCancelAceptado && intencion.id !in sinConservar &&
                                CancelacionDeCobro.canceloLaTerminal(probe)
                            if (conservar) {
                                return cerrar(intencion, ventaConservada = true)
                            } else if (intencion.borrarOrden && intencion.orderId != null) {
                                intencion = avanzar(intencion, FaseDeCancelacion.BORRAR_ORDEN)
                            } else {
                                return cerrar(intencion)
                            }
                        }
                        is DesenlaceDeCancelacion.Pendiente -> {
                            if (sinRed) return quedarPendiente(intencion, sinRed = true)
                            // El cancel pudo llegar ANTES que la fila: mientras siga viva, se reenvía
                            // con el MISMO requestId (el servidor lo trata como la misma intención).
                            if (desenlace.enVuelo && desdeLaRespuesta == null) {
                                intencion.terminalId?.let {
                                    intencion = intencion.trasPedirElAlto(transporte.pedirCancelacion(intencion.venueId, it, requestId))
                                }
                            }
                            val puedeInsistir = (desenlace.enVuelo || desenlace.sinFila) && consultas <= esperasDeSondeo.size
                            if (!puedeInsistir) {
                                return quedarPendiente(intencion, sinRed = false, terminalLibre = CardChargeDecision.terminalLibreVentaEnDuda(probe))
                            }
                            delay(esperasDeSondeo[consultas - 1])
                        }
                    }
                }

                FaseDeCancelacion.BUSCAR_POR_LLAVE -> {
                    val llave = intencion.externalId ?: return cerrar(intencion)
                    when (val cierre = transporte.cerrarLlaveDelAlta(intencion.venueId, llave)) {
                        // La venta no nació y ya no puede nacer con esa llave: nada más que hacer.
                        CierreDeLlave.Cerrada -> return cerrar(intencion)
                        is CierreDeLlave.Existe -> intencion = guardar(
                            intencion.copy(orderId = cierre.orderId, fase = FaseDeCancelacion.BORRAR_ORDEN.name),
                        )
                        CierreDeLlave.NoSeSabe -> return quedarPendiente(intencion, sinRed = !(conectado.value && servidorAlcanzable.value))
                    }
                }

                FaseDeCancelacion.BORRAR_ORDEN -> {
                    val orderId = intencion.orderId
                    if (!intencion.borrarOrden || orderId == null) return cerrar(intencion)
                    if (saldoPendiente(intencion.venueId, orderId)) return quedarPendiente(intencion, sinRed = false,
                        motivo = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.COMPROBANDO_COBRO)
                    val resultado = transporte.cancelarOrden(intencion.venueId, orderId)
                    when (val paso = CancelacionDeCobro.trasBorrar(resultado, intencion.requestId)) {
                        // D9 (Codex r3 #1): sólo el «borrada» explícito del SERVIDOR dice que ESA orden se anuló; un 404 de
                        // «ya no existe» (que pudo contestar un intermediario) cierra igual, pero no suelta el PIN de cuenta.
                        is PasoTrasBorrar.Cerrar -> return cerrar(
                            intencion, ordenAnulada = orderId.takeIf { resultado is ResultadoDeCancelarOrden.Cancelada },
                        )
                        is PasoTrasBorrar.CerrarConDinero -> {
                            Log.w(TAG, "La cuenta ${intencion.orderId} ya tiene dinero: no se cancela (${paso.mensaje})")
                            return cerrar(intencion)
                        }
                        is PasoTrasBorrar.VolverAEsperar -> {
                            intencion = avanzar(intencion, FaseDeCancelacion.ESPERAR_DESENLACE)
                            return quedarPendiente(intencion, sinRed = false, motivo = (resultado as? ResultadoDeCancelarOrden.BloqueadaPorCobro)?.mensaje)
                        }
                        is PasoTrasBorrar.Reintentar -> return quedarPendiente(intencion, sinRed = paso.sinRed, motivo = motivoDe(resultado))
                    }
                }

                FaseDeCancelacion.SE_COBRO -> return entregarElCobro(intencion, intencion.paymentId)
            }
        }
        return quedarPendiente(intencion, sinRed = false)
    }

    /**
     * El cobro sí ocurrió: se entrega a la lista durable, que es lo que hace que la próxima venta
     * lo muestre aunque nadie estuviera mirando. Si no se pudo entregar (el disco no escribió), el
     * aviso se conserva hasta poder entregarlo — nada se descarta en silencio.
     */
    private suspend fun entregarElCobro(intencion: IntencionDeCancelarCobro, paymentId: String?): EstadoDeCancelacion {
        val requestId = intencion.requestId
        if (requestId != null) {
            desenlaces[requestId] = DesenlaceDeCancelacion.SeCobro(paymentId)
            val entregado = transporte.entregarCobro(requestId, paymentId)
            if (!entregado) {
                guardar(
                    intencion.copy(
                        fase = FaseDeCancelacion.SE_COBRO.name,
                        paymentId = paymentId,
                        intentos = intencion.intentos + 1,
                        proximoIntentoEn = reloj() + espera(intencion.intentos + 1),
                        sinRed = false,
                    ),
                )
                return EstadoDeCancelacion.SeCobro(paymentId)
            }
        }
        store.quitar(intencion.id)
        sinConservar.remove(intencion.id)
        refrescarPendientes()
        return EstadoDeCancelacion.SeCobro(paymentId)
    }

    private fun cerrar(
        intencion: IntencionDeCancelarCobro,
        ordenAnulada: String? = null,
        ventaConservada: Boolean = false,
    ): EstadoDeCancelacion {
        store.quitar(intencion.id)
        sinConservar.remove(intencion.id)
        refrescarPendientes()
        return EstadoDeCancelacion.Cerrada(ordenAnulada, ventaConservada)
    }

    private fun quedarPendiente(
        intencion: IntencionDeCancelarCobro,
        sinRed: Boolean,
        motivo: String? = null,
        terminalLibre: Boolean = false,
    ): EstadoDeCancelacion {
        val intentos = intencion.intentos + 1
        guardar(
            intencion.copy(
                intentos = intentos,
                sinRed = sinRed,
                motivo = motivo ?: intencion.motivo,
                terminalLibre = terminalLibre,
                proximoIntentoEn = reloj() + espera(intentos),
            ),
        )
        return if (intencion.faseActual == FaseDeCancelacion.BORRAR_ORDEN) {
            EstadoDeCancelacion.NoSeCobroOrdenPendiente(sinRed)
        } else {
            EstadoDeCancelacion.Pendiente(sinRed, terminalLibre)
        }
    }

    /**
     * hz:7f6c365e:D1: con un 403 la terminal NO recibió el alto. No detiene nada (la consulta puede saber que ya terminó, y se vuelve a mandar
     * mientras el cobro siga vivo): sólo deja dicho en la fila qué permiso falta.
     */
    private fun IntencionDeCancelarCobro.trasPedirElAlto(respuesta: RespuestaDeCancelacion): IntencionDeCancelarCobro =
        copy(motivo = respuesta.mensaje.takeIf { respuesta.http == 403 })

    /** El motivo era por qué no pasaba el paso anterior: al avanzar ya no aplica. */
    private fun avanzar(intencion: IntencionDeCancelarCobro, fase: FaseDeCancelacion): IntencionDeCancelarCobro =
        guardar(intencion.copy(fase = fase.name, motivo = null))

    /** La consulta puede traer datos que la intención no tenía (la orden, la terminal). */
    private fun completarDesde(intencion: IntencionDeCancelarCobro, probe: ChargeStatusProbe): IntencionDeCancelarCobro {
        if (probe !is ChargeStatusProbe.Known) return intencion
        val orderId = intencion.orderId ?: probe.orderId?.takeIf { it.isNotBlank() }
        val terminalId = intencion.terminalId ?: probe.terminalId?.takeIf { it.isNotBlank() }
        if (orderId == intencion.orderId && terminalId == intencion.terminalId) return intencion
        return guardar(intencion.copy(orderId = orderId, terminalId = terminalId))
    }

    /**
     * Guarda el avance y devuelve la intención vigente.
     *
     * Si el disco no acepta, la corrida SIGUE con la copia en memoria: cada paso es idempotente
     * (el cancel se puede repetir, el DELETE de una orden ya cancelada contesta 200), así que
     * avanzar es mejor que dejar la cancelación parada por una escritura perdida.
     */
    private fun guardar(intencion: IntencionDeCancelarCobro): IntencionDeCancelarCobro {
        if (!store.actualizar(intencion)) {
            Log.w(TAG, "No se pudo guardar el avance de la cancelación ${intencion.id}")
        }
        refrescarPendientes()
        return intencion
    }

    private fun motivoDe(resultado: ResultadoDeCancelarOrden): String? = when (resultado) {
        is ResultadoDeCancelarOrden.BloqueadaPorCobro -> resultado.mensaje
        is ResultadoDeCancelarOrden.RechazoDeNegocio -> resultado.mensaje
        else -> null
    }

    private fun refrescarPendientes() {
        _pendientes.value = store.todas()
    }

    private fun publicar(id: String, estado: EstadoDeCancelacion) {
        _estados.update { it + (id to estado) }
    }

    private fun marcarEnCurso(id: String, activo: Boolean) {
        _enCurso.value = if (activo) _enCurso.value + id else _enCurso.value - id
    }

    private fun candadoDe(id: String): Mutex = candados.getOrPut(id) { Mutex() }

    /** Espera creciente entre intentos: insistir cada 30 s a una terminal muda sólo hace ruido. */
    private fun espera(intentos: Int): Long {
        val factor = 1L shl (intentos - 1).coerceIn(0, 10)
        return (ESPERA_BASE_MS * factor).coerceAtMost(ESPERA_MAXIMA_MS)
    }

    private companion object {
        const val TAG = "CancelacionDeCobro"
        const val ESTABILIZACION_MS = 2_000L
        const val ESPERA_BASE_MS = 30_000L
        const val ESPERA_MAXIMA_MS = 300_000L

        /** Tope de pasos por corrida: ninguna cancelación puede girar sin fin. */
        const val MAX_PASOS = 12
    }
}
