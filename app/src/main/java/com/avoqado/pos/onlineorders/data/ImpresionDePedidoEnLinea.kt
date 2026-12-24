package com.avoqado.pos.onlineorders.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.presentation.laComandaSalio
import com.avoqado.pos.onlineorders.domain.ConfirmacionDeComanda
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.estaPagado
import com.avoqado.pos.onlineorders.presentation.formatoPesos
import com.avoqado.pos.onlineorders.presentation.yaEstaListo
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.GuardaDelPrimerByte
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.UNROUTED_STATION_LABEL
import com.avoqado.pos.printing.data.esImpresoraDeLaCaja
import com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO
import com.avoqado.pos.printing.data.model.PrinterConnectionType
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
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
import kotlinx.coroutines.withContext

/** Qué pasó al intentar sacar la comanda de un pedido en línea. */
sealed interface ResultadoImpresion {
    /** Salió el papel (y se avisó al servidor). */
    data object Impresa : ResultadoImpresion

    /**
     * hz:d97109a2:D7: salió en una impresora de cocina de esta caja y no en [faltan].
     * hz:a5bfc2b4:D1: con [enOtraCaja], esas estaciones no tienen impresora aquí: no se confirma, que otra caja la puede tener.
     */
    data class Parcial(val faltan: List<String>, val enOtraCaja: Boolean = false) : ResultadoImpresion

    /**
     * Otro aparato ganó el reclamo, o no se pudo reclamar (sin red, un error, o quien tiene la sesión no puede: 403), o ni se pidió porque ninguna de
     * sus hojas sale aquí ([sacaAlgunaHoja]): este aparato NO imprime.
     * No prueba que el papel haya salido en otro ([ImpresionDePedidoEnLinea.revisarAdelantados]).
     */
    data object OtroAparato : ResultadoImpresion

    /** Este aparato no pudo imprimirla (sin impresora de cocina, o la impresora no respondió). */
    data object NoSalio : ResultadoImpresion

    /** Ya se está imprimiendo ESTE pedido en este aparato. */
    data object YaEnCurso : ResultadoImpresion

    /**
     * Ruling 50 (sólo la comanda de tarjeta de «Nadie», enmendado en la ronda 4, y la de un pedido de salida, hz:a5bfc2b4:D1): esperó su
     * impresora (el turno, el permiso USB, la conexión) hasta que su reclamo tuvo 75 s, y no mandó ni un byte. Se suelta sin descanso: la
     * siguiente vuelta del vigilante la reclama otra vez y el SERVIDOR decide (devuelto = no; si no, repetida con marca).
     */
    data object ReclamoVencido : ResultadoImpresion
}

/**
 * ¿Este aparato puede sacar una comanda? Sí con una impresora de cocina guardada en el aparato, o con una impresora ACTIVA del
 * negocio que esté ligada a una estación ACTIVA (así se marca una impresora de cocina en la configuración; una impresora sin
 * estación es la de recibos y NO cuenta). PURA.
 */
fun hayImpresoraDeCocina(localDeCocina: Boolean, config: PrintConfig): Boolean {
    if (localDeCocina) return true
    val ligadas = config.stations.filter { it.active }.mapNotNull { it.printerId }.toSet()
    return config.printers.any { it.active && it.id in ligadas }
}

/**
 * hz:a5bfc2b4:D1: ni impresora de cocina ni una estación con pantalla: el aviso dice que ya es hora de prepararlo, no que su comanda no salió. Espera lo
 * mismo que los demás: una terminal imprime comandas aunque el panel no tenga ninguna impresora. PURA.
 */
fun sinCocina(localDeCocina: Boolean, config: PrintConfig): Boolean =
    !hayImpresoraDeCocina(localDeCocina, config) && config.stations.none { it.active && it.hasKitchenDisplay }

/**
 * hz:a5bfc2b4:D1: ¿la cocina ve TODO [pedido] en sus pantallas aunque no salga ningún papel? Lo que no tiene estación el SERVIDOR lo pone en
 * todas, y lo de una estación «No lleva comanda» no se prepara. PURA.
 */
fun saleEnPantalla(pedido: OnlineOrder, config: PrintConfig): Boolean {
    val pantallas = config.stations.filter { it.active && it.hasKitchenDisplay }.map { it.id }.toSet()
    return pantallas.isNotEmpty() && PrintRoutingMapper.buildComandas(lineasDeComanda(pedido), config)
        .all { it.stationId == null || it.stationId in pantallas || PrintRoutingMapper.esSinComanda(it.stationId, config) }
}

/**
 * hz:a5bfc2b4:D1: ¿lo de esa estación se espera en papel? No, si «No lleva comanda» o si es «sólo pantalla». A una con impresora se le debe su hoja
 * aunque también tenga pantalla, y a lo que no tiene estación, igual. PURA.
 */
fun llevaPapel(stationId: String?, config: PrintConfig): Boolean =
    !PrintRoutingMapper.esSinComanda(stationId, config) && config.stations.none { it.id == stationId && KitchenDeliveryPolicy.esSoloPantalla(it) }

/**
 * hz:d97109a2:D7: [pedido] salió en una impresora de cocina de esta caja y no en [faltan]. Lo enseña `BannerDeComandaIncompleta`.
 * hz:a5bfc2b4:D1: sin [faltan], la comanda de un pedido de salida que no ha salido en ninguna, lo haya adelantado esta caja o no. Con [sinCocina] el
 * negocio no tiene dónde sacarla: no es una falla, es la hora de prepararlo.
 */
data class ComandaIncompleta(val pedido: OnlineOrder, val sucursal: String, val faltan: List<String>, val sinCocina: Boolean = false)

