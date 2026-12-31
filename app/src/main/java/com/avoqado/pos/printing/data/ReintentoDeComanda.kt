package com.avoqado.pos.printing.data

import com.avoqado.pos.core.domain.printing.CuentaDeLaNota
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.TicketPlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Qué está pasando con la comanda, para que la pantalla pueda decirlo sin adivinar.
 *
 * 🔴 [Insistiendo] y [NoSalio] llevan `orderNumber` — el pedido al que pertenecen. Sin esto,
 * `PaymentFlowViewModel` no puede distinguir el aviso de la venta ANTERIOR (que puede seguir
 * reintentando en segundo plano hasta ~1 minuto) del de la venta que el cajero acaba de cobrar,
 * y un `Salio` tardío de una podía limpiar el aviso —todavía sin resolver— de la otra.
 */
sealed interface EstadoDeComanda {
    data object Salio : EstadoDeComanda

    /**
     * «No lleva comanda» (10-nov-2026): todo lo de esta venta es de estaciones que el negocio creó sin comanda (tienda,
     * abarrotes). No hacía falta papel: no es [Salio] (nada se imprimió) ni [NoSalio] (no falló nada). No se avisa ni se
     * reporta; donde alguien pidió la comanda a mano se le dice [MENSAJE], en color neutro.
     */
    data object SinComanda : EstadoDeComanda {
        const val MENSAJE = "Estos productos no llevan comanda"
    }

    data class Insistiendo(val intento: Int, val de: Int, val estaciones: List<String>, val orderNumber: String) : EstadoDeComanda

    /**
     * @param trabajo lo que hace falta para volver a mandar EXACTAMENTE lo que faltó. Nulo sólo
     *   cuando no quedó nada reenviable (todas las estaciones se SALTARON: no tienen impresora,
     *   así que insistir no se la inventa). Ver [TrabajoPendiente].
     */
    data class NoSalio(
        val estaciones: List<String>,
        val causa: String?,
        val orderNumber: String,
        val trabajo: TrabajoPendiente? = null,
        /**
         * D2 (founder, 28-oct): no salió porque el negocio no tiene NINGUNA impresora de cocina ni estaciones (una tienda).
         * Sigue siendo `NoSalio` —cero intentos nunca es éxito—, pero el mostrador no lo avisa: sin cocina no hay comanda.
         */
        val sinImpresoraDeCocina: Boolean = false,
        /**
         * `true` si, sumando TODOS los intentos, al menos un plan salió en papel. Distingue «no salió nada» (se puede
         * soltar y que otro aparato lo intente) de «salió una parte» (soltarlo repetiría lo que ya salió).
         */
        val algoSalio: Boolean = false,
        /**
         * Flautas (20-nov, hz:0555ee15:D6, opción B): lo único sin papel fueron estaciones «sólo pantalla» de respaldo (su
         * pantalla no acusó por el WiFi), no había impresora que lo intentara, y la venta ya está en el servidor: la pantalla
         * la toma de ahí. No es un acuse de que la cocina la vio (como Square y Toast): si la pantalla no está conectada, lo
         * dice la franja fija. El reporte a la libreta sigue igual; sólo se calla el AVISO en la caja.
         */
        val pantallaLaRecibe: Boolean = false,
    ) : EstadoDeComanda {
        /**
         * D1 (16-nov-2026): la llave de ESTA comanda en `ComandasPendientesStore` — su folio interno, fijo aunque un
         * reintento parcial cambie su contenido o haya otro aviso idéntico. La pone la libreta en el aviso que PUBLICA (una
         * copia; nunca toca el del llamador) y con ella «Ya la canté» y ocultar saben cuál comanda tocó el cajero.
         * 🔴 Va en el cuerpo a propósito: no cuenta para `equals`, `hashCode` ni `copy`.
         */
        var llaveEnLaLibreta: String? = null
            internal set

        /**
         * D28 (18-nov): los planes que se SALTARON (sin impresora) en este despacho o reintento, sumando sus intentos. Con esto
         * se sabe exactamente qué salió: los planes enviados, menos los que tronaron ([trabajo]) y menos éstos. Por plan, no
         * por nombre: dos estaciones pueden llamarse igual («SIN ESTACIÓN»). Va en el cuerpo, como [llaveEnLaLibreta]: no
         * cuenta para `equals` ni viaja en `copy`; sólo lo lee quien recibe el resultado.
         */
        var saltados: List<TicketPlan> = emptyList()
            internal set
    }
}

