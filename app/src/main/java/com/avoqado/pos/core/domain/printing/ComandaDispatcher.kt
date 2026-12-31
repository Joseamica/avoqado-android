// Disparo de comanda — el mecanismo compartido por los DOS momentos en que una comanda puede salir:
//
//   POST-PAGO  mostrador: se cobra y ENTONCES sale la comanda (PaymentFlowViewModel).
//   PRE-PAGO   vale de área: el área imprime el vale, se queda con el producto y necesita su
//              comanda ANTES de que el cliente pase a la caja (§5.6 del spec
//              docs/superpowers/specs/2026-07-28-vales-por-area-y-bascula-design.md).
//
// Hasta hoy el único disparo pre-pago vivía enterrado en el flujo de MESAS
// (TableOrderViewModel.printRoundComandas). Esta clase saca el mecanismo de ahí para que un vale
// pueda usarlo sin duplicar el ruteo: PrintRoutingMapper.buildComandas y ComandaPrinter.printComandas
// siguen siendo los mismos de siempre, esto sólo es la secuencia que los encadena.
//
// 🔴 LA REGLA QUE MANDA SOBRE TODO LO DEMÁS. Este archivo está en el camino de impresión de
// comandas, y ese camino lo usan TODOS los restaurantes. Un venue SIN el feature `AREA_TICKETS`
// tiene que comportarse EXACTAMENTE igual que antes de que esta clase existiera: las mismas
// llamadas, con los mismos argumentos, en el mismo orden. Por eso [ComandaDispatcher.dispatch] no
// consulta feature flags, ni planes, ni modos de área — es puro mecanismo. La decisión de "¿este
// venue emite vales?" vive en quien emite el vale, jamás aquí: un restaurante que deja de imprimir
// comandas es una cocina que no se entera de los pedidos.
//
// Y por la misma razón NO hay guard de configuración delante de la impresión
// (.claude/rules/offline-first-y-hub-lan.md §4.1a): sin estaciones activas se rutea igual, el motor
// arma un ticket "SIN ESTACIÓN" y ComandaPrinter cae a la impresora KITCHEN local. La ÚNICA
// excepción es [NoStationsFallback.CadaImpresoraDeCocina], y existe para reproducir tal cual lo que el
// mostrador YA hacía — no para dejar de imprimir.
package com.avoqado.pos.core.domain.printing

import android.util.Log
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EntregaKds
import com.avoqado.pos.printing.data.EntregaPorWifi
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.PoliticaDeReintento
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.data.TurnoDeTiempo
import com.avoqado.pos.printing.data.enCadaImpresoraDeCocina
import com.avoqado.pos.printing.data.IMPRESORA_DE_LA_CAJA
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.sin
import com.avoqado.pos.printing.data.trabajo
import com.avoqado.pos.printing.presentation.sinImpresoraDeCocina
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.printing.routing.TicketPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ComandaDispatcher"

/**
 * Qué hacer cuando el venue no tiene NINGUNA estación activa. Los dos flujos que ya existían hacían
 * cosas distintas y las dos son correctas para su caso — por eso es un parámetro explícito y no una
 * decisión escondida adentro del despachador.
 */
sealed interface NoStationsFallback {

    /**
     * Rutear igual (fail-open). El motor mete todo en un plan sin estación y [ComandaPrinter] cae a
     * la impresora con rol KITCHEN. Es lo que hace el flujo de MESAS —incluso sin red— y es el
     * default para cualquier disparo nuevo, vales incluidos.
     */
    data object RouteAnyway : NoStationsFallback

    /**
     * El mostrador: el ticket completo en CADA impresora de cocina que tiene prendido «Imprimir comandas automáticamente», con sus
     * «Copias» y un renglón por renglón del carrito. hz:ffa5d034:D2: es una hoja como las demás (insiste y se guarda); antes tenía un
     * solo intento y, si la impresora no contestaba, no había qué volver a imprimir.
     */
    data object CadaImpresoraDeCocina : NoStationsFallback
}

