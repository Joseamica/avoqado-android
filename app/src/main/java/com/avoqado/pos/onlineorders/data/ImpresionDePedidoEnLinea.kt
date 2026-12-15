package com.avoqado.pos.onlineorders.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.presentation.laComandaSalio
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.estaPagado
import com.avoqado.pos.onlineorders.presentation.formatoPesos
import java.time.format.DateTimeFormatter
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.GuardaDelPrimerByte
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.esImpresoraDeLaCaja
import com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.RoutableItem
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.withContext

/** Qué pasó al intentar sacar la comanda de un pedido en línea. */
sealed interface ResultadoImpresion {
    /** Salió el papel (y se avisó al servidor). */
    data object Impresa : ResultadoImpresion

    /** hz:d97109a2:D7: salió en una impresora de cocina de esta caja y no en [faltan]. */
    data class Parcial(val faltan: List<String>) : ResultadoImpresion

    /** Otro aparato ganó el reclamo, o no se pudo reclamar (sin red / error): este aparato NO imprime. */
    data object OtroAparato : ResultadoImpresion

    /** Este aparato no pudo imprimirla (sin impresora de cocina, o la impresora no respondió). */
    data object NoSalio : ResultadoImpresion

    /** Ya se está imprimiendo ESTE pedido en este aparato. */
    data object YaEnCurso : ResultadoImpresion

    /**
     * Ruling 50 (sólo la comanda de tarjeta de «Nadie», enmendado en la ronda 4): esperó su impresora (el turno, el permiso USB, la
     * conexión) hasta que su reclamo tuvo 75 s, y no mandó ni un byte. Se suelta sin descanso: la siguiente vuelta del vigilante la reclama
     * otra vez y el SERVIDOR decide (devuelto = no; si no, repetida con marca).
     */
    data object ReclamoVencido : ResultadoImpresion
}

/**
 * ¿Este aparato puede sacar una comanda? Sí con una impresora de cocina guardada en el aparato, o con una impresora ACTIVA del
 * negocio que esté ligada a una estación ACTIVA (así se marca una impresora de cocina en la configuración; una impresora sin
 * estación es la de recibos y NO cuenta). PURA.
 */
fun hayImpresoraDeCocina(localDeCocina: Boolean, config: com.avoqado.pos.printing.routing.PrintConfig): Boolean {
    if (localDeCocina) return true
    val ligadas = config.stations.filter { it.active }.mapNotNull { it.printerId }.toSet()
    return config.printers.any { it.active && it.id in ligadas }
}

/** hz:d97109a2:D7: [pedido] salió en una impresora de cocina de esta caja y no en [faltan]. Lo enseña `BannerDeComandaIncompleta`. */
data class ComandaIncompleta(val pedido: OnlineOrder, val sucursal: String, val faltan: List<String>)

/** Cada cuánto vuelve a intentar el «Reimprimir» del aviso mientras ese pedido sigue en curso aquí. */
private const val ESPERA_DEL_AVISO_MS = 300L

/** Tras un `NoSalio` este aparato deja pasar este tiempo antes de volver a reclamar el mismo pedido (otro aparato lo toma). */
private const val DESCANSO_TRAS_NO_SALIO_MS = 3 * 60 * 1000L

/** D661 · R2-5 / Rulings 49 y 80: lo más seguido que un «no hay cocina» (de la copia o de una descarga) vuelve a pedir la configuración. */
private const val REFRESCO_DE_CONFIG_MS = 30 * 1000L

/**
 * D661 · Ruling 50: hasta qué edad (reloj monotónico, desde ANTES de pedirlo) un reclamo deja mandar el PRIMER byte: los 90 s de vida del
 * reclamo en el SERVIDOR menos 15 s de margen (red, reloj, la confirmación).
 */
private const val VIGENCIA_UTIL_DEL_RECLAMO_MS = 75 * 1000L