/**
 * hz:be9ff982:D1: lo que esta caja sabe de uno pagado en línea que esperaba a la clienta: su folio y su nombre, sin productos. Sólo para el aviso:
 * nunca se imprime ni se le pregunta a la pantalla de cocina.
 */
private fun soloSuRenglon(renglon: GuardadoParaCaja, orderId: String) = OnlineOrder(
    orderId = orderId, onlineOrderId = "", orderNumber = renglon.folio, status = OnlineOrderStatus.ACCEPTED, paymentMode = "CARD_ONLINE",
    paymentStatus = "PAID", customerName = renglon.nombre, customerPhone = null, note = null, createdAt = renglon.createdAt ?: Instant.EPOCH,
    acceptDeadlineAt = null, estimatedReadyAt = null, totalCents = renglon.totalCents, remainingCents = 0, needsPrint = false, items = emptyList(),
)

/** Una impresora de cocina guardada en ESTE aparato (USB, Bluetooth o WiFi). */
private fun PrinterService.hayDeCocina() = savedPrinters.value.any { it.isEnabled && it.hasRole(PrinterRole.KITCHEN) }

/**
 * hz:a5bfc2b4:D1: ¿alguna hoja de [pedido] sale en ESTA caja, o ninguna lleva papel? Con la misma impresora que le daría el envío. La integrada se busca
 * sólo si con ella saldría alguna: preguntarla liga el servicio del aparato.
 */
private suspend fun PrinterService.sacaAlgunaHoja(pedido: OnlineOrder, config: PrintConfig): Boolean {
    val hojas = PrintRoutingMapper.buildComandas(lineasDeComanda(pedido), config)
    if (hayDeCocina() || hojas.none { llevaPapel(it.stationId, config) }) return true
    // Una Bluetooth del panel se resuelve en cualquier caja, pero sólo imprime la que la tiene emparejada.
    fun con(integrada: SavedPrinter?) = hojas.any { hoja ->
        ComandaPrinter(this).resolve(hoja, config, "", "", internalPrinter = integrada).savedPrinter
            ?.let { it.connectionType != PrinterConnectionType.BLUETOOTH.value || estaEmparejada(it.address) } == true
    }
    return con(null) || (con(SavedPrinter(name = "", connectionType = "", address = "")) && internalPrinterForRouting() != null)
}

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
 * Los 90 s que vive un reclamo (`PRINT_CLAIM_TTL_MS` del SERVIDOR): mientras tanto no le pide esa comanda a nadie. Más 15 s: la lista que armó con el
 * reclamo vivo llega después de que venció, y su aviso se iba una vuelta entera sin que el papel saliera (medido en la N86, 23-dic).
 */
private const val VIDA_DEL_RECLAMO_MS = 105 * 1000L

/**
 * hz:a5bfc2b4:D1: cuánto se espera a que otra caja saque la comanda desde que ESTA ve que falta (todas leen la lista cada 30 s), y cuánto lleva sin
 * poder leer la lista antes de avisar sin ella: la tablet que despierta tarde saca las suyas, o conecta su WiFi, antes de decir que no salieron.
 */
private const val ESPERA_A_OTRA_CAJA_MS = 45 * 1000L

/**
 * hz:a5bfc2b4:D1: cuánto después de su hora lo dice una caja que no la adelantó. No 45 s: una PAX dormida despierta 45 s después de la hora y saca los
 * papeles uno por uno; con un grupo grande, la caja de junto avisaría en falso en cada clase.
 */
private const val ESPERA_TRAS_SU_HORA_MS = 150 * 1000L

/** Las 2 h que el SERVIDOR pide la comanda de uno de salida (`NO_LO_RECOGIO_PAPEL_MS`): sin lista, de una más vieja no se dice nada. */
private const val LA_PIDE_DURANTE_MS = 2 * 60 * 60 * 1000L

// ponytail: pasado el tope se olvidan las más viejas; caben varios días de un estudio grande.
private const val TOPE_DE_VIGILADAS = 500

// ponytail: igual; sólo hace falta recordar las de los últimos minutos, mientras el SERVIDOR las puede volver a pedir.
private const val TOPE_DE_LAS_QUE_SALIERON = 200