@Singleton
class ComandaDispatcher @Inject constructor(
    private val printConfigRepository: PrintConfigRepository,
    private val reintentoDeComanda: ReintentoDeComanda,
    private val printerService: PrinterService,
    /**
     * Etapa 3 del KDS (3.4): la cola donde va la marca `FALLBACK_PRINTED` del papel de respaldo. Hilt SIEMPRE la
     * inyecta. ponytail: opcional sólo porque nueve archivos de prueba construyen el despachador con tres argumentos y
     * dos son WIP de otra sesión; sin cola no se marca (la pantalla mostraría esa comanda al volver la red: duplicado,
     * no pérdida).
     */
    private val syncOutbox: SyncOutbox? = null,
    /**
     * Etapa 3 del KDS (3.5): el empuje por WiFi a las pantallas del local. Hilt SIEMPRE la inyecta. ponytail: opcional
     * por lo mismo que `syncOutbox` (11 sitios de prueba con ≤ 4 argumentos, dos con WIP ajeno); sin ella no se empuja
     * y las «sólo pantalla» salen en papel de respaldo, que es el lado seguro.
     */
    private val entregaPorWifi: EntregaPorWifi? = null,
    /**
     * D6 de Flautas (Codex r8 #3): qué estaciones tienen pantalla de cocina HOY según el servidor. Hilt y el inyector de
     * escritorio SIEMPRE la inyectan; sin ella (pruebas viejas) nunca se calla el «No salió», que es el lado seguro.
     */
    private val estadoDePantallas: com.avoqado.pos.kds.data.EstadoDePantallasDeCocina? = null,
    /** hz:ffa5d034:D6: qué se canceló de una comanda atrasada. Hilt SIEMPRE la inyecta; sin ella (pruebas viejas) sale completa. */
    private val loCancelado: com.avoqado.pos.printing.data.LoCancelado? = null,
) {

    /**
     * Etapa 3 del KDS (3.4): el ámbito de los despachos que NO pueden depender de una pantalla. Esta clase es
     * `@Singleton`, así que vive con la app. `Dispatchers.Default` y no `Main`: la impresión ya salta a su hilo, y así
     * las pruebas de JVM no necesitan un `Main` falso. El manejador sólo registra: `dispatch` no lanza por contrato,
     * pero una excepción suelta en este ámbito tumbaría la app.
     */
    @androidx.annotation.VisibleForTesting
    internal var fondo = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "❌ Despacho en fondo falló: ${e.message}", e) },
    )

    /** Una comanda de un despacho en fondo: sus renglones y su encabezado (p. ej. un curso de la ronda). */
    /**
     * [curso] y [etiquetaPantalla] (KDS 3.6): la pantalla de cocina junta los cursos de una ronda en UNA tarjeta, así que
     * no le sirve el «Mesa 8 · Aperitivos» del papel: recibe «Mesa 8» arriba y el tiempo en cada platillo. `null` = lo de
     * siempre ([orderType] para las dos).
     */
    data class Pedido(
        val lines: List<RoutableItem>,
        val orderType: String,
        val curso: String? = null,
        val etiquetaPantalla: String? = null,
        val configCongelada: PrintConfig? = null,
        /** «No lleva comanda»: lo prenden SÓLO las ventas del POS (mostrador por tiempos, rondas de mesa). Ver [dispatch]. */
        val omitirSinComanda: Boolean = false,
        /** Esta comanda se lleva en disco desde antes de su primer intento. `null` = no se guarda sola. */
        val hoja: ComandasPendientesStore.Hoja? = null,
        val sinEstaciones: NoStationsFallback = NoStationsFallback.RouteAnyway,
        /** Líneas extra de la hoja. Ver [dispatch]. */
        val encabezado: List<String>? = null,
        /** hz:15ec4b14:D25: la nota de la cuenta ([LetreroDeCocina.nota]). Va en la hoja, en el papel de respaldo y en la pantalla. */
        val nota: String? = null,
        /** De qué cuenta es esa nota: la hoja que sale tarde la vuelve a leer ([LetreroDeCocina.cuenta]). */
        val cuenta: CuentaDeLaNota? = null,
    ) {
        /** Lo que de verdad lleva la hoja. `null` si no hay nada: sin nota, ni un byte cambia. */
        val lineasDelEncabezado: List<String>? get() = (encabezado.orEmpty() + lineasDeNota(nota)).ifEmpty { null }
    }

    /**
     * El MISMO [dispatch], uno por [Pedido] y EN ORDEN, en el ámbito del despachador. Lo usan las RONDAS de mesa
     * (Task 9): si corriera en el `viewModelScope` de la mesa, el mesero que regresa al plano antes de que la impresora
     * conteste cancelaría el reintento (~1 min) y la comanda que no salió desaparecería sin aviso. Aquí sigue:
     * reintenta, y su [alCambiarEstado] guarda el pendiente y avisa aunque la pantalla ya no exista.
     *
     * Uno detrás de otro: dos cursos a la misma impresora no se pisan la conexión ni salen al revés. Desde hz:d97109a2:D6, primero
     * UN intento de todos y después se insiste con lo que tronó ([TurnoDeTiempo]): una impresora apagada ya no retrasa ~50 s
     * el siguiente curso de las que sí sirven.
     *
     * 🔴 [alCambiarEstado] se llama en `Dispatchers.Default` (el de [fondo]): si el llamador toca Compose o guarda
     * estado que no es thread-safe, tiene que publicar en un `StateFlow` o saltar a `Dispatchers.Main` él mismo.
     */
    fun despacharEnFondo(
        venueId: String?,
        orderNumber: String,
        pedidos: List<Pedido>,
        orderId: String? = null,
        servidorLaTiene: Boolean? = null,
        origenDelFolio: String? = null,
        /** hz:ffa5d034:D2: el recibo y el cajón de esta venta salen primero; la hoja ya quedó en disco mientras se esperan. */
        despuesDe: Job? = null,
        alCambiarEstado: (EstadoDeComanda) -> Unit = {},
    ): Job = fondo.launch {
        val alEmpezar = runCatching { printConfigRepository.getCurrentConfig() }
        val configCongelada = pedidos.firstNotNullOfOrNull { it.configCongelada }
        require(pedidos.all { it.configCongelada == configCongelada }) { "Los tiempos deben conservar el mismo destino de cocina" }
        // La libreta se cierra ANTES de avisar: quien recibe el aviso ya lee lo que de verdad quedó pendiente.
        fun avisar(pedido: Pedido, estado: EstadoDeComanda) =
            alCambiarEstado(if (estado is EstadoDeComanda.Insistiendo) estado else pedido.hoja?.cerrar(estado) ?: estado)
        // El aviso es best-effort: si el propio `alCambiarEstado` truena, no puede tirar los pedidos que faltan.
        fun trono(pedido: Pedido, e: Exception) {
            Log.e(TAG, "❌ Pedido \"${pedido.orderType}\" del despacho en fondo falló: ${e.message}", e)
            val donde = if (pedido.sinEstaciones == NoStationsFallback.RouteAnyway) pedido.orderType else "Cocina"
            runCatching { avisar(pedido, EstadoDeComanda.NoSalio(estaciones = listOf(donde), causa = e.message, orderNumber = orderNumber)) }
        }
        // Codex 3.6 (#4): UNA config para toda la ronda, la misma con que se guardó. El tiempo 1 puede insistir ~1 min y en
        // ese minuto se puede cambiar de sucursal: si cada tiempo releyera la global, el 2 saldría por las impresoras de la
        // otra (y su papel, si no salía, se perdía). La tablet sigue en la sucursal de la ronda. No se detiene el despacho:
        // un tiempo «sólo impresora» no tiene fila en disco, detenerlo sería perderlo.
        // hz:d97109a2:D4 (Codex r7 #6): las estaciones de SU sucursal, aunque la caja ya esté en otra. Si su copia no se deja leer, las
        // que la caja usaba al mandar esta comanda; nunca las de ahora, que ya pueden ser de la otra (hz:ffa5d034:D2, Codex r3 #4).
        val configDeLaRonda = configCongelada ?: try {
            venueId?.let { printConfigRepository.refreshConTope(it) }
            venueId?.let { v ->
                try { printConfigRepository.savedConfig(v) } catch (e: CancellationException) { throw e } catch (_: Exception) { alEmpezar.getOrThrow() }
            } ?: printConfigRepository.getCurrentConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            pedidos.forEach { trono(it, e) }
            return@launch
        }
        // Las estaciones y todo lo que se debe quedan fijos y en disco UNA vez, aquí, antes de esperar al recibo: si la app se cierra en
        // medio, sale de ahí. Volver a decidirlo después de esperar dejaba dos hojas, o ninguna, de la misma venta (Codex r2 a r5). Un
        // cambio que llega mientras sale el recibo cuenta como uno que llegó después de la venta.
        // ponytail: el refresco de arriba (1.5 s como mucho) queda fuera; si la app muere ahí, esa hoja no está.
        // Son dos escrituras: lo de las pantallas va primero, como siempre (Codex r8 #4). Lo que sale se quita de las dos en cuanto sale
        // (hz:ffa5d034:D7).
        val (guardadasAntes, enDisco) = guardarLaRonda(venueId, orderNumber, pedidos, orderId, servidorLaTiene, origenDelFolio, configDeLaRonda)
            ?: (null to emptySet<String>())
        val teniaImpresora = apartarLasHojas(venueId, orderNumber, pedidos, orderId, reparteEnPantalla = servidorLaTiene != null, configDeLaRonda)
        despuesDe?.join()
        if (pedidos.any { it.hoja?.esperarSuTurno() == false }) return@launch // otra más nueva ocupó su lugar (hz:15ec4b14:D25)
        // Codex 3.6 (#1): los tiempos comparten folio y la marca de papel esconde el folio ENTERO en el servidor. El papel de
        // un tiempo no cubre un folio que va en más de un tiempo: si otro tiempo llegó a la pantalla sin papel, la marca lo
        // borraría de la cocina. Esos folios no se marcan (papel Y pantalla: duplicado, nunca pérdida). Sin guardado previo no
        // se sabe qué folios comparten: con más de un tiempo, no se marca ninguno.
        // hz:nube0000:na45839e: por producto la marca no esconde nada, sólo le da su hora al historial: ahí avisa el papel de cualquier tiempo.
        val noMarcar: (String) -> Boolean = when {
            guardadasAntes != null -> guardadasAntes.groupBy { it.mensaje.sourceKey }
                .filterValues { tiempos -> tiempos.size > 1 && tiempos.none { it.mensaje.preparationVersion == 1 } }.keys::contains
            pedidos.size > 1 && pedidos.any { p -> p.lines.any { it.serviceCourse?.preparationVersion != 1 } } -> { _ -> true }
            else -> { _ -> false }
        }
        suspend fun despacharTiempo(pedido: Pedido, turno: TurnoDeTiempo) {
            // I-2 de la revisión (ronda 1): sin esta guarda, un `dispatch` que revienta se llevaba entre pies a
            // TODOS los pedidos que seguían — el `for` moría ahí y el único rastro quedaba en el log del
            // `CoroutineExceptionHandler` de arriba. `dispatch` está documentado como que no lanza, pero
            // `internalPrinterForRouting()` (bind AIDL, fuera del try/catch por plan de `ComandaPrinter`) y el
            // `alCambiarEstado` del propio llamador (que `insistir` invoca directo) sí pueden.
            try {
                val estado = dispatch(
                    venueId = venueId,
                    lines = pedido.lines,
                    orderNumber = orderNumber,
                    orderType = pedido.orderType,
                    orderId = orderId,
                    servidorLaTiene = servidorLaTiene,
                    origenDelFolio = origenDelFolio,
                    alCambiarEstado = { avisar(pedido, it) },
                    configDeLaRonda = configDeLaRonda,
                    noStationsFallback = pedido.sinEstaciones,
                    turno = turno,
                    etiquetaPantalla = pedido.etiquetaPantalla,
                    curso = pedido.curso,
                    noMarcar = noMarcar,
                    omitirSinComanda = pedido.omitirSinComanda,
                    alFaltar = pedido.hoja?.let { it::falta },
                    encabezado = pedido.lineasDelEncabezado,
                    nota = pedido.nota,
                    cuenta = pedido.cuenta,
                    seDebia = teniaImpresora,
                    yaGuardadas = enDisco,
                )
                if (estado == null) pedido.hoja?.cerrar(EstadoDeComanda.Salio) // sus pantallas acusaron: no debe papel
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                trono(pedido, e)
            }
        }
        val ocupadas = mutableSetOf<String>()
        supervisorScope {
            val tiempos = pedidos.map { pedido ->
                val turno = TurnoDeTiempo(ocupadas)
                val tiempo = launch { try { despacharTiempo(pedido, turno) } finally { turno.intentado.complete(Unit) } }
                turno.intentado.await()
                turno to tiempo
            }
            for ((turno, tiempo) in tiempos) {
                turno.adelante.complete(Unit)
                tiempo.join()
            }
        }
        // Ya no hay despacho vivo de este lote: una fila guardada de antemano que su curso no reusó (la config cambió en
        // medio, o el curso tronó antes de empujar) se SUELTA para que el replay la decida — duplicado, nunca pérdida. Las
        // que su curso ya cerró no existen, o ya están sueltas y sin papel: soltarlas no cambia nada.
        guardadasAntes?.let { entregaPorWifi?.soltar(it) }
    }

    /**
     * hz:ffa5d034:D2: las hojas de TODOS los [pedidos] quedan en disco antes del primer intento y sin esperar al recibo ni al cajón. Una
     * estación «sólo pantalla» no entra: su rescate es la fila de su entrega por WiFi ([guardarLaRonda]).
     *
     * @return la caja tenía impresora de cocina, así que toda hoja tenía por dónde salir: si la quitan antes del primer intento, se
     *   sigue debiendo (Codex r3 #1, r5 #2).
     */
    private fun apartarLasHojas(
        venueId: String?,
        orderNumber: String,
        pedidos: List<Pedido>,
        orderId: String?,
        reparteEnPantalla: Boolean,
        config: PrintConfig,
    ): Boolean {
        if (venueId == null) return false
        try {
            if (sinImpresoraDeCocina(printerService.savedPrinters.value, config)) return false // una tienda: no hay comanda que deber
            for (pedido in pedidos) {
                val hoja = pedido.hoja ?: continue
                val (planes, copias) = if (pedido.vaACadaImpresora(config)) {
                    enCadaImpresoraDelMostrador(pedido.lines)
                } else {
                    val conPapel = PrintRoutingMapper.rutear(pedido.lines, config, pedido.omitirSinComanda).plans.conPapel().filterNot { plan ->
                        reparteEnPantalla && config.stations.any { it.id == plan.stationId && KitchenDeliveryPolicy.esSoloPantalla(it) }
                    }
                    enCadaImpresoraDeCocina(conPapel, config, printerService) to emptyMap()
                }
                if (planes.isEmpty()) continue
                hoja.falta(
                    TrabajoPendiente(
                        planes = planes, copiasPendientes = copias, config = config, orderNumber = orderNumber, orderType = pedido.orderType,
                        serverName = null, comboNames = comboNamesDe(pedido.lines), venueId = venueId, orderId = orderId,
                        cuenta = pedido.cuenta,
                    ),
                )
            }
            return printerService.getPrinters(PrinterRole.KITCHEN).isNotEmpty()
        } catch (e: Exception) {
            // Apuntar nunca puede impedir que salga: se vuelve a apuntar antes del primer intento.
            Log.w(TAG, "No se pudieron apartar las hojas de $orderNumber: ${e.message}")
            return false
        }
    }

    private fun Pedido.vaACadaImpresora(config: PrintConfig) = vaACadaImpresora(sinEstaciones, config, lines)

    private fun vaACadaImpresora(sinEstaciones: NoStationsFallback, config: PrintConfig, lines: List<RoutableItem>) =
        sinEstaciones == NoStationsFallback.CadaImpresoraDeCocina && config.stations.none { it.active } &&
            lines.none { it.serviceCourse?.preparationVersion == 1 }

    /** Ver [NoStationsFallback.CadaImpresoraDeCocina]. @return los planes, uno por impresora, y cuántas copias lleva cada una. */
    private fun enCadaImpresoraDelMostrador(lines: List<RoutableItem>): Pair<List<TicketPlan>, Map<String?, Int>> {
        val renglones = lines.map { ConsolidatedLine(it.productName, it.quantity, it.modifiers, it.notes, listOf(it.orderItemId)) }
        val impresoras = printerService.getPrinters(PrinterRole.KITCHEN).filter { it.autoPrintKitchenTickets }
        val planes = impresoras.map { TicketPlan(stationId = IMPRESORA_DE_LA_CAJA + it.id, unrouted = true, lines = renglones) }
        return planes to impresoras.associate { IMPRESORA_DE_LA_CAJA + it.id to it.numberOfCopies }
    }

    /** Los renglones estándar de la preparación por producto no llevan papel: los prepara la pantalla. */
    private fun List<TicketPlan>.conPapel() = map {
        it.copy(lines = it.lines.filterNot { line -> line.serviceCourse?.preparationVersion == 1 && line.serviceCourse.kind == "STANDARD" })
    }.filter { it.lines.isNotEmpty() }

    /**
     * Revisión final de la 3.5 (I3): los cursos de una ronda comparten folio y salen uno tras otro. Las entregas de TODOS
     * quedan en disco ANTES de que el primero toque la red (`todo-funciona-sin-red.md`, pregunta 2, aplicada al lote, no al
     * curso): si el proceso muere entre dos cursos, el replay empuja o imprime el que faltaba. Sin esto el curso 2 no
     * existía en ningún lado, y un LISTO sin red sobre el curso 1 cerraba el folio entero en el servidor: pérdida.
     *
     * Cada curso se despacha con la misma [config] (mismos planes, mismas filas) y NO vuelve a guardar la suya: reviviría la que una
     * cancelación borró mientras tanto (hz:74e85c6b:D2). Sólo guarda la que aquí no se pudo.
     *
     * @return las entregas del lote y los `entregaId` que quedaron en disco; `null` = no reparte por pantalla (o no se pudo preparar).
     */
    private suspend fun guardarLaRonda(
        venueId: String?,
        orderNumber: String,
        pedidos: List<Pedido>,
        orderId: String?,
        servidorLaTiene: Boolean?,
        origen: String?,
        config: PrintConfig,
    ): Pair<List<EntregaKds>, Set<String>>? {
        val wifi = entregaPorWifi ?: return null
        if (servidorLaTiene == null || venueId == null || origen == null) return null
        return try {
            val entregas = pedidos.flatMap { p ->
                entregasPorWifi(
                    venueId, PrintRoutingMapper.rutear(p.lines, config, p.omitirSinComanda).plans, config, orderNumber, p.orderType,
                    serverName = null, comboNames = comboNamesDe(p.lines), orderId = orderId, origen = origen,
                    etiquetaPantalla = p.etiquetaPantalla, curso = p.curso, encabezado = p.lineasDelEncabezado, nota = p.nota, cuenta = p.cuenta,
                    productoDe = p.lines.associate { it.orderItemId to it.productId },
                )
            }
            entregas to wifi.guardar(entregas)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Preparar el lote nunca puede impedir que salgan los cursos: sin esto, cada uno guarda la suya como antes.
            Log.w(TAG, "No se pudieron guardar de antemano los cursos de $orderNumber: ${e.message}")
            null
        }
    }

    private fun comboNamesDe(lines: List<RoutableItem>): Map<String, String> =
        lines.mapNotNull { line -> line.comboName?.let { line.orderItemId to it } }.toMap()

    /**
     * Dispara las comandas de [lines]. Es la MISMA secuencia de siempre, en el mismo orden:
     *
     *  1. refrescar la config de impresión (sólo si hay [venueId] — igual que antes),
     *  2. leer la config vigente (cache-first: un refresh fallido nunca borra la buena),
     *  3. rutear con [PrintRoutingMapper.buildComandas] e imprimir CON REINTENTO
     *     ([ReintentoDeComanda.insistir], que sigue [com.avoqado.pos.printing.data.PoliticaDeReintento] —
     *     hasta ~1 minuto, y sólo vuelve a mandar lo que TRONÓ); salvo que no haya estaciones
     *     activas y quien llama haya pedido [NoStationsFallback.CadaImpresoraDeCocina].
     *
     * Nunca lanza hacia afuera de lo que ya lanzaba: `refresh` falla en silencio por contrato y
     * `ReintentoDeComanda` (como antes `ComandaPrinter` directo) envuelve cada estación por
     * separado.
     *
     * 🔴 Esta función puede tardar hasta ~1 minuto cuando una estación insiste en fallar —
     * frenar el camino del cobro con eso es EXACTAMENTE lo que no puede pasar. El llamador es
     * quien decide: el disparo post-cobro la corre en su propio `viewModelScope.launch`, ya
     * desligado del flujo de pago (el dinero se resuelve antes de que esto siquiera empiece a
     * reintentar).
     *
     * @param maxIntentos tope de intentos para ESTA llamada — default el de
     *   [PoliticaDeReintento.INTENTOS_MAXIMOS] (~1 minuto, el mostrador). El KDS pasa **1** (sin
     *   reintento): sus tablets hermanas pueden tomar el pedido si ésta no lo saca, y con el
     *   reintento activo la reclamación se quedaría retenida hasta ~50 s en vez de soltarse en
     *   segundos — ver [com.avoqado.pos.kds.presentation.KDSViewModel].
     * @param alCambiarEstado se dispara cada vez que [ReintentoDeComanda] cambia de estado
     *   mientras insiste, para que la pantalla pueda mostrar "reintentando…" y, al final, el
     *   aviso con la causa real.
     * @param orderId el id REAL de la orden (server) — para «la libreta» (Task 16), que lo manda
     *   al servidor junto con el resultado. `null` en los caminos que todavía no lo tienen a
     *   mano (hoy: el KDS); ahí el reporte cae a `orderNumber` en vez de perderse.
     * @param servidorLaTiene Etapa 3 del KDS: `true`/`false` = este disparo reparte por pantalla (se empuja por WiFi y
     *   el ACUSE decide el papel de las «sólo pantalla», 3.5 D6); `null` = como antes (KDS de Uber, vale de área).
     * @param origenDelFolio `sale:<Order.externalId>` o `round:<roundKey>`: la base del folio de la marca. `null` = no
     *   se marca.
     * @return el [EstadoDeComanda] final del ruteo, para que el caller pueda AVISAR de una
     *   comanda que no salió (Testarudo cobró días sin comanda de barra porque este resultado
     *   se tiraba). `null` cuando no hubo papel que mandar: sin renglones, o todo iba a pantallas que acusaron.
     *   El aviso es del caller — imprimir jamás frena un cobro.
     */
    suspend fun dispatch(
        venueId: String?,
        lines: List<RoutableItem>,
        orderNumber: String,
        orderType: String,
        serverName: String? = null,
        noStationsFallback: NoStationsFallback = NoStationsFallback.RouteAnyway,
        maxIntentos: Int = PoliticaDeReintento.INTENTOS_MAXIMOS,
        orderId: String? = null,
        servidorLaTiene: Boolean? = null,
        origenDelFolio: String? = null,
        alCambiarEstado: (EstadoDeComanda) -> Unit = {},
        /** La config de toda la ronda ([despacharEnFondo], Codex 3.6 #4): no se refresca ni se relee la vigente. */
        configDeLaRonda: PrintConfig? = null,
        /** Lo que lee la pantalla de cocina arriba («Mesa 8»); `null` = [orderType]. Ver [Pedido]. */
        etiquetaPantalla: String? = null,
        /** El tiempo de estos renglones en la pantalla de cocina («Aperitivos»). */
        curso: String? = null,
        /** Líneas extra del ticket en papel (pedido en línea: cliente, hora, pago, nota). `null` = la comanda de siempre. */
        encabezado: List<String>? = null,
        /** Folios de un solo «Listo» cuyo papel de respaldo NO se marca: van en más de un tiempo de la ronda ([despacharEnFondo], Codex 3.6 #1). */
        noMarcar: (String) -> Boolean = { false },
        /**
         * «No lleva comanda» (10-nov): `true` en las ventas del POS. Lo de estaciones creadas sin comanda no se rutea:
         * si era todo, devuelve [EstadoDeComanda.SinComanda] sin papel, libreta ni entregas; si era una mezcla, sigue lo de
         * siempre con lo demás. Uber/Rappi (Bloque 2, 13-nov) lo prenden SÓLO cuando su ticket de empaque, que lleva esos
         * renglones, ya imprimió, y siempre con `callarSinCocina = false` ([com.avoqado.pos.kds.data.ImpresionDeComandasDeReparto]).
         * Pedidos en línea y el papel de la pantalla de cocina llaman con `false` y no cambian. Va al final para no mover los
         * argumentos posicionales de nadie.
         */
        omitirSinComanda: Boolean = false,
        /**
         * Reparto (Task 7): si es el id de una estación ACTIVA y con comanda de la config usada, TODOS los renglones salen en
         * UN solo plan a esa estación (el pedido de delivery no se reparte). Inexistente, inactiva o «Sin comanda» se ignora
         * y se rutea como siempre.
         */
        estacionFija: String? = null,
        /**
         * `false` = un negocio sin cocina NO calla el «no salió» (el delivery llama `omitirSinComanda = true,
         * callarSinCocina = false`: quita lo de «Sin comanda» pero no esconde un fallo). Default `null` = [omitirSinComanda], lo de siempre (no un default derivado: MockK lo registra como `eq(<azar>)` y vuelve flaky los stubs con `any()`).
         */
        callarSinCocina: Boolean? = null,
        alFaltar: ((TrabajoPendiente) -> Unit)? = null,
        /** El lugar de este tiempo en su ronda ([despacharEnFondo], hz:d97109a2:D6). `null` = insiste de corrido, como siempre. */
        turno: TurnoDeTiempo? = null,
        /** [despacharEnFondo]: estas hojas ya se debían, y con impresora. Ver [ReintentoDeComanda.insistir]. */
        seDebia: Boolean = false,
        /** Las entregas que [despacharEnFondo] ya dejó en disco: no se escriben otra vez. Ver [EntregaPorWifi.entregar]. */
        yaGuardadas: Set<String> = emptySet(),
        /** hz:15ec4b14:D25: la nota de la cuenta, para la pantalla; en papel ya viene dentro de [encabezado] ([Pedido.lineasDelEncabezado]). */
        nota: String? = null,
        /** Ver [Pedido.cuenta]. */
        cuenta: CuentaDeLaNota? = null,
    ): EstadoDeComanda? {
        // Sin renglones no hay nada que imprimir — y nos ahorramos hasta el refresh, igual que el
        // mostrador, que salía antes de tocar la red. No es un guard de configuración: es que
        // literalmente no hay qué mandar a cocina.
        if (lines.isEmpty()) return null

        // El refresh nunca lanza (falla abierto y conserva la config vigente), así que una red lenta
        // o caída sólo significa "imprime con lo último que sabías" — jamás "no imprimas". Con tope de
        // 1.5 s (spec §5, H2): si la red tarda, se decide con la guardada y la descarga sigue sola.
        if (configDeLaRonda == null) venueId?.let { printConfigRepository.refreshConTope(it) }
        val config = configDeLaRonda ?: printConfigRepository.getCurrentConfig()

        // Una tienda (sin estaciones ni impresora de cocina) no debe ninguna comanda: no se apunta nada.
        val apuntar = alFaltar?.takeUnless { sinImpresoraDeCocina(printerService.savedPrinters.value, config) }
        if (vaACadaImpresora(noStationsFallback, config, lines)) {
            val (planes, copias) = enCadaImpresoraDelMostrador(lines)
            if (planes.isEmpty()) {
                // No hubo NINGUNA impresora que intentarlo. Cantar «Salio» aquí es la mentira
                // más cara de todas: el mostrador cree que la cocina recibió el pedido.
                return EstadoDeComanda.NoSalio(
                    listOf("Cocina"), "No hay ninguna impresora de cocina configurada.", orderNumber, sinImpresoraDeCocina = true,
                ).also(alCambiarEstado)
            }
            return reintentoDeComanda.insistir(
                plans = planes, config = config, orderNumber = orderNumber, orderType = orderType, serverName = serverName,
                comboNames = comboNamesDe(lines), maxIntentos = maxIntentos, venueId = venueId, orderId = orderId,
                copiasPendientesIniciales = copias, encabezado = encabezado, turno = turno, alFaltar = apuntar, cuenta = cuenta,
                alCambiarEstado = alCambiarEstado,
            )
        }

        val ruteo = PrintRoutingMapper.rutear(lines, config, omitirSinComanda)
        val plans = fusionarEnEstacionFija(ruteo.plans, estacionFija, config, lines)
        // «No lleva comanda»: todo era de estaciones sin comanda. No hacía falta papel: ni libreta, ni entregas, ni aviso.
        if (plans.isEmpty() && ruteo.omitidasSinComanda > 0) {
            alCambiarEstado(EstadoDeComanda.SinComanda)
            return EstadoDeComanda.SinComanda
        }
        val paperPlans = plans.conPapel()
        val comboNames = comboNamesDe(lines)
        // Etapa 3 del KDS (3.5, D6): «WiFi primero». Sólo si el llamador reparte por pantalla (`servidorLaTiene != null`:
        // mostrador y rondas; Uber y vales no) y hay folio (sin folio no hay `sourceKey` que empujar). La entrega se
        // GUARDA antes de conectar; el acuse por ESTACIÓN es lo que decide el papel de las «sólo pantalla».
        val entregas = if (servidorLaTiene != null && venueId != null && origenDelFolio != null) {
            entregasPorWifi(
                venueId, plans, config, orderNumber, orderType, serverName, comboNames, orderId, origenDelFolio, etiquetaPantalla, curso, encabezado, nota, cuenta,
                productoDe = lines.associate { it.orderItemId to it.productId },
            )
        } else {
            emptyList()
        }
        // 🔴 Ronda 1 (I2): SIN `finally`. Si algo truena (el bind AIDL, el callback del llamador) o se cancela antes de
        // decidir el papel, las filas se QUEDAN: no salió papel ni quedó nada en la libreta. Rondas 2 y 3: además se
        // SUELTAN para que el reloj del replay las retome en este mismo proceso — la cancelación, bajo `NonCancellable`
        // (ya no hay ámbito vivo). Revisión final (I1): el EMPUJE también va aquí adentro. Afuera, cancelar a media entrega
        // (el cajero sale de la pantalla de cobro) dejaba las filas «en curso» —el replay las salta— hasta reiniciar, y a
        // las 8 h se tiraban sin papel. Cancelado mientras empuja, `acusadas` sigue vacío: se sueltan todas.
        var acusadas = emptySet<String>()
        val estado = try {
            if (entregas.isNotEmpty()) acusadas = entregaPorWifi?.entregar(entregas, yaGuardadas = yaGuardadas).orEmpty()
            val decidido = servidorLaTiene?.let { KitchenDeliveryPolicy.decidir(paperPlans, config, acusadas) }
                ?: KitchenDeliveryPolicy.Reparto(paperPlans, emptyList())
            // Todo iba a pantallas que acusaron: no hay papel que mandar ni que reportar a «la libreta» (y sus filas ya se
            // borraron al acusar). M-3 de la revisión (3.4): con `servidorLaTiene = null` esto también puede vaciar `plans`
            // (todas las líneas con `quantity <= 0`) y regresa `null` sin avisar — cambio aceptado, iOS trae la misma guarda.
            // Lo que espera su tiempo tampoco lleva papel: sin acuse, su copia se suelta para que siga buscando a su pantalla.
            if (decidido.aImprimir.isEmpty()) {
                soltarSinDecidir(entregas, acusadas)
                return null
            }
            reintentoDeComanda.insistir(
                // A qué impresoras va se decide UNA vez, aquí: lo que se guarda como pendiente es lo mismo que se imprime (Codex r13 #2).
                plans = enCadaImpresoraDeCocina(decidido.aImprimir, config, printerService),
                // La config CONGELADA del trabajo lleva marcadas las estaciones de respaldo: `ComandaPrinter` les pone su
                // encabezado y su impresora, y `TrabajoPendiente` lo conserva para cualquier reintento.
                config = KitchenDeliveryPolicy.conRespaldo(config, decidido.respaldo),
                orderNumber = orderNumber,
                orderType = orderType,
                serverName = serverName,
                // COMBOS — el nombre viaja aparte del motor de ruteo (que es espejo byte a byte
                // del server y no sabe de promociones) y se vuelve a atar por `orderItemId` ya
                // ruteado, para que cada estación encabece SUS productos con su combo.
                comboNames = comboNames,
                maxIntentos = maxIntentos,
                turno = turno,
                // «La libreta» (Task 16) — el MISMO venueId que ya se usa arriba para el refresh.
                venueId = venueId,
                orderId = orderId,
                // D2 con «No lleva comanda» (Codex código r1 #2 y r2): la tienda sin cocina que crea sólo «Sin comanda» ya no
                // entra al legado; lo que dejó sin asignar cae en «SIN ESTACIÓN» y, sin impresora de cocina, no sale. Es el
                // negocio sin cocina de D2: ni aviso al cajero ni FAILED al gerente. Con una estación con comanda, sí.
                negocioSinCocina = { (callarSinCocina ?: omitirSinComanda) && sinImpresoraDeCocina(printerService.savedPrinters.value, config) },
                pantallaLaRecibe = { saltados -> pantallaLaTomaDelServidor(servidorLaTiene, decidido.respaldo, saltados) },
                leLlegaSola = { plan -> venueId != null && entregaPorWifi?.leLlegaSola(venueId, orderNumber, plan) == true },
                // Si se prendió mientras esto insistía, [PantallasAlDia] ya se la dio y su hoja sobra. Una venta en vivo no espera a la base: si no
                // deja leer, la hoja sale.
                yaEnSuPantalla = { plan -> venueId != null && entregaPorWifi?.yaEnSuPantalla(venueId, orderNumber, plan) == true },
                alCambiarEstado = alCambiarEstado,
                encabezado = encabezado,
                cuenta = cuenta,
                alFaltar = apuntar,
                alSalir = { salieron ->
                    val deRespaldo = decidido.respaldo.filter { id -> salieron.any { it.stationId == id } }
                    cerrarLasQueSalieron(entregas, salieron) // antes que la marca: la fila es la que repite la hoja
                    if (deRespaldo.isNotEmpty()) marcarPapelDeRespaldo(venueId, deRespaldo, config, origenDelFolio, orderNumber, noMarcar)
                },
                seDebia = seDebia,
            )
        } catch (e: CancellationException) {
            withContext(NonCancellable) { soltarSinDecidir(entregas, acusadas) }
            throw e
        } catch (e: Exception) {
            soltarSinDecidir(entregas, acusadas)
            throw e
        }
        cerrarLasDecididas(entregas, acusadas, estado)
        return estado
    }

    /**
     * Junta todos los planes en UNO a [estacionFija] si es una estación activa que manda comanda de [config]; si no, los deja
     * como están. Los renglones vuelven al orden del carrito ([lines]), no al agrupado por estación.
     */
    private fun fusionarEnEstacionFija(plans: List<TicketPlan>, estacionFija: String?, config: PrintConfig, lines: List<RoutableItem>): List<TicketPlan> {
        if (estacionFija == null || plans.isEmpty() || config.stations.none { it.id == estacionFija && it.active && it.sendsComanda }) return plans
        val orden = lines.withIndex().associate { (i, l) -> l.orderItemId to i }
        val juntas = plans.flatMap { it.lines }.sortedBy { l -> l.orderItemIds.minOfOrNull { orden[it] ?: Int.MAX_VALUE } ?: Int.MAX_VALUE }
        return listOf(TicketPlan(stationId = estacionFija, unrouted = false, lines = juntas))
    }

    /**
     * Flautas (20-nov, hz:0555ee15:D6, opción B del founder: «como Square y Toast»): los planes que se quedaron sin papel
     * son TODOS de estaciones «sólo pantalla» de respaldo (su pantalla no acusó por el WiFi), no hubo impresora que lo
     * intentara, y la venta ya está en el servidor: la pantalla la toma de ahí. No se avisa «No salió» por orden; si la
     * pantalla no está conectada lo dice la franja fija (`KitchenDeliveryPolicy.avisoDeRacha`). Por id de estación, nunca por
     * nombre (una estación real puede llamarse «SIN ESTACIÓN»; lo sin ruta no tiene id y nunca se calla). Sin red
     * (`servidorLaTiene != true`) nadie la tiene y se avisa.
     */
    private fun pantallaLaTomaDelServidor(
        servidorLaTiene: Boolean?,
        respaldo: List<String>,
        saltados: List<TicketPlan>,
    ): Boolean {
        // Codex r8 #3: la config de esta caja puede estar vieja (el dueño apagó la pantalla en el panel; una ronda con
        // preparación usa una config congelada). Sólo se calla si el SERVIDOR, en su último sondeo, sigue teniendo a cada
        // estación como pantalla de cocina. Sin esa respuesta se avisa como siempre.
        val pantallas = estadoDePantallas ?: return false
        return servidorLaTiene == true && saltados.isNotEmpty() && saltados.all { plan ->
            val id = plan.stationId
            id != null && id in respaldo && pantallas.esPantallaDelServidor(id)
        }
    }

    /** El despacho no decidió ningún papel (truena, se cancela o no había): todas sus filas guardadas sin acuse se sueltan. */
    private suspend fun soltarSinDecidir(entregas: List<EntregaKds>, acusadas: Set<String>) {
        val guardadas = entregas.filter { it.entregaId != null && it.mensaje.stationId !in acusadas }
        if (guardadas.isNotEmpty()) entregaPorWifi?.soltar(guardadas)
    }

    /**
     * hz:ffa5d034:D7: la fila cuya hoja YA salió se cierra en ese momento, no cuando la caja termina de insistir con las demás impresoras
     * (~1 min): si se reiniciaba en ese rato, la fila seguía con su papel y la cocina recibía la misma hoja dos veces.
     *
     * hz:74e85c6b:D2: papel y pantalla son dos obligaciones. La de por producto se queda, sin papel, hasta que su pantalla la recibe; la
     * de un solo «Listo» termina con su hoja, porque su marca la esconde de la cocina.
     */
    private suspend fun cerrarLasQueSalieron(entregas: List<EntregaKds>, salieron: List<TicketPlan>) {
        val hechas = entregas.filter { e -> e.trabajoDeRespaldo?.planes?.let { it.isNotEmpty() && salieron.containsAll(it) } == true }
        val (porProducto, deUnListo) = hechas.partition { it.mensaje.preparationVersion == 1 }
        if (deUnListo.isNotEmpty()) entregaPorWifi?.cerrar(deUnListo)
        dejarSinPapel(porProducto)
    }

    /**
     * Las que no acusaron y cuya hoja no salió ([cerrarLasQueSalieron] ya cerró las otras). Las de una estación SIN impresora se quedan sin
     * papel (insistir no le inventa una) para su pantalla. La que TRONÓ conserva el suyo: va en el `NoSalio` que el llamador guarda en
     * la libreta, y la cierra el papel cuando por fin sale ([reintentar] → [EntregaPorWifi.cerrarPorPapel]). Ronda 2 (N2): además se
     * SUELTA, para que el reloj del replay la retome en este mismo proceso si la libreta la pierde (su única ranura la pisa otra falla).
     * Lo que espera su tiempo nunca llevó papel: también se suelta (antes se borraba al salir la hoja de otra estación).
     */
    private suspend fun cerrarLasDecididas(entregas: List<EntregaKds>, acusadas: Set<String>, estado: EstadoDeComanda) {
        val noSalio = estado as? EstadoDeComanda.NoSalio
        val tronaron = noSalio?.trabajo?.planes.orEmpty()
        val (decididas, pendientes) = entregas.filter { e -> e.trabajoDeRespaldo != null && e.mensaje.stationId !in acusadas }
            .partition { e -> e.trabajoDeRespaldo!!.planes.let { p -> p.isNotEmpty() && p.none { it in tronaron } } }
        if (pendientes.isNotEmpty()) entregaPorWifi?.soltar(pendientes)
        dejarSinPapel(decididas.filter { e -> e.trabajoDeRespaldo!!.planes.any { it in noSalio?.saltados.orEmpty() } })
    }

    private suspend fun dejarSinPapel(entregas: List<EntregaKds>) =
        entregas.forEach { e -> e.trabajoDeRespaldo?.let { entregaPorWifi?.quitarPapel(e.mensaje.venueId, it.orderNumber, it.planes) } }

    /**
     * Una entrega por plan con pantalla (D6). Trabajo de respaldo para «sólo pantalla» y para la preparación por producto. En
     * una estación con impresora propia ese papel rescata la hoja si la libreta no llega a imprimirla; cuando la imprime, la
     * fila se queda sin papel (D28, [cerrarPapelQueSalio]).
     */
    private fun entregasPorWifi(
        venueId: String,
        plans: List<TicketPlan>,
        config: PrintConfig,
        orderNumber: String,
        orderType: String,
        serverName: String?,
        comboNames: Map<String, String>,
        orderId: String?,
        origen: String,
        etiquetaPantalla: String? = null,
        curso: String? = null,
        encabezado: List<String>? = null,
        nota: String? = null,
        cuenta: CuentaDeLaNota? = null,
        /** D40: `orderItemId` → `productId` de los renglones ruteados, para volver a juntar sin notas si no caben por WiFi. */
        productoDe: Map<String, String?> = emptyMap(),
    ): List<EntregaKds> {
        val deviceId = entregaPorWifi?.deviceId ?: return emptyList()
        val ahora = System.currentTimeMillis()
        return KitchenDeliveryPolicy.planesConPantalla(plans, config).map { plan ->
            val stationId = requireNotNull(plan.stationId)
            val soloPantalla = config.stations.firstOrNull { it.id == stationId }?.let { KitchenDeliveryPolicy.esSoloPantalla(it) } == true
            EntregaKds(
                mensaje = KitchenDeliveryPolicy.mensajeParaPantalla(
                    plan, venueId, deviceId, origen, orderNumber, etiquetaPantalla ?: orderType, orderId, ahora, curso, productoDe, notaParaCocina(nota),
                ),
                trabajoDeRespaldo = if (soloPantalla || plan.lines.any { it.serviceCourse?.preparationVersion == 1 }) {
                    TrabajoPendiente(
                        planes = listOf(plan.copy(lines = plan.lines.filterNot {
                            it.serviceCourse?.preparationVersion == 1 && it.serviceCourse.kind == "STANDARD"
                        })).filter { it.lines.isNotEmpty() },
                        // La de una estación con impresora propia sale en la suya, sin encabezado de RESPALDO (hz:74e85c6b:D2, Codex código r1 #4).
                        config = if (soloPantalla) KitchenDeliveryPolicy.conRespaldo(config, listOf(stationId)) else config,
                        orderNumber = orderNumber, orderType = orderType, serverName = serverName,
                        comboNames = comboNames, venueId = venueId, orderId = orderId,
                        encabezado = encabezado, cuenta = cuenta,
                    )
                } else {
                    null
                },
            )
        }
    }

    /**
     * Etapa 3 del KDS (3.4): encola `KDS_TICKET_MARK FALLBACK_PRINTED` por cada estación de [respaldo], que son las que YA
     * salieron en papel: al volver la red, el servidor la esconde de las pantallas (spec §3). Se encola DESPUÉS del papel a
     * propósito — ver [KitchenDeliveryPolicy.marcasDeRespaldo]. Nunca lanza: una marca que no se guardó sólo significa
     * que la pantalla también la mostrará al volver la red.
     */
    private suspend fun marcarPapelDeRespaldo(
        venueId: String?,
        respaldo: List<String>,
        config: PrintConfig,
        origen: String?,
        label: String,
        noMarcar: (String) -> Boolean,
    ) {
        val vId = venueId ?: return
        val (compartidas, marcas) = KitchenDeliveryPolicy.marcasDeRespaldo(respaldo, config, origen, label)
            .partition { noMarcar(it.sourceKey) }
        if (compartidas.isNotEmpty()) Log.i(TAG, "🧾 Papel de un tiempo sin marca: ${compartidas.map { it.sourceKey }} va en otros tiempos")
        if (marcas.isEmpty()) Log.w(TAG, "🧾 Respaldo sin marca (origen=$origen)")
        syncOutbox?.encolarMarcas(vId, marcas)
    }

    /**
     * PRE-PAGO — punto de entrada del vale de área (§5.6). Lo llama
     * `AreaTicketOperationsViewModel.issue` al emitir (La Galeterie, 5-oct-2026); el regreso pagado
     * (`AREA_TICKET_PAID`) todavía no tiene quien lo llame.
     *
     * Quien emita el vale es quien debe haber comprobado que el venue tiene `AREA_TICKETS`. Aquí NO
     * se comprueba, a propósito: un feature flag adentro del camino de impresión es justo el guard
     * que ya dejó a un local entero sin comandas.
     *
     * @return `true` si la comanda se disparó; `false` si el modo del área no la pide en este
     *   momento (ver [AreaComandaPolicy], que es donde vive esa decisión y donde se prueba).
     */
    /**
     * «Volver a imprimir»: reenvía el [TrabajoPendiente] congelado de un fallo, tal cual.
     *
     * 🔴 NO reconstruye nada. Reconstruir desde el carrito —lo que hacía antes— duplicaba las
     * estaciones que sí imprimieron y, si el cajero ya había empezado otra venta, imprimía la
     * venta equivocada (P1 #2 y #3 de la auditoría de Codex, 2026-09-07).
     */
    suspend fun reintentar(
        trabajo: TrabajoPendiente,
        alCambiarEstado: (EstadoDeComanda) -> Unit = {},
        /**
         * `false` = quien llama ya refrescó con [refrescarConfig]. El replay de entregas (KDS 3.5, paridad con iOS) lo
         * hace aparte para revalidar la sucursal ANTES y DESPUÉS del refresco: aquí no se vuelve a refrescar.
         */
        refrescar: Boolean = true,
        /** Reparto (Task 7): con valor, imprime con ESTA config (heredando el respaldo del trabajo) y no con la vigente. */
        configFija: PrintConfig? = null,
        /** La libreta: lo que se manda ya se debía. Ver [ReintentoDeComanda.insistir]. */
        seDebia: Boolean = false,
        /**
         * hz:ffa5d034:D6: los relojes preguntan aparte ([canceladasDe]), ANTES de su última revisión: la pregunta puede tardar 2 s y en ese
         * rato alguien toca «Ya la canté» (Codex r4 #4). `null` = se pregunta aquí.
         */
        canceladas: Set<String>? = null,
    ): EstadoDeComanda {
        // 🔴 Se congela QUÉ imprimir, no DÓNDE. La config vieja llevaba la dirección de la
        // impresora en el momento del fallo, así que corregir la IP en Ajustes y tocar «Volver
        // a imprimir» seguía marcando la dirección averiada — para siempre, y también después
        // de reiniciar (P2 #10 de la 2ª auditoría de Codex, 2026-09-07).
        //
        // El refresh falla abierto (conserva la config vigente), así que sin red esto es
        // exactamente lo de antes: se reimprime con lo último que el aparato sabía.
        if (refrescar) trabajo.venueId?.let { refrescarConfig(it) }
        // Etapa 3 del KDS (3.4): la config vigente, pero con las estaciones que iban de RESPALDO marcadas otra vez — si
        // no, «Volver a imprimir» sacaría la hoja sin su encabezado y sin la impresora de la default.
        val configVigente = KitchenDeliveryPolicy.heredarRespaldo(de = trabajo.config, en = configFija ?: printConfigRepository.getCurrentConfig())
        // hz:ffa5d034:D6: lo que se canceló mientras esperaba no va a la cocina. Se recorta sólo el PAPEL: lo que siga faltando se
        // devuelve con sus planes originales, que son la identidad de la hoja en la libreta y en las entregas por WiFi.
        val quitar = canceladas ?: canceladasDe(trabajo)
        val originales = trabajo.planes.associateBy { it.sin(quitar) }.filterKeys { it.lines.isNotEmpty() }
        val estado = if (originales.isEmpty() && trabajo.planes.isNotEmpty()) {
            Log.i(TAG, "✋ Todo lo que le faltaba a ${trabajo.orderNumber} ya se canceló: no se imprime")
            EstadoDeComanda.Salio.also(alCambiarEstado)
        } else {
            reintentoDeComanda.reintentar(
                trabajo.copy(config = configVigente, planes = originales.keys.toList()),
                seDebia = seDebia,
                suPantallaNoLaTiene = { plan ->
                    trabajo.venueId?.let { entregaPorWifi?.tieneFila(it, trabajo.orderNumber, originales[plan] ?: plan) } == true
                },
                leLlegaSola = { plan ->
                    trabajo.venueId?.let { entregaPorWifi?.leLlegaSola(it, trabajo.orderNumber, originales[plan] ?: plan) } == true
                },
                // Sólo la libreta (su reloj y su «Volver a imprimir»): el replay ya lo revisó con su turno.
                yaEnSuPantalla = if (!seDebia || trabajo.venueId == null || entregaPorWifi == null) null else ({ plan ->
                    entregaPorWifi.yaEnSuPantalla(trabajo.venueId, trabajo.orderNumber, originales[plan] ?: plan)
                }),
                alCambiarEstado = alCambiarEstado,
            ).conSusPlanes(originales)
        }
        cerrarPapelQueSalio(trabajo, estado, impresos = originales.values)
        return estado
    }

    /** hz:ffa5d034:D6: las piezas de [trabajo] que ya se cancelaron. Vacío también si no se pudo saber. */
    suspend fun canceladasDe(trabajo: TrabajoPendiente): Set<String> = loCancelado?.de(trabajo).orEmpty()

    private fun EstadoDeComanda.conSusPlanes(originales: Map<TicketPlan, TicketPlan>): EstadoDeComanda {
        if (this !is EstadoDeComanda.NoSalio || originales.all { (recortado, original) -> recortado == original }) return this
        fun List<TicketPlan>.deAntes() = map { originales[it] ?: it }
        return copy(trabajo = trabajo?.let { it.copy(planes = it.planes.deAntes()) }).also { it.saltados = saltados.deAntes() }
    }

    /** El refresco con tope de [reintentar], suelto: falla abierto (sin red conserva la config vigente). */
    suspend fun refrescarConfig(venueId: String) {
        printConfigRepository.refreshConTope(venueId)
    }

    /**
     * Etapa 3 del KDS (3.5), ronda 1 (I2): el papel de RESPALDO que por fin salió («Volver a imprimir», el reloj de la
     * libreta, el replay) cierra su entrega pendiente; si no, la próxima apertura lo imprimiría otra vez (la de por producto sigue, sin
     * papel, para su pantalla). Sólo mira las estaciones que el trabajo lleva marcadas de respaldo.
     *
     * D28 (18-nov): la hoja de una estación con impresora propia que salió deja SIN papel su fila pendiente
     * ([EntregaPorWifi.quitarPapel]); la fila sigue para la pantalla. Antes, el reloj del replay la imprimía otra vez como
     * RESPALDO después de la libreta. «Salió» es exacto, por plan: lo enviado menos lo que tronó y menos lo que se SALTÓ (sin
     * impresora, [EstadoDeComanda.NoSalio.saltados]). Un plan saltado conserva su fila con papel: es el rescate.
     *
     * hz:nube0000:na45839e: por producto, la hoja de RESPALDO que sale aquí también avisa, con el folio y la estación de su fila: el historial
     * de cocina dice «En papel». La de un solo «Listo» sigue callando: su marca esconde el folio, y la fila no sabe si otro tiempo suyo sí llegó
     * a la pantalla. [impresos]: lo que se cancelló completo cuenta como salido, pero no hubo hoja.
     */
    private suspend fun cerrarPapelQueSalio(trabajo: TrabajoPendiente, estado: EstadoDeComanda, impresos: Collection<TicketPlan>) {
        val vId = trabajo.venueId ?: return
        val respaldo = trabajo.config.stations.filter { it.respaldoLocal }.map { it.id }.toSet()
        val noSalio = estado as? EstadoDeComanda.NoSalio
        val tronaron = noSalio?.trabajo?.planes.orEmpty()
        val saltados = noSalio?.saltados.orEmpty()
        val salieron = trabajo.planes.filter { it !in tronaron && it !in saltados }
        val deRespaldo = salieron.filter { it.stationId in respaldo }
        if (deRespaldo.isNotEmpty()) {
            val avisan = entregaPorWifi?.cerrarPorPapel(vId, trabajo.orderNumber, deRespaldo).orEmpty().filter { fila ->
                KdsLanProtocol.decodeComanda(fila.mensajeJson)?.preparationVersion == 1 && fila.trabajo()?.planes.orEmpty().any { it in impresos }
            }
            syncOutbox?.encolarMarcas(vId, avisan.map { KitchenDeliveryPolicy.MarcaDePapel(it.sourceKey, it.stationId, trabajo.orderNumber) })
        }
        val propias = salieron.filter { it.stationId !in respaldo }
        if (propias.isNotEmpty()) entregaPorWifi?.quitarPapel(vId, trabajo.orderNumber, propias)
    }

    suspend fun dispatchAreaComanda(
        venueId: String?,
        lines: List<RoutableItem>,
        areaTicketCode: String,
        areaName: String?,
        mode: FulfillmentMode,
        moment: ComandaMoment,
        serverName: String? = null,
        /** Lo mismo que en [dispatch]: una comanda que se rindió se le DICE al cajero que emitió el vale. */
        alCambiarEstado: (EstadoDeComanda) -> Unit = {},
        /** Lo mismo que en [dispatch]. */
        omitirSinComanda: Boolean = false,
    ): Boolean {
        if (!AreaComandaPolicy.shouldPrint(mode, moment)) {
            Log.d(TAG, "🎟️ Vale $areaTicketCode: $mode no pide comanda en $moment — se omite")
            return false
        }

        dispatch(
            venueId = venueId,
            lines = lines,
            // El vale (10 dígitos) es el papel que el cliente trae en la mano y contra el que el
            // área compara. El `orderNumber` de la orden es `ORD-<epoch>`, 17 caracteres, y no cabe
            // confiable en 58 mm (§4.4 del spec).
            orderNumber = areaTicketCode,
            orderType = areaTicketHeader(areaName, moment),
            serverName = serverName,
            // Vales: fail-open siempre. Un área sin estación configurada tiene que seguir sacando su
            // papel por la impresora de cocina local.
            noStationsFallback = NoStationsFallback.RouteAnyway,
            alCambiarEstado = alCambiarEstado,
            omitirSinComanda = omitirSinComanda,
        )
        return true
    }

    /** Encabezado del ticket: el área, y si ya está pagado lo dice — el área lo necesita para saber
     *  si puede entregar o sólo preparar. */
    private fun areaTicketHeader(areaName: String?, moment: ComandaMoment): String {
        val area = areaName?.takeIf { it.isNotBlank() } ?: "Vale de área"
        return if (moment == ComandaMoment.AREA_TICKET_PAID) "$area · PAGADO" else area
    }
}

/** El único lugar que encola `KDS_TICKET_MARK FALLBACK_PRINTED`: quien sacó la hoja la avisa DESPUÉS de que salió. Nunca lanza. */
internal suspend fun SyncOutbox.encolarMarcas(venueId: String, marcas: List<KitchenDeliveryPolicy.MarcaDePapel>) {
    for (m in marcas) {
        try {
            enqueue(
                venueId,
                SyncIntentTypes.KDS_TICKET_MARK,
                buildJsonObject {
                    put("sourceKey", m.sourceKey)
                    put("stationId", m.stationId)
                    put("action", KitchenDeliveryPolicy.FALLBACK_PRINTED)
                    put("label", m.label)
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo encolar la marca de papel ${m.sourceKey}: ${e.message}")
        }
    }
}