/**
 * El trabajo que se quedó sin imprimir, congelado y COMPLETO — la única forma honesta de
 * reintentar a mano.
 *
 * 🔴 Nace de dos P1 de la auditoría de Codex (2026-09-07). Antes, «Volver a imprimir»
 * reconstruía la comanda desde el carrito que el cajero tuviera ENFRENTE, y eso rompía dos
 * cosas a la vez:
 *
 *  1. **Duplicaba.** Si Cocina imprimió y Barra no, reenviar el carrito le mandaba a Cocina un
 *     ticket idéntico — un platillo de más, que es peor que el que faltó.
 *  2. **Imprimía OTRA venta.** Si el cajero ya empezó la venta siguiente, el carrito actual es
 *     el de ESA venta: el botón del aviso de la venta A imprimía la B, con el folio de la B, y
 *     A se quedaba igual de pendiente.
 *
 * Por eso lleva todo lo que necesita el reenvío (planes, config, folio, mesero, combos) en vez
 * de una llave para volver a buscarlo: lo que se busca puede haber cambiado.
 */
@kotlinx.serialization.Serializable
data class TrabajoPendiente(
    val planes: List<TicketPlan>,
    /**
     * Copias que faltan por entregar, por estación.
     *
     * 🔴 Sin esto, «Volver a imprimir» reimprimía las copias que YA salieron: el arreglo de las
     * copias sólo protegía los intentos del MISMO ciclo automático, y el reintento manual
     * arranca un ciclo nuevo (P1 #1 de la 2ª auditoría de Codex, 2026-09-07).
     */
    val copiasPendientes: Map<String?, Int> = emptyMap(),
    /**
     * Estaciones que se SALTARON (sin impresora resoluble). No se reintentan —insistir no les
     * inventa una impresora— pero tienen que seguir contando en el veredicto.
     *
     * 🔴 Sin esto, reparar la impresora de Cocina y reimprimir daba «Salio» y borraba el aviso
     * ENTERO, aunque Barra nunca hubiera impreso: el acumulado de saltadas vivía sólo dentro de
     * una llamada a `insistir` (P1 #2 de la 2ª auditoría de Codex).
     */
    val saltadas: List<String> = emptyList(),
    val config: PrintConfig,
    val orderNumber: String,
    val orderType: String,
    val serverName: String?,
    val comboNames: Map<String, String>,
    val venueId: String?,
    val orderId: String?,
    /** Líneas extra del ticket (pedido en línea). Con default `null`: un trabajo guardado antes de este campo se lee igual. */
    val encabezado: List<String>? = null,
    /** hz:d97109a2:D4: el tiempo que se marchó («Plato fuerte»); `null` = no es un «¡MARCHAR!». */
    val marcha: String? = null,
    /** hz:74e85c6b:D2: las [saltadas] le llegan solas a su pantalla. Cuando por fin salga la hoja de las demás, el aviso lo sigue diciendo. */
    val leLlegaSola: Boolean = false,
    /** hz:15ec4b14:D25: la cuenta de mesa de la que es: su nota se vuelve a leer al reintentar. `null` = no lleva nota (o la guardó una versión anterior). */
    val cuenta: CuentaDeLaNota? = null,
) {
    /** Cómo se reconoce una marcha: por sus renglones y su tiempo (el id de la cuenta cambia al sincronizar). Vacío si no lo es. */
    val llavesDeMarcha: Set<String>
        get() = marcha?.let { t -> llavesDeMarcha(t, planes.flatMap { p -> p.lines.flatMap { it.orderItemIds } }) }.orEmpty()

    companion object {
        fun llavesDeMarcha(tiempo: String, renglones: List<String>): Set<String> = renglones.map { "$it|$tiempo" }.toSet()
    }
}

/**
 * hz:d97109a2:D6: el lugar de UN tiempo en su ronda. Todos los tiempos hacen primero su primer intento, en orden, y sólo después se
 * insiste con lo que tronó, también en orden: una impresora apagada no retrasa lo que va a las demás. Nunca hay dos tiempos
 * imprimiendo a la vez. Lo reparte [com.avoqado.pos.core.domain.printing.ComandaDispatcher.despacharEnFondo].
 *
 * @param ocupadas las impresoras que tronaron en la ronda, una sola lista para todos sus tiempos.
 */
