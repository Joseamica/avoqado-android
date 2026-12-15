package com.avoqado.pos.printing.data

import android.util.Log
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import com.avoqado.pos.printing.data.model.ComboPrintLines
import com.avoqado.pos.printing.data.model.KitchenItem
import com.avoqado.pos.printing.data.model.KitchenTicketData
import com.avoqado.pos.printing.data.model.PrinterConnectionType
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.printing.routing.TicketPlan
import com.google.firebase.crashlytics.FirebaseCrashlytics
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ComandaPrinter"
private const val DEFAULT_PRINT_PORT = 9100

/** Valor del enum del server para "la impresora integrada del propio POS". */
private const val POS_INTERNAL_TYPE = "POS_INTERNAL"

/** Station label used on the ticket header for the unrouted safety-net bucket
 *  and whenever a routed plan's station can't be resolved from the config. */
const val UNROUTED_STATION_LABEL = "SIN ESTACIÓN"

/** Cómo se nombra en un aviso la comanda de un negocio sin estaciones de cocina (igual que el ticket del mostrador). */
private const val COCINA_SIN_ESTACIONES = "Cocina"

/** Llave de `copiasPendientes` de UNA impresora cuando la comanda va a varias: el reintento sólo repite la que falló. */
private const val LLAVE_DE_IMPRESORA = "impresora:"

/**
 * PRINT_STATIONS — prints one kitchen comanda per station from the routing
 * engine's [TicketPlan]s (built by [com.avoqado.pos.printing.routing.PrintRoutingMapper]).
 *
 * Deliberately separate from [PrinterService]: [resolve] is a PURE function
 * (no sockets, no Context) that decides which printer/copies/label a plan
 * maps to — that's the part worth unit-testing. [printComandas] is the thin
 * I/O shell around it, delegating the actual send to [PrinterService].
 */