/**
 * Task A4: la comanda de un pedido en línea sale UNA vez, en UN aparato.
 *
 * - Sólo reclama (`reclamarComanda`) si ESTE aparato tiene al menos una impresora de cocina: así S4 no detiene la entrega por
 *   hora de quien no imprime. Cualquier `false` del reclamo (perdido, sin red, 5xx) = no imprimir: el TTL de 90 s del
 *   servidor decide quién la saca.
 * - `confirmPrint` SÓLO si la comanda salió de verdad ([laComandaSalio]); si no, no se confirma y a los 90 s otro aparato la
 *   saca. Límite aceptado (R20): si una estación imprimió y otra falló, a los 90 s se reimprime el pedido completo.
 * - hz:d97109a2:D7: sin estaciones sale una hoja en CADA impresora de cocina de la caja. Si salió en una y falló otra SÍ se confirma, y
 *   queda un aviso ([incompletas]) con el folio y la impresora. 🔴 No se guarda la hoja suelta para mandarla después: el pedido vive en el
 *   SERVIDOR y cualquier caja lo cancela o lo reimprime (dos rondas de Codex, 26 huecos). Se recupera con [reimprimir], el pedido completo.
 * - Ruling 9 (D661): el reclamo es «al menos una vez». Si se concede sobre otro que venció sin confirmarse (`posibleRepetida`), la
 *   comanda dice arriba «POSIBLE REPETIDA: revisa si ya salió» (también en «Mi equipo»: la regla del SERVIDOR es de todo reclamo).
 * - Nunca dos veces a la vez el mismo pedido en este aparato ([ResultadoImpresion.YaEnCurso]); y el trabajo corre en
 *   `NonCancellable`: cerrar la pantalla a media impresión no deja un reclamo colgado sin imprimir.
 */