class TurnoDeTiempo(private val ocupadas: MutableSet<String>) {
    /** Este tiempo ya hizo su primer intento (o terminó): puede empezar el siguiente. */
    val intentado = CompletableDeferred<Unit>()

    /** Los tiempos anteriores ya terminaron: éste puede insistir. */
    val adelante = CompletableDeferred<Unit>()

    fun ocupadasHoy(): Set<String> = ocupadas.toSet()

    suspend fun esperar(impresorasCaidas: Set<String>) {
        ocupadas += impresorasCaidas
        intentado.complete(Unit)
        adelante.await()
    }
}

/**
 * Insiste con las comandas que no salieron.
 *
 * 🔴 Existe porque la app imprimía la comanda UNA sola vez: si la impresora no contestaba en ese
 * instante, la comanda se perdía para siempre — sin reintento, sin cola, sin botón en mostrador
 * para volver a mandarla. Esto es el que insiste, siguiendo [PoliticaDeReintento].
 *
 * 🔴 Reintenta SÓLO los planes que TRONARON (`Result.failedPlans`). Reintentar el lote entero
 * volvería a imprimir las estaciones que sí salieron — un ticket duplicado en la cocina es
 * peor que el que faltó. Un plan SALTADO (sin impresora resoluble) nunca entra a `failedPlans`
 * a propósito, así que tampoco se reintenta — insistir no le inventa una impresora.
 *
 * La espera se inyecta para que el test barre los seis intentos sin dormir 50 segundos reales.
 *
 * 🔴 `esperar` NO va en el constructor `@Inject`: Dagger/Hilt no puede resolver un tipo función
 * (`suspend (Long) -> Unit`) y, aunque tenga default de Kotlin, Dagger llama al constructor REAL
 * —no al `$default` sintético que genera el compilador— así que el default se ignora y la
 * inyección revienta con `[Dagger/MissingBinding]`. Quedó latente porque nada la usaba a través
 * de Hilt hasta que otra tarea la enganchó en `ComandaDispatcher`. La prueba la reemplaza con el
 * constructor secundario de abajo, que Hilt ignora por completo (sólo mira el `@Inject`).
 */