@Singleton
class ComandaPrinter @Inject constructor(
    private val printerService: PrinterService,
) {

    /** Everything [printComandas] needs to know about ONE plan — resolved with no I/O. */
    data class ResolvedComanda(
        /** null when the station has no printer assigned/resolvable (or the plan is unrouted) —
         *  the caller falls back to the default KITCHEN printer. */
        val savedPrinter: SavedPrinter?,
        val copies: Int,
        val stationLabel: String,
        val ticket: KitchenTicketData,
        /**
         * Etapa 3 del KDS (3.4): la hoja es de RESPALDO de una estación «sólo pantalla» (`StationInfo.respaldoLocal`).
         * Si ni la default ni la cocina local tienen impresora, [printComandas] la manda a la de la CAJA.
         */
        val deRespaldo: Boolean = false,
        /**
         * hz:d97109a2:D3: el negocio no tiene NINGUNA estación de cocina y esto no lleva ruta: la comanda va a todas las
         * impresoras de cocina de la caja (ver [printComandas]), no sólo a la primera.
         */
        val aTodaLaCocina: Boolean = false,
    )

    /** Una impresora a la que va un plan: con qué [llave] cuenta sus copias pendientes y cómo se llama si falla. */
    private data class Destino(val printer: SavedPrinter, val llave: String?, val etiqueta: String)

    /**
     * Cascade: unrouted (stationId == null) OR a deleted/unknown station → "SIN ESTACIÓN".
     * A routed station with no printer configured yet keeps ITS name on the ticket (so staff
     * see "Cocina" even while it prints on the fallback) but still signals savedPrinter = null
     * so the caller uses the default KITCHEN printer as a safety net.
     *
     * @param internalPrinter la impresora integrada de ESTE aparato (o null si no trae
     *   cabezal): es a lo que resuelve una estación con impresora `POS_INTERNAL`. Va por
     *   parámetro para que [resolve] siga siendo PURA — el I/O de averiguarla vive en
     *   [PrinterService.internalPrinterForRouting] y lo hace [printComandas].
     */
    fun resolve(
        plan: TicketPlan,
        config: PrintConfig,
        orderNumber: String,
        orderType: String,
        serverName: String? = null,
        comboNames: Map<String, String> = emptyMap(),
        internalPrinter: SavedPrinter? = null,
        encabezado: List<String>? = null,
    ): ResolvedComanda {
        val station = plan.stationId?.let { id -> config.stations.firstOrNull { it.id == id } }
        // Etapa 3 del KDS (3.4): una estación «sólo pantalla» que sale de RESPALDO no tiene impresora propia — usa la de
        // la estación default (spec §5); si tampoco hay, `printComandas` cae a la cocina local y luego a la caja.
        val deRespaldo = station?.respaldoLocal == true
        val printerId = if (deRespaldo) impresoraDeLaDefault(config) else station?.printerId
        val printerInfo = printerId?.let { pid -> config.printers.firstOrNull { it.id == pid } }
        val savedPrinter = printerInfo?.toKitchenSavedPrinter(internalPrinter)
        // La misma regla que `sinImpresoraDeCocina`: una estación «Sin comanda» no es cocina.
        val aTodaLaCocina = plan.stationId == null && config.stations.none { it.active && it.sendsComanda }
        val stationLabel = station?.name ?: if (aTodaLaCocina) COCINA_SIN_ESTACIONES else UNROUTED_STATION_LABEL

        val ticket = KitchenTicketData(
            orderNumber = orderNumber,
            orderType = orderType,
            // COMBOS — el nombre del combo encabeza a SUS productos, en cada estación
            // por separado (Fudo). La llave es el NOMBRE porque el motor ya consolidó
            // líneas de instancias distintas. Sin combos, `comboNames` vacío ⇒ la lista
            // sale idéntica a la de siempre.
            items = ComboPrintLines.kitchen(
                plan.lines.map { line ->
                    val comboName = line.orderItemIds.firstNotNullOfOrNull { comboNames[it] }
                    val tag = comboName?.let { ComboPrintLines.Tag(key = it, name = it) }
                    tag to line.toKitchenItem()
                },
            ),
            serverName = serverName,
            stationName = when {
                deRespaldo -> KitchenDeliveryPolicy.encabezadoDeRespaldo(stationLabel)
                aTodaLaCocina -> null // se titula «COCINA», como la venta de mostrador sin tiempos
                else -> stationLabel
            },
            encabezado = encabezado,
        )

        return ResolvedComanda(
            savedPrinter = savedPrinter,
            copies = (station?.copies ?: 1).coerceAtLeast(1),
            stationLabel = stationLabel,
            ticket = ticket,
            deRespaldo = deRespaldo,
            aTodaLaCocina = aTodaLaCocina,
        )
    }

    /** La impresora de la estación default (activa), o `null`. La usa sólo el papel de respaldo. */
    private fun impresoraDeLaDefault(config: PrintConfig): String? =
        config.defaultStationId?.let { d -> config.stations.firstOrNull { it.id == d && it.active } }?.printerId

    /**
     * Las impresoras de cocina de ESTA caja cuando el panel no tiene estaciones: la primera, que es la que ya salía siempre
     * aunque no tenga prendido «Imprimir comandas automáticamente», y las demás que sí lo tienen.
     * Si [copiasPendientes] trae impresoras (es un reintento), sólo ésas; si ya ninguna existe, todas: una hoja repetida es
     * mejor que ninguna.
     * ponytail: sale UNA hoja en cada una, como hasta hoy en este camino; las «Copias» de la impresora sólo las usa el ticket
     * del mostrador sin tiempos, porque son las mismas del ticket del cliente y en una impresora compartida se duplicaría la comanda.
     */
    private fun todaLaCocina(copiasPendientes: Map<String?, Int>): List<Destino> {
        val todas = (
            listOfNotNull(printerService.getDefaultPrinter(PrinterRole.KITCHEN)) +
                printerService.getPrinters(PrinterRole.KITCHEN).filter { it.autoPrintKitchenTickets }
            ).distinctBy { it.id }.map { Destino(it, LLAVE_DE_IMPRESORA + it.id, it.name) }
        return todas.filter { it.llave in copiasPendientes }.ifEmpty { todas }
    }

    /**
     * Print one comanda per station. Each plan is wrapped independently — a failing
     * printer (offline, unreachable, misconfigured) is logged and does NOT abort the
     * other stations' tickets (mirrors the server's per-job resilience).
     */
    /**
     * Qué pasó de verdad al imprimir. Lo IGNORA el camino automático (una
     * impresora caída jamás puede frenar una venta) y lo LEE el manual, donde
     * el mesero pidió la impresión y merece saber si salió.
     *
     * 🔴 Antes esta función devolvía Unit y se tragaba cada excepción en un log:
     * "Volver a imprimir pedido" cantaba "Comandas reimpresas" aunque no hubiera
     * salido ni un papel. Medido en la T3 el 2026-08-09: 10 s de timeout contra
     * una impresora inalcanzable y aun así palomita de éxito.
     */
    data class Result(
        val attempted: Int,
        val printed: Int,
        /** Sin impresora resuelta NI default de cocina: no se intentó siquiera. */
        val skippedNoPrinter: Int,
        val lastError: String?,
        /** Estaciones cuya impresora TRONÓ (offline, timeout, sin papel…). */
        val failedStations: List<String> = emptyList(),
        /** Estaciones que se SALTARON (sin impresora resoluble ni default de cocina). */
        val skippedStations: List<String> = emptyList(),
        /**
         * Los planes cuya impresora TRONÓ — los únicos que vale la pena reintentar.
         * Un plan SALTADO no entra: reintentar no le inventa una impresora.
         */
        val failedPlans: List<TicketPlan> = emptyList(),
        /** D28: los planes SALTADOS (sin impresora), los mismos de [skippedStations] pero por plan y no por nombre. */
        val skippedPlans: List<TicketPlan> = emptyList(),
        /**
         * Cuántas copias le faltan a cada estación que falló. El reintento lo devuelve tal cual
         * a [printComandas] para no volver a imprimir las que YA salieron — ver el parámetro
         * `copiasPendientes`.
         */
        val copiasPendientes: Map<String?, Int> = emptyMap(),
        /**
         * Hojas (copias) que SÍ salieron en esta llamada, contando las de un plan que tronó a media copia (salió la 1 de 2).
         * `printed` cuenta planes completos y por eso no basta para saber si ya hay papel en la cocina.
         */
        val hojas: Int = 0,
    ) {
        val nothingPrinted: Boolean get() = printed == 0
        val partial: Boolean get() = printed in 1 until attempted

        /**
         * Las estaciones que se quedaron SIN su comanda, con nombre — es lo que el aviso
         * al cajero necesita decir ("revisa la impresora de Barra"), no un conteo anónimo.
         */
        val stationsSinComanda: List<String> get() = (failedStations + skippedStations).distinct()
    }

    suspend fun printComandas(
        plans: List<TicketPlan>,
        config: PrintConfig,
        orderNumber: String,
        orderType: String = "En tienda",
        serverName: String? = null,
        /** COMBOS — `orderItemId` → nombre del combo. Vacío = comanda de siempre. */
        comboNames: Map<String, String> = emptyMap(),
        /**
         * Copias que faltan por entregar, por estación (`stationId` → cuántas). SÓLO lo usa el
         * reintento: vacío = se imprimen las copias que diga la configuración.
         *
         * 🔴 Existe porque el reintento imprimía el plan COMPLETO. Con una estación de 2 copias,
         * si la primera salía y la segunda fallaba (se acabó el papel), reponer el rollo y
         * reintentar entregaba las DOS otra vez: 3 copias donde debían ir 2 (P1 #4 de la
         * auditoría de Codex, 2026-09-07). No va dentro de `TicketPlan` a propósito — esa clase
         * es espejo byte a byte del motor del servidor y de iOS, atado por vectores dorados
         * compartidos, y las copias no son cosa del RUTEO sino de la entrega.
         */
        copiasPendientes: Map<String?, Int> = emptyMap(),
        /** Líneas extra del ticket (pedido en línea). `null` = la comanda de siempre. */
        encabezado: List<String>? = null,
    ): Result {
        // PEREZOSO a propósito: sólo se le pregunta al hardware por la integrada cuando la
        // config trae alguna impresora POS_INTERNAL — el resto de los venues no paga el bind.
        val internalPrinter = if (config.printers.any { it.connectionType.trim().uppercase() == POS_INTERNAL_TYPE }) {
            printerService.internalPrinterForRouting()
        } else {
            null
        }

        // Las direcciones de las impresoras de red de la config: si una se mueve, la búsqueda
        // sabe que la de Barra es de Barra y no la confunde con la de Cocina.
        val deRed = config.printers.filter { it.active && it.connectionType.trim().uppercase() == "NETWORK" && !it.address.isNullOrBlank() }
        printerService.conocerImpresorasDeRed(
            deRed.associate { it.id to hostDe(it.address!!.trim()) },
            // La identidad que el servidor ya aprendió (`stableKey`): con ella no se confunde con otra.
            deRed.mapNotNull { info -> info.stableKey?.takeIf { it.isNotBlank() }?.let { info.id to it } }.toMap(),
        )

        var printed = 0
        var hojas = 0
        var lastError: String? = null
        val failedStations = mutableListOf<String>()
        val skippedStations = mutableListOf<String>()
        val skippedPlans = mutableListOf<TicketPlan>()
        val failedPlans = mutableListOf<TicketPlan>()
        val copiasQueFaltan = mutableMapOf<String?, Int>()
        fun anotarFalla(etiqueta: String, plan: TicketPlan, e: Exception) {
            lastError = e.message
            failedStations += etiqueta
            // 🔴 Sin esto, el error de una impresora vive y muere en la LAN del local:
            // ni el dashboard ni nosotros podemos verlo. Fue lo que hizo que diagnosticar
            // «la impresora se desconecta» costara una sesión entera.
            runCatching {
                FirebaseCrashlytics.getInstance().apply {
                    setCustomKey("estacion", etiqueta)
                    setCustomKey("impresora", plan.stationId ?: "sin-estacion")
                    recordException(e)
                }
            }
            Log.e(TAG, "❌ Comanda print failed for station='${plan.stationId}': ${e.message}", e)
        }
        for (plan in plans) {
            // La etiqueta se conoce ANTES de intentar imprimir, para que un fallo también
            // sepa decir de QUÉ estación era la comanda que no salió.
            var stationLabel = UNROUTED_STATION_LABEL
            try {
                val resolved = resolve(plan, config, orderNumber, orderType, serverName, comboNames, internalPrinter, encabezado)
                stationLabel = resolved.stationLabel
                val destinos = if (resolved.aTodaLaCocina) {
                    todaLaCocina(copiasPendientes)
                } else {
                    val printer = resolved.savedPrinter
                        ?: printerService.getDefaultPrinter(PrinterRole.KITCHEN)
                        // Etapa 3 del KDS (3.4): el respaldo es el ÚLTIMO papel que hay — sin default ni cocina local, sale en
                        // la impresora de la caja. Sólo el respaldo: una estación de impresora sin impresora se salta como hoy.
                        ?: if (resolved.deRespaldo) printerService.getDefaultPrinter(PrinterRole.RECEIPT) else null
                    listOfNotNull(printer?.let { Destino(it, plan.stationId, stationLabel) })
                }
                if (destinos.isEmpty()) {
                    Log.w(
                        TAG,
                        "⚠️ No printer resolved for station='${resolved.stationLabel}' and no default " +
                            "KITCHEN printer configured — comanda skipped",
                    )
                    skippedStations += stationLabel
                    skippedPlans += plan
                    continue
                }
                var tronoAlguna = false
                for (destino in destinos) {
                    // Las copias se cuentan UNA A UNA: si la tercera truena, el reintento tiene que
                    // mandar sólo la tercera, no las tres.
                    val aEntregar = copiasPendientes[destino.llave] ?: copiasPendientes[plan.stationId] ?: resolved.copies
                    var entregadas = 0
                    try {
                        repeat(aEntregar) {
                            printerService.printKitchenTicket(resolved.ticket, destino.printer)
                            entregadas++
                            hojas++
                        }
                        Log.d(TAG, "✅ Printed comanda for station='${resolved.stationLabel}' on ${destino.printer.displayAddress}")
                    } catch (e: PermisoParaImprimirVencido) {
                        throw e
                    } catch (e: Exception) {
                        // Una impresora que no contesta no detiene a las demás: el plan queda pendiente sólo para ella.
                        copiasQueFaltan[destino.llave] = (aEntregar - entregadas).coerceAtLeast(1)
                        tronoAlguna = true
                        anotarFalla(destino.etiqueta, plan, e)
                    }
                }
                if (tronoAlguna) failedPlans += plan else printed++
            } catch (e: PermisoParaImprimirVencido) {
                // D661 · Ruling 50: no es una impresora caída. Sólo pasa antes del primer byte del trabajo (el primer «sí» se queda), así
                // que se suelta ENTERO: ni las demás estaciones, ni «la libreta» (que avisaría «no salió» al gerente), ni Crashlytics.
                throw e
            } catch (e: Exception) {
                failedPlans += plan
                anotarFalla(stationLabel, plan, e)
            }
        }
        return Result(
            attempted = plans.size,
            printed = printed,
            skippedNoPrinter = skippedStations.size,
            lastError = lastError,
            failedStations = failedStations,
            skippedStations = skippedStations,
            failedPlans = failedPlans,
            skippedPlans = skippedPlans,
            copiasPendientes = copiasQueFaltan,
            hojas = hojas,
        )
    }

    /** "host:puerto" → host, con la misma regla que [toKitchenSavedPrinter]. */
    private fun hostDe(raw: String): String {
        val separatorIdx = raw.lastIndexOf(':')
        val parsedPort = if (separatorIdx > 0) raw.substring(separatorIdx + 1).toIntOrNull() else null
        return if (parsedPort != null) raw.substring(0, separatorIdx) else raw
    }

    private fun ConsolidatedLine.toKitchenItem(): KitchenItem = KitchenItem(
        name = productName,
        quantity = quantity,
        modifiers = modifiers.ifEmpty { null },
        note = notes,
    )

    /**
     * Maps the server's Prisma `PrinterConnectionType` enum string
     * (`NETWORK` | `BLUETOOTH` | `POS_INTERNAL` | `USB_SPOOLER` | `TERMINAL_INTERNAL`) to the
     * Android print target. Case-insensitive to be robust to whatever casing the server sends.
     *
     * - `POS_INTERNAL` → la impresora integrada de ESTE aparato ([internalPrinter]): la
     *   comanda sale donde se cobró, sin IP de por medio. En un equipo sin cabezal (T3)
     *   [internalPrinter] es null y la estación cae al respaldo KITCHEN del caller. Se
     *   conservan id/nombre del server (para logs y estado) y el ANCHO DEL HARDWARE — el
     *   server registra 80 mm por default y un ESC/POS de 80 en un cabezal de 58 corta líneas.
     * - `NETWORK` → WIFI, parsing `address` as "host:port" (default port 9100 when
     *   absent/unparsable) — unchanged from the original WiFi-only behavior.
     * - `BLUETOOTH` → BLUETOOTH, `address` = the MAC **verbatim**. A MAC contains `:`
     *   (e.g. "AA:BB:CC:DD:EE:FF"), so it must NOT go through the host:port splitter above —
     *   doing so would truncate/corrupt the MAC into a bogus host+port pair.
     * - Anything else (`USB_SPOOLER`, `TERMINAL_INTERNAL`, unknown) → null. The Android
     *   client can't service those transports; the caller logs and skips that station rather
     *   than falling back to a wrong transport.
     */
    /** El «Codificación» del panel: sólo PC850/PC437 cambian la tabla; el CP858 de fábrica queda como siempre (null). */
    private fun PrinterInfo.tablaDelPanel(): String? =
        TablaDeAcentos.delPanel(charset).takeIf { it != TablaDeAcentos.WINDOWS_1252 }?.name

    /** «Impresora genérica: corregir acentos y QR» de la guardada que es el mismo aparato (hz:b0c28cec:D4/D5). */
    private fun SavedPrinter.conAjusteHeredado() = copy(corregirAcentosYQr = printerService.heredaCorregirAcentosYQr(this))

    private fun PrinterInfo.toKitchenSavedPrinter(internalPrinter: SavedPrinter?): SavedPrinter? {
        // POS_INTERNAL va ANTES del chequeo de dirección: la integrada no lleva dirección
        // a propósito (registrarle una IP fue justo el bug que originó este tipo).
        if (connectionType.trim().uppercase() == POS_INTERNAL_TYPE) {
            return internalPrinter?.copy(
                id = id,
                name = name,
                roles = listOf(PrinterRole.KITCHEN.value),
            )
        }

        val raw = address?.trim()
        if (raw.isNullOrEmpty()) return null

        return when (connectionType.trim().uppercase()) {
            "NETWORK" -> {
                val separatorIdx = raw.lastIndexOf(':')
                val parsedPort = if (separatorIdx > 0) raw.substring(separatorIdx + 1).toIntOrNull() else null
                val host = if (parsedPort != null) raw.substring(0, separatorIdx) else raw

                SavedPrinter(
                    id = id,
                    name = name,
                    connectionType = PrinterConnectionType.WIFI.value,
                    address = host,
                    port = parsedPort ?: DEFAULT_PRINT_PORT,
                    roles = listOf(PrinterRole.KITCHEN.value),
                    paperWidthMm = paperWidthMm,
                    tablaDeAcentos = tablaDelPanel(),
                ).conAjusteHeredado()
            }
            "BLUETOOTH" -> SavedPrinter(
                id = id,
                name = name,
                connectionType = PrinterConnectionType.BLUETOOTH.value,
                address = raw,
                port = null,
                roles = listOf(PrinterRole.KITCHEN.value),
                paperWidthMm = paperWidthMm,
                leftMarginChars = leftMarginChars,
                tablaDeAcentos = tablaDelPanel(),
            ).conAjusteHeredado()
            else -> {
                Log.w(
                    TAG,
                    "⚠️ Unsupported printer connectionType='$connectionType' for printer id='$id' " +
                        "name='$name' — station skipped (Android can't service this transport)",
                )
                null
            }
        }
    }
}