/**
 * Task A4: la comanda de un pedido en línea sale UNA vez, en UN aparato.
 *
 * - Sólo reclama (`reclamarComanda`) si ESTE aparato tiene al menos una impresora de cocina: así S4 no detiene la entrega por
 *   hora de quien no imprime. Cualquier `false` del reclamo (perdido, sin red, 5xx) = no imprimir: el TTL de 90 s del
 *   servidor decide quién la saca. hz:a5bfc2b4:D1: la que el SERVIDOR pide solo, además, sólo si alguna de sus hojas sale aquí.
 * - `confirmPrint` SÓLO si la comanda salió de verdad ([laComandaSalio]); si no, no se confirma y a los 90 s otro aparato la
 *   saca. Límite aceptado (R20): si una estación imprimió y otra falló, a los 90 s se reimprime el pedido completo.
 * - hz:a5bfc2b4:D1: una estación sin impresora en esta caja no es una falla. Si no lleva papel ([llevaPapel]), la comanda salió completa; pero sin UNA
 *   hoja sólo se confirma la que el SERVIDOR pide solo ([laPideElServidor]): a uno de «Mi equipo» ya pagado, `printedAt` lo entregaría solo a su hora.
 *   Si sí lleva y lo demás salió, no se confirma (otra caja la puede tener), pero ESTA ya no la vuelve a sacar sola: su hoja sale una vez. En memoria.
 * - hz:a5bfc2b4:D1: lo que ya salió completo aquí no se vuelve a imprimir solo. Si su confirmación se quedó sin respuesta se repite en cada
 *   vuelta del vigilante ([confirmarLoQueYaSalio]), y si el SERVIDOR la vuelve a pedir se reclama y se confirma sin papel. En memoria: si la
 *   app se reinicia entre el papel y la confirmación, u otra caja la reclama antes, sale otra con «POSIBLE REPETIDA» (límite aceptado).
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
    /** Permisos 4e-1 (hz:1c2e2347:D7): quién está en la sesión ahora (el mismo id que la caché de PIN de la pantalla). */
    private val personaEnSesion: () -> String? = { null },
    /** hz:a5bfc2b4:D1: la cocina ya lo tiene enfrente ([saleEnPantalla]): no hace falta decir que no salió su papel. */
    private val enPantalla: (OnlineOrder) -> Boolean = { false },
    /** hz:a5bfc2b4:D1: las estaciones de ahora: qué lleva papel ([llevaPapel]) y cómo se llama la que faltó. */
    private val config: () -> PrintConfig = { PrintConfig() },
    /** hz:a5bfc2b4:D1: [sinCocina] con lo de ahora. Sólo se cree con una configuración que bajó bien del SERVIDOR ([sinComandas]). */
    private val sinCocina: () -> Boolean = { false },
    /** hz:a5bfc2b4:D1: [sacaAlgunaHoja] con lo de ahora. */
    private val saleAqui: suspend (OnlineOrder) -> Boolean = { true },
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
        hayImpresoraDeCocina = { hayImpresoraDeCocina(printerService.hayDeCocina(), printConfigRepository.getCurrentConfig()) },
        sinCocina = { sinCocina(printerService.hayDeCocina(), printConfigRepository.getCurrentConfig()) },
        saleAqui = { printerService.sacaAlgunaHoja(it, printConfigRepository.getCurrentConfig()) },
        venueId = { secureStorage.venueId },
        personaEnSesion = { secureStorage.userId },
        enPantalla = { saleEnPantalla(it, printConfigRepository.getCurrentConfig()) },
        config = { printConfigRepository.getCurrentConfig() },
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

    /** «Entendido» (o su comanda por fin salió aquí): quita SÓLO el aviso de ese pedido; si es de salida, ya no se vuelve a decir. */
    @Synchronized
    fun entendido(orderId: String) {
        vigiladas[orderId]?.entendida = true
        llegaronAqui.remove(orderId)
        _incompletas.update { lista -> lista.filterNot { it.pedido.orderId == orderId } }
    }

    /** ¿Ese aviso es de la sucursal de ahora? La franja pregunta al pintar: uno de la anterior que llega tarde no se ve. */
    fun esDeAqui(aviso: ComandaIncompleta): Boolean = aviso.sucursal == venueId()

    /** Cambió la sucursal (o ya no hay): los avisos de las demás se van y sus comandas ya no se vigilan. */
    @Synchronized
    fun retirarAvisosDeOtrasSucursales(sucursal: String?) {
        vigiladas.values.removeAll { it.aviso.sucursal != sucursal }
        llegaronAqui.values.removeAll { it.aviso.sucursal != sucursal }
        _incompletas.update { lista -> lista.filter { it.sucursal == sucursal } }
    }

    /**
     * hz:a5bfc2b4:D1: un pedido de salida ya pagado, con el [aviso] que le toca si su comanda no sale. A su hora nadie está cobrando: lo dice toda caja
     * prendida, no sólo la que lo cobró o lo adelantó. Las horas, del reloj monotónico; todo se toca con el candado de [entendido].
     */
    private class Vigilada(var aviso: ComandaIncompleta) {
        /** Se tocó «Preparar ya» en esta caja. */
        var adelantadaAqui = false

        /** Cuándo debió salir: su hora (la del SERVIDOR) o, si esta caja no la vio esperando, la primera vez que la vio por imprimir. */
        var debioSalir: Long? = null

        /** Está por pagar: cuándo saldría su comanda. Sólo cuenta si esta caja ya la cobró y el SERVIDOR no lo sabe ([revisarSinLista]). */
        var siSeCobraAqui: Long? = null

        /** La primera vez que el SERVIDOR pidió su comanda. */
        var pedidaDesde: Long? = null

        /** Cuándo la reclamó esta caja: mientras viva ese reclamo el SERVIDOR no la pide, y eso no quiere decir que haya salido. */
        var reclamadaEn: Long? = null

        /** Si ya no se puede leer otra lista, no consta que haya salido: la última la trae esperando su hora o por imprimir. */
        var falta = false

        /** Ya no hay nada que decir: «Entendido», su papel salió aquí o alguien la marcó «Listo». */
        var entendida = false

        /** Su hoja ya salió aquí y falta la de una estación sin impresora en esta caja: con qué se avisa. Esta caja ya no la saca sola. */
        var aMedias: ComandaIncompleta? = null
    }

    private val vigiladas = object : LinkedHashMap<String, Vigilada>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Vigilada>?) = size > TOPE_DE_VIGILADAS
    }

    /** Se queda con la última salida que se le vio: el estudio puede mover la clase, y ya suelto el pedido no la trae. */
    private fun vigilar(pedido: OnlineOrder, sucursal: String) =
        vigiladas.getOrPut(pedido.orderId) { Vigilada(ComandaIncompleta(pedido, sucursal, emptyList())) }
            .also { if (pedido.salida != null) it.aviso = it.aviso.copy(pedido = pedido) }

    /** La sucursal cuya configuración ya bajó bien en este proceso: si después se va la red, la del aparato es esa misma. */
    private var configConocidaDe: String? = null

    /**
     * hz:a5bfc2b4:D1: en este negocio no hay dónde sacar comandas ([sinCocina]): se avisa que ya es hora, y esta caja tampoco se duerme. Sin una
     * configuración que haya bajado bien no se sabe: como en cualquier negocio.
     */
    @Synchronized
    fun sinComandas(): Boolean {
        val sucursal = venueId() ?: return false
        if (!configSinDescargar()) configConocidaDe = sucursal
        return configConocidaDe == sucursal && sinCocina()
    }

    /** Desde cuándo no se puede leer la lista; null = la última lectura fue buena. */
    private var sinListaDesde: Long? = null

    /**
     * hz:a5bfc2b4:D1: «Preparar ya» lo llama ANTES de mandarlo (la respuesta se puede perder). Si su comanda no sale, esta caja lo dice: ya si la
     * reclamó y su impresora falló ([imprimirSiToca]), y a los [ESPERA_A_OTRA_CAJA_MS] si nadie la saca ([revisarAdelantados]).
     */
    @Synchronized
    fun adelantadoAqui(pedido: OnlineOrder) {
        vigilar(pedido, venueId() ?: return).apply { adelantadaAqui = true; entendida = false }
    }

    /**
     * hz:be9ff982:D1: los pagados en línea que llegaron aquí y cuyo pedido esta caja todavía no tiene ([llegoAqui]), con lo que trae su renglón.
     * ponytail: vive sólo en memoria, como lo de «Preparar ya»: si la app se cierra antes de que salga la comanda, esta caja ya no la vigila (el
     * SERVIDOR la sigue pidiendo). Y el que otra caja imprime antes de que ésta lea la lista deja su id hasta cambiar de sucursal: son unos cuantos al día.
     */
    private val llegaronAqui = mutableMapOf<String, Vigilada>()

    /**
     * hz:be9ff982:D1: «Ya llegó» de uno ya pagado en línea: como [adelantadoAqui], ANTES de mandarlo. Su renglón no trae el pedido, que es lo que se
     * vigila: se apunta su cuenta y se vigila en cuanto lo traen la lista ([anotarSalidas]) o su impresión ([anotarReclamo]).
     */
    @Synchronized
    fun llegoAqui(renglon: GuardadoParaCaja) {
        val orderId = renglon.orderId ?: return
        val sucursal = venueId() ?: return
        // Repite el toque: ya salió aquí, o esta caja ya lo vigila con su pedido.
        if (yaSalioAqui(orderId) || vigiladas[orderId]?.adelantadaAqui == true) return
        llegaronAqui.getOrPut(orderId) { Vigilada(ComandaIncompleta(soloSuRenglon(renglon, orderId), sucursal, emptyList())) }.adelantadaAqui = true
    }

    /**
     * hz:be9ff982:D1: el SERVIDOR contestó que sí: su comanda debe salir desde ahora. Si la red se corta antes de leer la lista que la pide, esta caja
     * lo dice con su puro renglón ([revisarSinLista]). Sin respuesta no se marca: no se sabe si entró, y la pantalla ya pidió tocarlo otra vez.
     */
    @Synchronized
    fun quedoRegistrada(orderId: String) {
        llegaronAqui[orderId]?.run { debioSalir = relojMonotono(); falta = true }
    }

    private fun vigilarSiLlegoAqui(pedido: OnlineOrder, sucursal: String) {
        if (llegaronAqui[pedido.orderId]?.aviso?.sucursal != sucursal) return
        llegaronAqui.remove(pedido.orderId)
        vigilar(pedido, sucursal).adelantadaAqui = true
    }

    /** hz:a5bfc2b4:D1: el SERVIDOR contestó que no lo adelantó: sigue esperando su hora (o a la clienta, hz:be9ff982:D1), como cualquiera. */
    @Synchronized
    fun noSeAdelanto(orderId: String) {
        if (llegaronAqui.remove(orderId) != null) esconder(orderId)
        vigiladas[orderId]?.adelantadaAqui = false
    }

    /**
     * hz:a5bfc2b4:D1: el vigilante, con cada lista buena y con la guardada de un arranque sin red: a qué hora debió salir la comanda de cada pedido de
     * salida; también la de uno por pagar, por si se cobra aquí sin red ([revisarSinLista]), y la de uno pagado en línea que llegó aquí ([llegoAqui]).
     * ponytail: uno que no cabe en la primera página de «Por entregar» (100) y que esta caja nunca vio esperando no se vigila: el SERVIDOR no dice en
     * `comandasPorImprimir` cuáles son de salida.
     */
    @Synchronized
    fun anotarSalidas(lista: ListaPorPagar, sucursal: String?) {
        sinListaDesde = null
        if (sucursal == null) return
        // Cuándo contestó el SERVIDOR, en el reloj de esta caja: el de la copia guardada fue hace rato.
        val leida = relojMonotono() - (lista.guardadoHaceMin ?: 0L) * 60_000L
        val porImprimir = lista.comandasPorImprimir.map { it.orderId }.toSet()
        vigiladas.values.forEach { it.falta = false; it.siSeCobraAqui = null }
        // Ya no la pide: consta que salió. La que se pidió antes de «Ya llegó» lo trae esperando a la clienta: ésa no dice nada.
        val esperan = lista.alLlegar.map { it.orderId }.toSet()
        for ((id, llegada) in llegaronAqui) if (id !in porImprimir && id !in esperan) llegada.falta = false
        if (lista.horaDelServidor != null) for (pedido in lista.porPagar) pedido.salida?.prepararA?.let {
            vigilar(pedido, sucursal).siSeCobraAqui = leida + Duration.between(lista.horaDelServidor, it).toMillis()
        }
        for (pedido in lista.porEntregar) {
            if (pedido.orderId in porImprimir) vigilarSiLlegoAqui(pedido, sucursal)
            val seVigila = pedido.esDeSalida || vigiladas[pedido.orderId]?.adelantadaAqui == true
            val sale = pedido.salida?.sale
            // Sin hora y sin que la pidan: ya salió, la está sacando otra caja o es una devuelta completa.
            if (!seVigila || (sale == null && pedido.orderId !in porImprimir)) continue
            val vigilada = vigilar(pedido, sucursal)
            if (yaEstaListo(pedido)) { vigilada.entendida = true; esconder(pedido.orderId) }
            val hora = lista.horaDelServidor ?: continue
            if (sale != null) {
                vigilada.debioSalir = leida + Duration.between(hora, sale).toMillis()
                vigilada.falta = true
            }
        }
        for (id in porImprimir) vigiladas[id]?.let {
            // La que se adelantó en OTRA caja se soltó antes de su hora.
            it.debioSalir = minOf(it.debioSalir ?: leida, leida)
            // Si la cocina la tiene en su pantalla, le llegó cuando todavía había red.
            it.falta = !enPantalla(it.aviso.pedido)
        }
    }

    /**
     * El vigilante, con cada lectura fresca: [pendientes] = las comandas que el SERVIDOR sigue pidiendo. Así se sabe que nadie sacó la de uno de
     * salida, sea por lo que sea: esta caja no tiene impresora, su sesión no puede reclamar (403) o las demás están apagadas. La que se adelantó aquí
     * se dice a los [ESPERA_A_OTRA_CAJA_MS]; las demás, además, a los [ESPERA_TRAS_SU_HORA_MS] de su hora. Cuando deja de pedirla, el aviso se va solo.
     */
    @Synchronized
    fun revisarAdelantados(pendientes: Set<String>) {
        val ahora = relojMonotono()
        for ((orderId, vigilada) in vigiladas) {
            if (orderId in pendientes) {
                val desde = vigilada.pedidaDesde ?: ahora.also { vigilada.pedidaDesde = it }
                val yaEsHora = vigilada.adelantadaAqui || vigilada.debioSalir.let { it != null && ahora - it >= ESPERA_TRAS_SU_HORA_MS }
                // Con red la pantalla de cocina ya la recibió: el aviso que salió sin red también se va.
                if (enPantalla(vigilada.aviso.pedido)) esconder(orderId)
                // La reclamó otra caja, tampoco le salió, y el SERVIDOR la vuelve a pedir: su aviso regresa.
                else if (vigilada.aMedias != null) avisar(vigilada)
                else if (yaEsHora && ahora - desde >= ESPERA_A_OTRA_CAJA_MS) avisar(vigilada)
            } else if (vigilada.reclamadaEn.let { it == null || ahora - it >= VIDA_DEL_RECLAMO_MS }) {
                esconder(orderId)
            }
        }
        for (orderId in llegaronAqui.keys) if (orderId !in pendientes) esconder(orderId)
    }

    /**
     * hz:a5bfc2b4:D1: no se pudo leer la lista (sin internet, el SERVIDOR caído o un 4xx): se avisan las que ya debieron salir y no consta que hayan
     * salido. Aquí no calla la pantalla de cocina: sin red tampoco la recibió. [cobradasAqui] = las que esa lista trae por pagar y esta caja ya cobró: el
     * SERVIDOR todavía no lo sabe y también esperan. hz:be9ff982:D1: la de uno pagado que llegó aquí no sale a una hora: se dice a los
     * [ESPERA_A_OTRA_CAJA_MS], como con red. Devuelve en cuántos ms le toca a la siguiente (null = a ninguna).
     */
    @Synchronized
    fun revisarSinLista(cobradasAqui: Set<String> = emptySet()): Long? {
        val ahora = relojMonotono()
        val desde = sinListaDesde ?: ahora.also { sinListaDesde = it }
        var siguiente: Long? = null
        for ((orderId, vigilada) in llegaronAqui + vigiladas) {
            val debioSalir = (if (vigilada.falta) vigilada.debioSalir else vigilada.siSeCobraAqui.takeIf { orderId in cobradasAqui }) ?: continue
            if (vigilada.entendida || ahora - debioSalir >= LA_PIDE_DURANTE_MS) continue
            val sinHora = vigilada.adelantadaAqui && vigilada.aviso.pedido.salida == null
            val espera = if (sinHora) ESPERA_A_OTRA_CAJA_MS else ESPERA_TRAS_SU_HORA_MS
            val resta = maxOf(debioSalir + espera, desde + ESPERA_A_OTRA_CAJA_MS) - ahora
            if (resta <= 0) avisar(vigilada) else siguiente = minOf(siguiente ?: resta, resta)
        }
        return siguiente
    }

    /** Esta caja la reclamó. La de uno de salida se vigila desde aquí aunque su lista no la haya traído (otra página, o la abrió la bandeja). */
    @Synchronized
    private fun anotarReclamo(pedido: OnlineOrder, sucursal: String) {
        vigilarSiLlegoAqui(pedido, sucursal)
        val vigilada = if (pedido.esDeSalida) vigilar(pedido, sucursal) else vigiladas[pedido.orderId]
        vigilada?.reclamadaEn = relojMonotono()
    }

    /** Con el candado de [entendido]: un toque en este mismo instante no deja puesto un aviso que ya nadie quita solo. */
    @Synchronized
    private fun avisarQueFalloAqui(orderId: String) {
        vigiladas[orderId]?.let { if (!enPantalla(it.aviso.pedido)) avisar(it) }
    }

    private fun avisar(vigilada: Vigilada) {
        if (vigilada.entendida) return
        val aviso = vigilada.aMedias ?: vigilada.aviso.copy(sinCocina = sinComandas())
        _incompletas.update { lista -> if (lista.any { it.pedido.orderId == aviso.pedido.orderId }) lista else lista + aviso }
    }

    /** El de una impresora de la caja se queda (D7). El de una [Vigilada.aMedias] se va si es de las que el SERVIDOR pide solo: de las demás nunca se sabe. */
    private fun esconder(orderId: String) {
        val aMedias = vigiladas[orderId]?.aMedias?.let { laPideElServidor(it.pedido) } == true
        _incompletas.update { lista -> lista.filterNot { it.pedido.orderId == orderId && (aMedias || it.faltan.isEmpty()) } }
    }

    /** hz:a5bfc2b4:D1: su hoja salió aquí sin la de [falta]. */
    @Synchronized
    private fun anotarAMedias(falta: ComandaIncompleta) {
        vigilar(falta.pedido, falta.sucursal).aMedias = falta
    }

    @Synchronized
    private fun salioAMedias(orderId: String) = vigiladas[orderId]?.aMedias != null

    /** hz:a5bfc2b4:D1: su papel salió completo aquí, en esa [sucursal]. [contestada] = el SERVIDOR ya contestó la confirmación, diga sí o no. */
    private class YaSalio(val sucursal: String) { var contestada = false }

    private val yaSalieron = object : LinkedHashMap<String, YaSalio>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, YaSalio>?) = size > TOPE_DE_LAS_QUE_SALIERON
    }

    @Synchronized
    private fun anotarQueSalio(orderId: String, sucursal: String) { yaSalieron[orderId] = YaSalio(sucursal) }

    @Synchronized
    private fun anotarRespuesta(orderId: String, contestada: Boolean) { yaSalieron[orderId]?.contestada = contestada }

    @Synchronized
    private fun yaSalioAqui(orderId: String) = orderId in yaSalieron

    @Synchronized
    private fun sinRespuesta(sucursal: String) = yaSalieron.filterValues { it.sucursal == sucursal && !it.contestada }.keys.toList()

    /**
     * hz:a5bfc2b4:D1: el vigilante, en cada vuelta y ANTES de leer la lista: confirma otra vez lo que ya salió aquí y no tuvo respuesta, sólo lo de
     * la sucursal de ahora. Al primero sin respuesta deja los demás para la siguiente vuelta: con el SERVIDOR colgado se espera una sola vez.
     */
    suspend fun confirmarLoQueYaSalio(deviceId: String) {
        val sucursal = venueId() ?: return
        for (orderId in sinRespuesta(sucursal)) {
            if (orderId in enCurso) continue // su propia confirmación va en camino
            if (venueId() != sucursal || !confirmar(orderId, deviceId)) return
        }
    }

    /** orderId -> cuándo (reloj) falló aquí por última vez. En memoria: reiniciar la app lo olvida, que es lo seguro. */
    private val fallosRecientes = ConcurrentHashMap<String, Long>()

    /**
     * Permisos 4e-1 (hz:1c2e2347:D7): orderId -> (persona, token) del PIN del gerente con que se aceptó el pedido. Sólo en memoria y una
     * por proceso. Sirve para reclamar y confirmar ESA comanda sólo mientras siga en la sesión la misma persona; con otra, la comanda va
     * sin token (los permisos propios de hoy).
     * ponytail: un token de un pedido que nunca llega a imprimirse aquí (sin impresora de cocina) se queda hasta reiniciar la app;
     * son unos cuantos textos cortos al día. Si un día pesa, se tiran los de más de 15 min.
     */
    private val autorizaciones = ConcurrentHashMap<String, Pair<String, String>>()

    /** «Aceptar» con el PIN del gerente lo llama ANTES de mandar la aceptación: sirve aunque se pierda la respuesta. */
    fun recordarAutorizacionDeComanda(orderId: String, persona: String, token: String) {
        autorizaciones[orderId] = persona to token
    }

    suspend fun imprimirSiToca(order: OnlineOrder, deviceId: String): ResultadoImpresion {
        // Sin nada que preparar (ni renglones, o sólo paquetes) no hay comanda que sacar: reclamar sólo retendría el pedido a otro aparato.
        // R2-6: descansa como una que no salió
        // (si no, el vigilante lo volvía a leer en cada sondeo).
        if (lineasDeComanda(order).isEmpty()) {
            descansar(order.orderId)
            return ResultadoImpresion.NoSalio
        }
        val sucursal = venueId() ?: return ResultadoImpresion.NoSalio
        // Su hoja ya salió aquí: reclamarla otra vez se la quitaría a la caja que tiene la impresora que falta.
        if (salioAMedias(order.orderId)) return ResultadoImpresion.OtroAparato
        if (enDescanso(order.orderId)) return ResultadoImpresion.NoSalio
        if (!enCurso.add(order.orderId)) return ResultadoImpresion.YaEnCurso
        return try {
            withContext(NonCancellable) {
                val resultado = run {
                    if (!hayCocinaConfirmada() || venueId() != sucursal) return@run ResultadoImpresion.NoSalio
                    // hz:a5bfc2b4:D1: reclamarla la retendría 90 s a la caja que sí tiene la impresora. Si nadie la saca, se dice a su hora.
                    if (laPideElServidor(order) && !saleAqui(order)) return@run ResultadoImpresion.OtroAparato
                    // Ruling 50: la edad del reclamo se cuenta desde ANTES de pedirlo (lo que tarda la respuesta también se lo come).
                    val pedidoEn = relojMonotono()
                    // Permisos 4e-1 (hz:1c2e2347:D7): el PIN de «Aceptar», sólo si sigue en la sesión quien lo pidió.
                    val conPin = autorizaciones[order.orderId]?.takeIf { it.first == personaEnSesion() }
                    val reclamo = repositorio.reclamarComanda(order.orderId, deviceId, conPin?.second)
                    // Ya no sirve: el siguiente intento va sin él (los permisos de hoy). Sin respuesta o 5xx lo conserva.
                    if (reclamo.pinNoSirve && conPin != null) autorizaciones.remove(order.orderId, conPin)
                    if (!reclamo.reclamado) return@run ResultadoImpresion.OtroAparato
                    anotarReclamo(order, sucursal)
                    if (venueId() != sucursal) return@run ResultadoImpresion.NoSalio
                    if (yaSalioAqui(order.orderId)) {
                        confirmar(order.orderId, deviceId)
                        return@run ResultadoImpresion.Impresa
                    }
                    val permiso = PermisoDelReclamo(pedidoEn, relojMonotono)
                    // Ruling 50 enmendado (el 66 de la TPV): el tope es SÓLO de la comanda que el vigilante vuelve a pedir solo: la de tarjeta
                    // de «Nadie», la de uno en $0 y la de un pedido de salida (hz:a5bfc2b4:D1). Las demás salen aunque tarden, como antes de la ronda 3: sólo
                    // las vuelve a reclamar la bandeja a la vista, y negarlas las volvería «nunca».
                    val conTope = laPideElServidor(order)
                    val guarda = if (conTope) GuardaDelPrimerByte(permiso::puedeEscribir) else EmptyCoroutineContext
                    // Ruling 9: el reclamo se concedió sobre otro que venció sin confirmarse; el papel pudo haber salido ya.
                    val papel = withContext(guarda) {
                        sacarComanda(order, sucursal, marca = TextosPedidosEnLinea.POSIBLE_REPETIDA.takeIf { reclamo.posibleRepetida })
                    }
                    // Esperó su impresora hasta que el reclamo se hizo viejo y no salió ni un byte: se suelta sin confirmar ni descansar.
                    if (permiso.vencioSinEmpezar()) return@run ResultadoImpresion.ReclamoVencido
                    if (papel == ResultadoImpresion.NoSalio) {
                        // hz:a5bfc2b4:D1: con el reclamo de esta caja nadie más la saca en 90 s: la de uno de salida se dice ya.
                        avisarQueFalloAqui(order.orderId)
                        return@run papel
                    }
                    // Sin confirmar: el SERVIDOR la sigue pidiendo para la caja que tenga esa impresora.
                    if (papel is ResultadoImpresion.Parcial && papel.enOtraCaja) {
                        anotarAMedias(ComandaIncompleta(order, sucursal, papel.faltan))
                        return@run papel
                    }
                    // Se anota ANTES de confirmar: si la respuesta se pierde (o cambiaron de sucursal), se vuelve a confirmar, no a imprimir. Una a
                    // medias no se anota: a los 90 s se repite completa (R20).
                    if (papel == ResultadoImpresion.Impresa) anotarQueSalio(order.orderId, sucursal)
                    if (venueId() == sucursal) confirmar(order.orderId, deviceId)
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
     * Permisos 4e-1 (hz:1c2e2347:D7): sin PIN, el `confirmPrint` de hoy. Con PIN, se olvida al quedar confirmada o si ya no sirve; sin
     * respuesta, 5xx u otro aparato lo conservan para el siguiente intento. Usa a la persona de ESTE momento: si cambió a media impresión, va sin
     * el PIN de la anterior (con el token de la nueva, el SERVIDOR lo rechazaría y la comanda podría repetirse) (Codex código r1 #4).
     * Devuelve si el SERVIDOR contestó, diga sí o no.
     */
    private suspend fun confirmar(orderId: String, deviceId: String): Boolean {
        val conPin = autorizaciones[orderId]?.takeIf { it.first == personaEnSesion() }
        val contestada = if (conPin == null) {
            val quedo = repositorio.confirmPrint(orderId, deviceId)
            if (quedo == true) autorizaciones.remove(orderId)
            quedo != null
        } else {
            val como = repositorio.confirmarComanda(orderId, deviceId, conPin.second)
            if (como == ConfirmacionDeComanda.CONFIRMADA || como == ConfirmacionDeComanda.PIN_NO_SIRVE) autorizaciones.remove(orderId, conPin)
            como != ConfirmacionDeComanda.SIN_CONFIRMAR
        }
        anotarRespuesta(orderId, contestada)
        return contestada
    }

    /**
     * D661 (revisión del PR #308, Important #2): ¿vale la pena LEER este pedido del servidor para su comanda? Las mismas puertas que
     * [imprimirSiToca] mira en el aparato antes de reclamar —hay impresora de cocina, el pedido no está en su descanso tras un `NoSalio`
     * y no se está imprimiendo aquí—, sin tocar la red. El vigilante lo pregunta antes de cada lectura.
     */
    suspend fun puedeIntentar(orderId: String): Boolean {
        if (enDescanso(orderId) || orderId in enCurso || salioAMedias(orderId)) return false
        return hayCocinaConfirmada()
    }

    /**
     * Rulings 49 y 80: ¿hay impresora de cocina? Un SÍ vale siempre, también de la copia del aparato (imprimir sin red no espera). Un NO,
     * venga de donde venga, se vuelve a pedir al SERVIDOR a lo más una vez cada [REFRESCO_DE_CONFIG_MS] (una por vuelta): el dueño pudo
     * agregar y ligar la impresora de cocina en el panel a media jornada, y una caja que sólo atiende pedidos en línea nunca refresca sola.
     * La primera vez sólo se le cree sin preguntar al NO de una configuración que este proceso DESCARGÓ del SERVIDOR; el de la copia del
     * aparato o el de nada se pregunta ya. Lo usan las tres puertas: [puedeIntentar] (el vigilante), [imprimirSiToca] («Mi equipo» y la
     * bandeja) y [reimprimir]; y el vigilante, para que el aparato que va a imprimir no se duerma (hz:a5bfc2b4:D1).
     */
    suspend fun hayCocinaConfirmada(): Boolean {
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
        while (esDeAqui(aviso)) {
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
                sacarComanda(order, sucursal, marca = TextosPedidosEnLinea.REIMPRESION, aMano = true)
            }
        } finally {
            enCurso.remove(order.orderId)
        }
    }

    /**
     * `dispatch` nunca lanza ante una impresora caída: devuelve el estado. «No lanzó» NO es «salió». Sin una sola hoja, aunque nada llevara papel, sólo
     * cuenta la que el SERVIDOR pide solo; y [aMano], ni ésa: a quien tocó «Reimprimir» no se le dice que salió.
     */
    private suspend fun sacarComanda(order: OnlineOrder, sucursal: String, marca: String?, aMano: Boolean = false): ResultadoImpresion {
        val encabezado = listOfNotNull(marca?.let { MARCA_NEGRITA_ENCABEZADO + it }) + encabezadoDeComanda(order)
        val estado = try {
            despachar(sucursal, lineasDeComanda(order), order.orderNumber, TextosPedidosEnLinea.PARA_RECOGER, order.orderId, encabezado)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val noSalio = estado as? EstadoDeComanda.NoSalio
        val config = config()
        // hz:a5bfc2b4:D1: ninguna impresora falló y lo que falta son estaciones sin impresora en esta caja: de ésas, las que sí llevan papel.
        val sinImpresora = noSalio?.takeIf { it.trabajo == null && it.saltados.isNotEmpty() }
            ?.saltados?.map { it.stationId }?.filter { llevaPapel(it, config) }
        val bastaSinHoja = !aMano && laPideElServidor(order)
        if (laComandaSalio(estado) || (sinImpresora?.isEmpty() == true && (noSalio?.algoSalio == true || bastaSinHoja))) {
            entendido(order.orderId)
            return ResultadoImpresion.Impresa
        }
        val parcial = when {
            noSalio == null || !noSalio.algoSalio -> return ResultadoImpresion.NoSalio
            sinImpresora != null -> ResultadoImpresion.Parcial(
                sinImpresora.map { PrintRoutingMapper.stationName(it, config) ?: UNROUTED_STATION_LABEL }.distinct(), enOtraCaja = true,
            )
            // Con estaciones, lo parcial sigue sin contar como salida (R20).
            noSalio.trabajo?.planes?.all { plan -> esImpresoraDeLaCaja(plan.stationId) } == true -> ResultadoImpresion.Parcial(noSalio.estaciones)
            else -> return ResultadoImpresion.NoSalio
        }
        // Un aviso por pedido, con lo que dijo la ÚLTIMA impresión (la bandeja dice lo mismo). La hoja de otra caja que la cocina ya ve, no se avisa.
        val aviso = ComandaIncompleta(order, sucursal, parcial.faltan).takeUnless { parcial.enOtraCaja && enPantalla(order) }
        _incompletas.update { lista -> lista.filterNot { it.pedido.orderId == order.orderId } + listOfNotNull(aviso) }
        return parcial
    }
}

/**
 * Ruling 50 enmendado (ronda 4, el 66 de la TPV): la comanda con tope es la de un pedido de tarjeta de «Nadie» (D661: `CARD_ONLINE` sin
 * aceptación; el SERVIDOR lo lista en `comandasPorImprimir` mientras está en su ventana), la saque el vigilante o la bandeja: el vigilante la
 * vuelve a reclamar solo, y es la única con la regla del papel devuelto y la del reclamo repetido. «Mi equipo» y el folio que se cobra en caja
 * no lo llevan, salvo el de salida y el que quedó en $0 (hz:a5bfc2b4:D1), que también salen por `comandasPorImprimir`.
 */
private fun esComandaDeTarjetaEnNadie(order: OnlineOrder) = order.paymentMode == "CARD_ONLINE" && order.requiresAcceptance == false

/** hz:a5bfc2b4:D1: uno de «Nadie» que quedó en $0 (su paquete, un premio o un cupón lo cubrió todo): nadie lo cobra, así que también se pide sola. */
private fun esComandaEnCeroEnNadie(order: OnlineOrder) = order.totalCents == 0L && order.requiresAcceptance == false

/** hz:a5bfc2b4:D1: las que el SERVIDOR lista en `comandasPorImprimir` hasta que alguien las confirma: la de tarjeta o en $0 de «Nadie» y la de salida. */
private fun laPideElServidor(order: OnlineOrder) = esComandaDeTarjetaEnNadie(order) || esComandaEnCeroEnNadie(order) || order.esDeSalida

/**
 * Ruling 50: el permiso de mandar el primer byte de UNA comanda reclamada con tope. Se pregunta justo antes del primer byte de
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

/**
 * Los renglones del pedido como los entiende el ruteo por estación (`productId`/`categoryId` de S3; sin ellos ⇒ estación por defecto).
 * hz:3a184f5b:D7: un paquete de clases no se prepara, no va a la cocina. Se reconoce por su `creditPackId`, nunca por venir sin
 * `productId`: un SERVIDOR viejo tampoco lo manda en un platillo.
 */
fun lineasDeComanda(order: OnlineOrder): List<RoutableItem> = order.items.filter { it.creditPackId == null }.mapIndexed { i, item ->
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