@Singleton
class ImpresionDePedidoEnLinea internal constructor(
    private val repositorio: OnlineOrdersRepository,
    private val hayImpresoraDeCocina: suspend () -> Boolean,
    private val venueId: () -> String?,
    private val despachar: suspend (venueId: String?, lineas: List<RoutableItem>, folio: String, tipo: String, orderId: String, encabezado: List<String>) -> EstadoDeComanda?,
    private val reloj: () -> Long = System::currentTimeMillis,
    /**
     * Ruling 49: la configuración de impresión en uso NO es una descarga del SERVIDOR de este proceso (es la copia del aparato, o nada):
     * su «no hay impresora de cocina» se pregunta ya. Ruling 80: el de una descarga sólo se cree hasta la siguiente revisión.
     */
    private val configSinDescargar: () -> Boolean = { false },
    /** R2-5: la vuelve a pedir (la de siempre, con tope de espera: `PrintConfigRepository.refreshConTope`). */
    private val refrescarConfig: suspend () -> Unit = {},
    /** Ruling 50: reloj monotónico (ms) para la edad del reclamo; no salta con la hora del aparato. */
    private val relojMonotono: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    @Inject
    constructor(
        repositorio: OnlineOrdersRepository,
        dispatcher: ComandaDispatcher,
        printerService: PrinterService,
        printConfigRepository: PrintConfigRepository,
        secureStorage: SecureStorage,
    ) : this(
        repositorio = repositorio,
        // Una impresora de cocina de ESTE aparato (USB/BT/WiFi guardada) o una activa en la configuración del negocio.
        hayImpresoraDeCocina = {
            hayImpresoraDeCocina(
                localDeCocina = printerService.savedPrinters.value.any { it.isEnabled && it.hasRole(PrinterRole.KITCHEN) },
                config = printConfigRepository.getCurrentConfig(),
            )
        },
        venueId = { secureStorage.venueId },
        configSinDescargar = { secureStorage.venueId?.let { !printConfigRepository.descargadaDelServidor(it) } ?: false },
        refrescarConfig = { secureStorage.venueId?.let { printConfigRepository.refreshConTope(it) } },
        despachar = { venue, lineas, folio, tipo, orderId, encabezado ->
            val config = venue?.let { printConfigRepository.savedConfig(it) }
            if (venue == null || secureStorage.venueId != venue) null else dispatcher.dispatch(
                venueId = venue,
                lines = lineas,
                orderNumber = folio,
                orderType = tipo,
                // Como el KDS: sin reintento largo. Hay aparatos hermanos que la sacan a los 90 s si ésta no pudo.
                maxIntentos = 1,
                orderId = orderId,
                encabezado = encabezado.ifEmpty { null },
                configDeLaRonda = config,
            )
        },
    )

    private val enCurso: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val _incompletas = MutableStateFlow<List<ComandaIncompleta>>(emptyList())

    /** hz:d97109a2:D7: lo que no salió en alguna impresora de cocina, del más viejo al más nuevo. En memoria, como los avisos de reparto. */
    val incompletas: StateFlow<List<ComandaIncompleta>> = _incompletas.asStateFlow()

    /** «Entendido»: quita SÓLO el aviso de ese pedido. */
    fun entendido(orderId: String) = _incompletas.update { lista -> lista.filterNot { it.pedido.orderId == orderId } }

    /**
     * Si ya faltaba en alguna, sólo sigue faltando donde falló las DOS veces: la que imprimió en cualquiera de los intentos ya lo tiene.
     * Devuelve dónde falta de verdad (vacío = ya está en todas). Si la caja ya cambió de sucursal, no se avisa allá.
     */
    private fun anotarIncompleta(nueva: ComandaIncompleta): List<String> {
        val lista = _incompletas.updateAndGet { lista ->
            val antes = lista.firstOrNull { it.pedido.orderId == nueva.pedido.orderId }
            val faltan = antes?.faltan?.filter { it in nueva.faltan } ?: nueva.faltan
            when {
                faltan.isEmpty() || nueva.sucursal != venueId() -> lista.filterNot { it === antes }
                antes == null -> lista + nueva
                else -> lista.map { if (it === antes) nueva.copy(faltan = faltan) else it }
            }
        }
        return lista.firstOrNull { it.pedido.orderId == nueva.pedido.orderId }?.faltan.orEmpty()
    }

    /** Cambió la sucursal (o ya no hay): los avisos de las demás se van. */
    fun retirarAvisosDeOtrasSucursales(sucursal: String?) = _incompletas.update { lista -> lista.filter { it.sucursal == sucursal } }

    /** orderId -> cuándo (reloj) falló aquí por última vez. En memoria: reiniciar la app lo olvida, que es lo seguro. */
    private val fallosRecientes = ConcurrentHashMap<String, Long>()

    suspend fun imprimirSiToca(order: OnlineOrder, deviceId: String): ResultadoImpresion {
        // Sin renglones no hay comanda que sacar: reclamar sólo retendría el pedido a otro aparato. R2-6: descansa como una que no salió
        // (si no, el vigilante lo volvía a leer en cada sondeo).
        if (order.items.isEmpty()) {
            descansar(order.orderId)
            return ResultadoImpresion.NoSalio
        }
        val sucursal = venueId() ?: return ResultadoImpresion.NoSalio
        if (enDescanso(order.orderId)) return ResultadoImpresion.NoSalio
        if (!enCurso.add(order.orderId)) return ResultadoImpresion.YaEnCurso
        return try {
            withContext(NonCancellable) {
                val resultado = run {
                    if (!hayCocinaConfirmada() || venueId() != sucursal) return@run ResultadoImpresion.NoSalio
                    // Ruling 50: la edad del reclamo se cuenta desde ANTES de pedirlo (lo que tarda la respuesta también se lo come).
                    val pedidoEn = relojMonotono()
                    val reclamo = repositorio.reclamarComanda(order.orderId, deviceId)
                    if (!reclamo.reclamado) return@run ResultadoImpresion.OtroAparato
                    if (venueId() != sucursal) return@run ResultadoImpresion.NoSalio
                    val permiso = PermisoDelReclamo(pedidoEn, relojMonotono)
                    // Ruling 50 enmendado (el 66 de la TPV): el tope es SÓLO de la comanda de tarjeta de «Nadie». Las demás salen aunque
                    // tarden, como antes de la ronda 3: sólo las vuelve a reclamar la bandeja a la vista, y negarlas las volvería «nunca».
                    val guarda = if (esComandaDeTarjetaEnNadie(order)) GuardaDelPrimerByte(permiso::puedeEscribir) else EmptyCoroutineContext
                    // Ruling 9: el reclamo se concedió sobre otro que venció sin confirmarse; el papel pudo haber salido ya.
                    val papel = withContext(guarda) {
                        sacarComanda(order, sucursal, marca = TextosPedidosEnLinea.POSIBLE_REPETIDA.takeIf { reclamo.posibleRepetida })
                    }
                    // Esperó su impresora hasta que el reclamo se hizo viejo y no salió ni un byte: se suelta sin confirmar ni descansar.
                    if (permiso.vencioSinEmpezar()) return@run ResultadoImpresion.ReclamoVencido
                    if (papel == ResultadoImpresion.NoSalio) return@run papel
                    // Si la confirmación se pierde, el papel ya salió: a los 90 s otro aparato puede repetirla (límite aceptado, R20).
                    if (venueId() == sucursal) repositorio.confirmPrint(order.orderId, deviceId)
                    papel
                }
                if (resultado == ResultadoImpresion.NoSalio) fallosRecientes[order.orderId] = reloj() else fallosRecientes.remove(order.orderId)
                resultado
            }
        } finally {
            enCurso.remove(order.orderId)
        }
    }

    /**
     * D661 (revisión del PR #308, Important #2): ¿vale la pena LEER este pedido del servidor para su comanda? Las mismas puertas que
     * [imprimirSiToca] mira en el aparato antes de reclamar —hay impresora de cocina, el pedido no está en su descanso tras un `NoSalio`
     * y no se está imprimiendo aquí—, sin tocar la red. El vigilante lo pregunta antes de cada lectura.
     */
    suspend fun puedeIntentar(orderId: String): Boolean {
        if (enDescanso(orderId) || orderId in enCurso) return false
        return hayCocinaConfirmada()
    }

    /**
     * Rulings 49 y 80: ¿hay impresora de cocina? Un SÍ vale siempre, también de la copia del aparato (imprimir sin red no espera). Un NO,
     * venga de donde venga, se vuelve a pedir al SERVIDOR a lo más una vez cada [REFRESCO_DE_CONFIG_MS] (una por vuelta): el dueño pudo
     * agregar y ligar la impresora de cocina en el panel a media jornada, y una caja que sólo atiende pedidos en línea nunca refresca sola.
     * La primera vez sólo se le cree sin preguntar al NO de una configuración que este proceso DESCARGÓ del SERVIDOR; el de la copia del
     * aparato o el de nada se pregunta ya. Lo usan las tres puertas: [puedeIntentar] (el vigilante), [imprimirSiToca] («Mi equipo» y la
     * bandeja) y [reimprimir].
     */
    private suspend fun hayCocinaConfirmada(): Boolean {
        if (hayImpresoraDeCocina()) return true
        // Ruling 94: el vigilante y «Reimprimir» corren en hilos distintos. La revisión se aparta bajo el candado: un intervalo, una descarga.
        // El que espera entra con la revisión del otro ya hecha y vuelve a mirar (si esa descarga trajo cocina, imprime).
        return turnoDeLaRevision.withLock {
            val ultimo = ultimoRefrescoDeConfig
            val ahora = reloj()
            if (ultimo != null && ahora - ultimo < REFRESCO_DE_CONFIG_MS) return@withLock hayImpresoraDeCocina()
            ultimoRefrescoDeConfig = ahora
            if (ultimo == null && !configSinDescargar()) return@withLock false
            refrescarConfig()
            hayImpresoraDeCocina()
        }
    }

    /** R2-5 / Ruling 80: cuándo se revisó por última vez un «no hay cocina» (se pidiera o no la configuración); null = nunca. */
    private var ultimoRefrescoDeConfig: Long? = null

    /** Ruling 94: una revisión de «no hay cocina» a la vez; guarda a [ultimoRefrescoDeConfig]. */
    private val turnoDeLaRevision = Mutex()

    /** R2-6: el vigilante no pudo leer ese pedido: el mismo descanso que una comanda que no salió (no se relee en cada sondeo). */
    fun descansar(orderId: String) {
        fallosRecientes[orderId] = reloj()
    }

    /** Ese pedido falló aquí hace menos de [DESCANSO_TRAS_NO_SALIO_MS] (de paso olvida los descansos ya vencidos). */
    private fun enDescanso(orderId: String): Boolean {
        val ahora = reloj()
        fallosRecientes.entries.removeIf { ahora - it.value >= DESCANSO_TRAS_NO_SALIO_MS }
        return fallosRecientes.containsKey(orderId)
    }

    /**
     * El «Reimprimir» del aviso: el mismo de la bandeja, sólo en la sucursal donde faltó. Si la primera impresión sigue confirmándose con el
     * SERVIDOR (red lenta), espera a que termine en vez de ignorar el toque; si en eso el pedido ya salió completo, no manda otra.
     */
    suspend fun reimprimir(aviso: ComandaIncompleta): ResultadoImpresion {
        while (aviso.sucursal == venueId()) {
            if (_incompletas.value.none { it.pedido.orderId == aviso.pedido.orderId }) return ResultadoImpresion.Impresa
            val resultado = reimprimir(aviso.pedido)
            if (resultado != ResultadoImpresion.YaEnCurso) return resultado
            delay(ESPERA_DEL_AVISO_MS)
        }
        return ResultadoImpresion.NoSalio
    }

    /**
     * «Reimprimir»: la saca en ESTE aparato sin reclamar ni confirmar (no toca el estado de impresión del servidor). Sale en todas sus
     * impresoras de cocina con «REIMPRESIÓN: revisa si ya salió» arriba.
     */
    suspend fun reimprimir(order: OnlineOrder): ResultadoImpresion {
        val sucursal = venueId() ?: return ResultadoImpresion.NoSalio
        if (!enCurso.add(order.orderId)) return ResultadoImpresion.YaEnCurso
        return try {
            withContext(NonCancellable) {
                if (!hayCocinaConfirmada() || venueId() != sucursal) return@withContext ResultadoImpresion.NoSalio
                // Sin reclamo: la pidió una persona, no tiene edad que cuidar (Ruling 50).
                sacarComanda(order, sucursal, marca = TextosPedidosEnLinea.REIMPRESION)
            }
        } finally {
            enCurso.remove(order.orderId)
        }
    }

    /** `dispatch` nunca lanza ante una impresora caída: devuelve el estado. «No lanzó» NO es «salió». */
    private suspend fun sacarComanda(order: OnlineOrder, sucursal: String, marca: String?): ResultadoImpresion {
        val encabezado = listOfNotNull(marca?.let { MARCA_NEGRITA_ENCABEZADO + it }) + encabezadoDeComanda(order)
        val estado = try {
            despachar(sucursal, lineasDeComanda(order), order.orderNumber, TextosPedidosEnLinea.PARA_RECOGER, order.orderId, encabezado)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (laComandaSalio(estado)) {
            entendido(order.orderId)
            return ResultadoImpresion.Impresa
        }
        // Con estaciones, lo parcial sigue sin contar como salida (R20).
        val falto = (estado as? EstadoDeComanda.NoSalio)
            ?.takeIf { it.algoSalio && it.trabajo?.planes?.all { plan -> esImpresoraDeLaCaja(plan.stationId) } == true }
            ?: return ResultadoImpresion.NoSalio
        val faltan = anotarIncompleta(ComandaIncompleta(order, sucursal, falto.estaciones))
        return if (faltan.isEmpty()) ResultadoImpresion.Impresa else ResultadoImpresion.Parcial(faltan)
    }
}

/**
 * Ruling 50 enmendado (ronda 4, el 66 de la TPV): la comanda con tope es la de un pedido de tarjeta de «Nadie» (D661: `CARD_ONLINE` sin
 * aceptación; el SERVIDOR lo lista en `comandasPorImprimir` mientras está en su ventana), la saque el vigilante o la bandeja: el vigilante la
 * vuelve a reclamar solo, y es la única con la regla del papel devuelto y la del reclamo repetido. «Mi equipo» y el folio que se cobra en caja
 * no lo llevan.
 */
private fun esComandaDeTarjetaEnNadie(order: OnlineOrder) = order.paymentMode == "CARD_ONLINE" && order.requiresAcceptance == false

/**
 * Ruling 50: el permiso de mandar el primer byte de UNA comanda de tarjeta de «Nadie» reclamada. Se pregunta justo antes del primer byte de
 * cada impresora, después de su preparación (Ruling 81: `PrinterService` para WiFi y Bluetooth; la USB y la integrada dentro de su
 * transporte). El primer «sí» se queda (ya empezó: termina aunque la siguiente
 * estación tarde; «empezó» es «se concedió», aunque esa impresora falle después); antes de eso, un reclamo de [VIGENCIA_UTIL_DEL_RECLAMO_MS]
 * o más dice que no.
 */
private class PermisoDelReclamo(private val pedidoEn: Long, private val relojMonotono: () -> Long) {
    private var empezo = false
    private var vencio = false

    @Synchronized
    fun puedeEscribir(): Boolean {
        if (empezo) return true
        if (relojMonotono() - pedidoEn >= VIGENCIA_UTIL_DEL_RECLAMO_MS) {
            vencio = true
            return false
        }
        empezo = true
        return true
    }

    @Synchronized
    fun vencioSinEmpezar(): Boolean = vencio && !empezo
}

/** Los renglones del pedido como los entiende el ruteo por estación (`productId`/`categoryId` de S3; sin ellos ⇒ estación por defecto). */
fun lineasDeComanda(order: OnlineOrder): List<RoutableItem> = order.items.mapIndexed { i, item ->
    RoutableItem(
        orderItemId = "${order.orderId}-$i",
        productId = item.productId,
        categoryId = item.categoryId,
        productName = item.name,
        quantity = item.quantity,
        modifiers = item.modifiers.map { if (it.quantity > 1) "${it.quantity} × ${it.name}" else it.name },
        notes = item.note?.takeIf { it.isNotBlank() },
    )
}

private val FORMATO_HORA_COMANDA = DateTimeFormatter.ofPattern("HH:mm")

/**
 * Lo que el mostrador necesita para ENTREGAR el pedido: a nombre de quién, su teléfono, a qué hora estará, cuánto cobrar y la
 * nota del cliente. Las líneas vacías no se imprimen. La hora va en la zona del NEGOCIO; el dinero sale del saldo exacto en centavos.
 */
fun encabezadoDeComanda(order: OnlineOrder): List<String> = listOfNotNull(
    order.customerName?.trim()?.takeIf { it.isNotEmpty() },
    order.customerPhone?.trim()?.takeIf { it.isNotEmpty() },
    order.estimatedReadyAt?.let { TextosPedidosEnLinea.listoALas(VenueTimeZone.at(it).format(FORMATO_HORA_COMANDA)) },
    // Lo que el mostrador no se puede equivocar: la línea del dinero va en negrita.
    MARCA_NEGRITA_ENCABEZADO +
        // Sólo un cargo CAPTURED afirma la tarjeta: la cuenta pudo pagarse por otro camino y la tarjeta se soltó.
        if (order.paymentMode == "CARD_ONLINE" && order.cardChargeStatus == "CAPTURED") TextosPedidosEnLinea.COMANDA_PAGADO_CON_TARJETA
        else if (estaPagado(order)) TextosPedidosEnLinea.PAGADO else TextosPedidosEnLinea.cobrarAlRecoger(formatoPesos(order.remainingCents)),
    order.note?.trim()?.takeIf { it.isNotEmpty() }?.let { TextosPedidosEnLinea.notaDelPedido(it) },
)