@Singleton
class ReintentoDeComanda @Inject constructor(
    private val comandaPrinter: ComandaPrinter,
    /** «La libreta» (Task 16) — se reporta AL TERMINAR, nunca a media insistencia. */
    private val reporteDeComandas: ReporteDeComandas,
    /** hz:15ec4b14:D25: quién sabe la nota de ahora. Hilt SIEMPRE lo inyecta; sin él (pruebas), la hoja sale con la que traía. */
    private val cuentas: com.avoqado.pos.tables.data.TableServiceRepository? = null,
) {
    private var esperar: suspend (Long) -> Unit = { delay(it) }

    /** Visible para pruebas: inyecta una espera falsa sin pasar por Hilt. */
    constructor(
        comandaPrinter: ComandaPrinter,
        esperar: suspend (Long) -> Unit,
        reporteDeComandas: ReporteDeComandas,
        cuentas: com.avoqado.pos.tables.data.TableServiceRepository? = null,
    ) : this(comandaPrinter, reporteDeComandas, cuentas) {
        this.esperar = esperar
    }

    companion object {
        /** La causa cuando lo que no salió fue SALTADO (la estación no tiene impresora). Mismo texto que iOS. */
        const val CAUSA_SIN_IMPRESORA = "Esa estación no tiene impresora: revisa la configuración de impresoras."

        /**
         * hz:74e85c6b:D2: tampoco hay en qué imprimirla, pero TODO lo que falta es de estaciones «sólo pantalla» con su copia guardada: la caja
         * se la sigue ofreciendo a su pantalla ([PantallasAlDia]). Mandar a revisar impresoras a quien no tiene ninguna no arregla nada.
         */
        const val CAUSA_SU_PANTALLA = "Su pantalla no contesta. En cuanto la prendan, la comanda le llega sola."

        /** Ninguna impresora TRONÓ: no hay una hoja que valga la pena volver a mandar. */
        fun faltaImpresora(causa: String?): Boolean = causa == CAUSA_SIN_IMPRESORA || causa == CAUSA_SU_PANTALLA
    }

    /**
     * @param maxIntentos tope de intentos para ESTA llamada — default el de
     *   [PoliticaDeReintento.INTENTOS_MAXIMOS] (~1 minuto). El mostrador no tiene a quién
     *   cederle el pedido y usa el default; el KDS SÍ tiene tablets hermanas y pasa 1 (nada de
     *   reintentos), porque insistir ahí retendría la reclamación del pedido hasta ~50 s en vez
     *   de soltarla en segundos para que otro aparato la tome — ver
     *   [com.avoqado.pos.kds.presentation.KDSViewModel].
     * @param venueId y @param orderId son para [ReporteDeComandas] — sin `venueId` no se reporta
     *   nada (nunca se inventa un venue); sin `orderId` el reporte cae a `orderNumber` para no
     *   colisionar el `eventId` de dos órdenes sin id persistido.
     */
    suspend fun insistir(
        plans: List<TicketPlan>,
        config: PrintConfig,
        orderNumber: String,
        orderType: String,
        serverName: String?,
        comboNames: Map<String, String>,
        maxIntentos: Int = PoliticaDeReintento.INTENTOS_MAXIMOS,
        venueId: String? = null,
        orderId: String? = null,
        /** Copias que faltan de un ciclo ANTERIOR — ver [TrabajoPendiente.copiasPendientes]. */
        copiasPendientesIniciales: Map<String?, Int> = emptyMap(),
        /** Saltadas arrastradas de un ciclo ANTERIOR — ver [TrabajoPendiente.saltadas]. */
        saltadasPrevias: List<String> = emptyList(),
        /** Líneas extra del ticket (pedido en línea). Antes de [alCambiarEstado] para no robarle el lambda final. */
        encabezado: List<String>? = null,
        /** hz:d97109a2:D6: sólo los tiempos de una ronda. `null` = insiste de corrido, como siempre. */
        turno: TurnoDeTiempo? = null,
        /**
         * D2 con «No lleva comanda» (Codex código r1 #2 y r2): `true` = el negocio no tiene cocina (ver
         * [com.avoqado.pos.printing.presentation.sinImpresoraDeCocina]). Se pregunta SÓLO si nada TRONÓ y lo que faltó fue
         * saltado: ese `NoSalio` sale marcado, y ni se avisa al cajero ni se reporta a la libreta (que le avisaría al
         * gerente), igual que el camino legado. Una falla real de impresora se avisa y se reporta siempre.
         */
        negocioSinCocina: () -> Boolean = { false },
        /**
         * D6 de Flautas: con los planes SALTADOS de este despacho (por plan, no por nombre), ¿los toma su pantalla del
         * servidor? Se pregunta sólo si nada TRONÓ y no hay saltadas de un ciclo anterior. Marca [EstadoDeComanda.NoSalio.pantallaLaRecibe].
         */
        pantallaLaRecibe: (saltados: List<TicketPlan>) -> Boolean = { false },
        /**
         * hz:d97109a2:D4: lo que falta, para quien lo lleva en disco: completo ANTES del primer intento, y lo que queda antes de cada
         * espera. Así, si la app muere mientras insiste, la estación que ya imprimió no recibe otra.
         */
        alFaltar: ((TrabajoPendiente) -> Unit)? = null,
        /**
         * hz:ffa5d034:D7: los planes cuya hoja YA salió, en cada intento, antes de esperar a las demás impresoras y de reportar. Quien
         * guarda esa hoja en otro lado la da por hecha aquí; hacerlo al terminar la repetía si la caja se reiniciaba mientras insistía con
         * otra estación. Va después de [alFaltar]: la libreta lleva las hojas de todas las estaciones y no espera a la base (Codex r1 #2).
         */
        alSalir: (suspend (List<TicketPlan>) -> Unit)? = null,
        /** Ver [TrabajoPendiente.marcha]: un reintento no la pierde. */
        marcha: String? = null,
        /**
         * hz:ffa5d034:D2: [plans] ya se debía de antes. Si quitaron su impresora (para cambiarla), la hoja SIGUE debiéndose: queda en
         * [EstadoDeComanda.NoSalio.trabajo] y sale en la nueva. Lo mismo pasa con lo que tronó en esta llamada y después se quedó sin
         * impresora. Una estación que nunca la tuvo no entra: guardaría cada venta de un negocio mal configurado.
         */
        seDebia: Boolean = false,
        /**
         * La libreta: ¿la pantalla de esa estación todavía no recibe esta hoja (su fila sigue pendiente)? Entonces no puede esperar a
         * la impresora nueva: la saca la misma libreta, de RESPALDO, en otra impresora de la caja; y si no hay ninguna, se sigue debiendo.
         * 🔴 La libreta no le cede la hoja a la fila (Codex r9): tenerla en dos lugares por turnos la perdía, la repetía o la revivía.
         * Excepción, como siempre: la «sólo pantalla» sin ninguna impresora es de su fila, que se la sigue ofreciendo a la pantalla.
         */
        suPantallaNoLaTiene: (suspend (TicketPlan) -> Boolean)? = null,
        /**
         * hz:74e85c6b:D2: ¿este plan SALTADO le llega solo a su pantalla (era de RESPALDO y su copia quedó guardada)? Si es así con todo lo que
         * falta, la causa es [CAUSA_SU_PANTALLA]. Aparte de [suPantallaNoLaTiene], que además cambia en qué impresora sale lo que ya se debía.
         */
        leLlegaSola: (suspend (TicketPlan) -> Boolean)? = null,
        /** Lo mismo, de las [saltadasPrevias]: ver [TrabajoPendiente.leLlegaSola]. */
        previasLleganSolas: Boolean = false,
        /**
         * hz:74e85c6b:D2 (Codex código r1 #7): ¿la pantalla de esta hoja de RESPALDO ya la recibió? Se pregunta justo antes de mandar CADA una, en
         * cada intento: la pudo recibir mientras salía la de otra estación o mientras se insistía. `true` = la hoja sobra y no sale; `null` =
         * no se sabe: se pospone sólo ésa. Las que van a su propia impresora salen siempre, y primero. Si quitaron su estación no se sabe de cuál
         * era (r2 #7): también se pregunta, y ante la duda sale.
         */
        yaEnSuPantalla: (suspend (TicketPlan) -> Boolean?)? = null,
        /** Ver [TrabajoPendiente.cuenta]. */
        cuenta: CuentaDeLaNota? = null,
        /** hz:15ec4b14:D25: ya pasó un rato desde que se armó ([reintentar]): su nota se lee otra vez también en el primer intento. */
        atrasada: Boolean = false,
        alCambiarEstado: (EstadoDeComanda) -> Unit = {},
    ): EstadoDeComanda {
        var pasoUnRato = atrasada
        fun trabajo(planes: List<TicketPlan>, copias: Map<String?, Int>, saltadas: List<String>) = TrabajoPendiente(
            planes = planes,
            copiasPendientes = copias,
            saltadas = saltadas,
            config = config,
            orderNumber = orderNumber,
            orderType = orderType,
            serverName = serverName,
            comboNames = comboNames,
            venueId = venueId,
            orderId = orderId,
            encabezado = encabezado,
            marcha = marcha,
            cuenta = cuenta,
        )
        val debidas = LinkedHashMap<TicketPlan, String>() // plan → su estación
        val copiasDebidas = mutableMapOf<String?, Int>()
        val soloPantalla = config.stations.filter { it.respaldoLocal }.map { it.id }.toSet()
        // Un «¡MARCHAR!» no manda a pantallas: su hoja nunca es la de una fila.
        suspend fun esperaSuPantalla(plan: TicketPlan) = marcha == null && suPantallaNoLaTiene?.invoke(plan) == true
        suspend fun seQuedoSinImpresora(r: ComandaPrinter.Result, copias: Map<String?, Int>) = r.skippedPlans.zip(r.skippedStations).forEach { (plan, estacion) ->
            if (plan.stationId in soloPantalla && esperaSuPantalla(plan)) return@forEach
            debidas[plan] = estacion
            copias[plan.stationId]?.let { copiasDebidas[plan.stationId] = it }
        }
        // Todo papel de aquí sale por [imprimir]: así ninguno se queda sin avisar en [alSalir].
        val salieron = mutableListOf<TicketPlan>()
        suspend fun imprimir(
            planes: List<TicketPlan>, copias: Map<String?, Int>, ocupadas: Set<String> = emptySet(), con: PrintConfig = config,
        ): ComandaPrinter.Result {
            // hz:15ec4b14:D25: sólo cambia el PAPEL: lo que siga faltando se guarda como estaba, que es su identidad en la libreta.
            val hoy = if (cuenta == null || venueId == null || !pasoUnRato) null else cuentas?.notaDeHoy(venueId, cuenta)
            suspend fun sacar(lote: List<TicketPlan>): ComandaPrinter.Result {
                val r = comandaPrinter.printComandas(lote, con, orderNumber, orderType, serverName, comboNames, copias, encabezado, ocupadas, hoy)
                salieron += lote - (r.failedPlans + r.skippedPlans + r.detenidos).toSet()
                return r
            }
            val (porRevisar, propias) = planes.partition { p ->
                p.stationId in soloPantalla || p.stationId != null && !esImpresoraDeLaCaja(p.stationId) && config.stations.none { it.id == p.stationId }
            }
            if (yaEnSuPantalla == null || marcha != null || porRevisar.isEmpty()) return sacar(planes)
            var r = if (propias.isEmpty()) ComandaPrinter.Result(attempted = 0, printed = 0, skippedNoPrinter = 0, lastError = null) else sacar(propias)
            for (plan in porRevisar) {
                val laTiene = yaEnSuPantalla(plan)
                if (laTiene == true) continue
                r += if (laTiene == false || plan.stationId !in soloPantalla) sacar(listOf(plan)) else ComandaPrinter.Result(
                    attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "No se pudo revisar si su pantalla ya la tiene.",
                    failedStations = listOf(config.stations.first { it.id == plan.stationId }.name), failedPlans = listOf(plan),
                    copiasPendientes = copias.filterKeys { it == plan.stationId },
                )
            }
            return r
        }
        suspend fun avisarLoQueSalio() {
            if (salieron.isNotEmpty()) alSalir?.invoke(salieron.toList())
            salieron.clear()
        }
        alFaltar?.invoke(trabajo(plans, copiasPendientesIniciales, saltadasPrevias))
        var ultimo = imprimir(plans, copiasPendientesIniciales, turno?.ocupadasHoy().orEmpty())
        if (seDebia) {
            val deRespaldo = ultimo.skippedPlans.filter { it.stationId != null && it.stationId !in soloPantalla && esperaSuPantalla(it) }
            // Si en este intento ya salió alguna hoja, antes de esperar a otra impresora hay que anotarlo: el respaldo va en la siguiente vuelta
            // del reloj. Si no, al cerrarse la app en esa espera, la que ya salió saldría otra vez (Codex r10).
            if (deRespaldo.isNotEmpty() && ultimo.hojas == 0) {
                // Sólo para este intento: el trabajo conserva su estación tal cual, y en cuanto tenga impresora vuelve a salir en la suya.
                ultimo = ultimo.sinSaltar(deRespaldo) +
                    imprimir(deRespaldo, copiasPendientesIniciales, con = KitchenDeliveryPolicy.conRespaldo(config, deRespaldo.mapNotNull { it.stationId }))
            }
            seQuedoSinImpresora(ultimo, copiasPendientesIniciales)
        }
        if (turno != null && (ultimo.failedPlans.isNotEmpty() || ultimo.detenidos.isNotEmpty())) {
            // Antes de esperar: si la app muere aquí, lo que ya salió no sale otra vez (hz:d97109a2:D4, Codex r12 #2).
            alFaltar?.invoke(
                trabajo(
                    ultimo.failedPlans + ultimo.detenidos + debidas.keys, copiasPendientesIniciales + ultimo.copiasPendientes,
                    saltadasPrevias + (ultimo.skippedStations - debidas.values.toSet()),
                ),
            )
            avisarLoQueSalio()
            turno.esperar(ultimo.impresorasCaidas)
            pasoUnRato = true
            // Lo detenido todavía no se intenta: éste es su primer intento, y ya nadie anterior espera esa impresora.
            if (ultimo.detenidos.isNotEmpty()) {
                val detenidos = imprimir(ultimo.detenidos, copiasPendientesIniciales)
                seQuedoSinImpresora(detenidos, copiasPendientesIniciales)
                ultimo = ultimo.copy(detenidos = emptyList()) + detenidos
            }
        }
        // 🔴 Las estaciones SALTADAS se acumulan entre intentos. Un intento posterior sólo lleva
        // los planes que TRONARON, así que su resultado ya no menciona la que se saltó — y el
        // veredicto, que se calculaba sobre el ÚLTIMO resultado, la perdía: salía «Salio» con una
        // estación que nunca imprimió. Es el bug original volviendo por otra puerta (P1 #1 de la
        // auditoría de Codex, 2026-09-07).
        val saltadas = LinkedHashSet<String>(saltadasPrevias).apply { addAll(ultimo.skippedStations) }
        // D28: lo mismo, por plan (sólo los de ESTE despacho: los de un ciclo anterior ya no van en `plans`).
        val saltados = ultimo.skippedPlans.toMutableList()
        // Lo que tronó más lo que se quedó sin impresora; esto último ya no cuenta como «saltado»: si por fin sale, no falta nada.
        fun loQueFalta(tronaron: List<TicketPlan>, copias: Map<String?, Int>) =
            trabajo(tronaron + debidas.keys, copiasDebidas + copias, (saltadas - debidas.values.toSet()).toList())
        var intentos = 1
        // Las HOJAS que salieron en cualquier intento (no planes: uno que muere en la copia 2 de 2 ya dejó papel): el veredicto sólo ve el último, que lleva únicamente lo que tronó.
        var hojas = ultimo.hojas

        while (ultimo.failedPlans.isNotEmpty() && intentos < maxIntentos) {
            val paso = PoliticaDeReintento.siguientePaso(intentos)
            if (paso is PasoDeReintento.Rendirse) break
            alFaltar?.invoke(loQueFalta(ultimo.failedPlans, ultimo.copiasPendientes))
            avisarLoQueSalio()
            alCambiarEstado(
                EstadoDeComanda.Insistiendo(intentos + 1, maxIntentos, ultimo.failedStations, orderNumber),
            )
            esperar((paso as PasoDeReintento.Esperar).esperaMs)
            pasoUnRato = true
            // 🔴 SÓLO lo que tronó — nunca `plans` (el lote original). Ver el KDoc de la clase.
            val pendientes = ultimo.failedPlans
            // 🔴 Se arrastran las copias que FALTAN. Sin esto, una estación de 2 copias cuya
            // segunda falló recibía las dos otra vez al reintentar (P1 #4 de Codex).
            val copiasQueFaltan = ultimo.copiasPendientes
            ultimo = imprimir(pendientes, copiasQueFaltan)
            seQuedoSinImpresora(ultimo, copiasQueFaltan)
            saltadas += ultimo.skippedStations
            saltados += ultimo.skippedPlans
            hojas += ultimo.hojas
            intentos++
        }

        // NO se usa `ultimo.stationsSinComanda`: ése sólo ve el último intento. Ver `saltadas`.
        val sinComanda = (ultimo.failedStations + saltadas).distinct()
        // Todo o nada: el aviso habla de todas las estaciones a la vez. Sólo las de RESPALDO: a una con impresora se le debe su hoja aunque su
        // pantalla la reciba. Un «¡MARCHAR!» no va a pantallas.
        val lleganSolas = marcha == null && (if (saltadasPrevias.isEmpty()) saltados.isNotEmpty() else previasLleganSolas) &&
            saltados.all { it.stationId in soloPantalla && leLlegaSola?.invoke(it) == true }
        val estado = if (sinComanda.isEmpty()) {
            EstadoDeComanda.Salio
        } else {
            EstadoDeComanda.NoSalio(
                estaciones = sinComanda,
                // QA 3.4: si en el último intento no TRONÓ nada, lo que falta son estaciones SALTADAS (sin impresora):
                // «La impresora no respondió» sería mentira. Con una falla real, la causa real.
                causa = if (ultimo.failedPlans.isNotEmpty()) ultimo.lastError else if (lleganSolas) CAUSA_SU_PANTALLA else CAUSA_SIN_IMPRESORA,
                orderNumber = orderNumber,
                algoSalio = hojas > 0,
                // 🔴 SÓLO lo que TRONÓ o ya se debía. Un plan que nunca tuvo impresora no: reenviarlo no le
                // inventa una, y meterlo aquí haría que el botón prometa algo imposible.
                trabajo = if (ultimo.failedPlans.isEmpty() && debidas.isEmpty()) null
                else loQueFalta(ultimo.failedPlans, ultimo.copiasPendientes).copy(leLlegaSola = lleganSolas),
            ).let { if (it.trabajo == null && negocioSinCocina()) it.copy(sinImpresoraDeCocina = true) else it }
                .let { if (it.trabajo == null && saltadasPrevias.isEmpty() && pantallaLaRecibe(saltados)) it.copy(pantallaLaRecibe = true) else it }
                .also { it.saltados = saltados.toList() } // después del `copy`: el cuerpo no viaja en él
        }
        alCambiarEstado(estado)
        avisarLoQueSalio()
        if (!(estado is EstadoDeComanda.NoSalio && estado.sinImpresoraDeCocina)) {
            reportar(estado, ultimo, orderNumber, intentos, venueId, orderId)
        }
        return estado
    }

    /**
     * «La libreta»: un reporte AGREGADO si todo salió (no hay, hoy, una lista de estaciones que
     * SÍ salieron — sólo [ComandaPrinter.Result.failedPlans], que Task 2 ya expone), y uno POR
     * ESTACIÓN que de verdad TRONÓ cuando algo se quedó sin comanda — para que el dashboard sepa
     * QUÉ impresora falló, no sólo que "algo" falló. Nunca frena ni rompe: ver [ReporteDeComandas].
     */
    private suspend fun reportar(
        estado: EstadoDeComanda,
        ultimo: ComandaPrinter.Result,
        orderNumber: String,
        intentos: Int,
        venueId: String?,
        orderId: String?,
    ) {
        when {
            estado is EstadoDeComanda.Salio -> {
                reporteDeComandas.reportar(venueId, orderId, orderNumber, estado, intentos)
            }
            ultimo.failedPlans.isNotEmpty() -> {
                for (plan in ultimo.failedPlans) {
                    reporteDeComandas.reportar(venueId, orderId, orderNumber, estado, intentos, stationId = plan.stationId.takeUnless(::esImpresoraDeLaCaja))
                }
            }
            else -> {
                // Todo lo que faltó fue SALTADO (sin impresora resoluble) — no un fallo de
                // impresión. `Result` no trae el id de esas estaciones (Task 2 sólo agregó
                // `failedPlans`), así que se reporta AGREGADO en vez de no reportar nada.
                reporteDeComandas.reportar(venueId, orderId, orderNumber, estado, intentos)
            }
        }
    }

    /**
     * Vuelve a mandar un [TrabajoPendiente] tal cual — ni una línea más.
     *
     * 🔴 Es lo que hay detrás de «Volver a imprimir». No recibe un carrito ni un id que volver a
     * resolver: recibe los planes YA congelados del fallo, así que no puede duplicar una estación
     * que sí imprimió ni imprimir la venta equivocada.
     *
     * @param maxIntentos por default UNO. El cajero acaba de tocar el botón y está mirando: si
     *   vuelve a fallar, quiere enterarse ahora, no dentro de un minuto de insistencia muda.
     */
    suspend fun reintentar(
        trabajo: TrabajoPendiente,
        maxIntentos: Int = 1,
        /** Ver [insistir]. */
        seDebia: Boolean = false,
        suPantallaNoLaTiene: (suspend (TicketPlan) -> Boolean)? = null,
        leLlegaSola: (suspend (TicketPlan) -> Boolean)? = null,
        yaEnSuPantalla: (suspend (TicketPlan) -> Boolean?)? = null,
        alCambiarEstado: (EstadoDeComanda) -> Unit = {},
    ): EstadoDeComanda = insistir(
        plans = trabajo.planes,
        config = trabajo.config,
        orderNumber = trabajo.orderNumber,
        orderType = trabajo.orderType,
        serverName = trabajo.serverName,
        comboNames = trabajo.comboNames,
        maxIntentos = maxIntentos,
        venueId = trabajo.venueId,
        orderId = trabajo.orderId,
        copiasPendientesIniciales = trabajo.copiasPendientes,
        saltadasPrevias = trabajo.saltadas,
        previasLleganSolas = trabajo.leLlegaSola,
        alCambiarEstado = alCambiarEstado,
        encabezado = trabajo.encabezado,
        marcha = trabajo.marcha,
        seDebia = seDebia,
        suPantallaNoLaTiene = suPantallaNoLaTiene,
        leLlegaSola = leLlegaSola,
        yaEnSuPantalla = yaEnSuPantalla,
        cuenta = trabajo.cuenta,
        atrasada = true,
    )
}
