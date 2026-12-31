package com.avoqado.pos.printing.routing

import com.avoqado.pos.pos.data.model.dicePeso
import com.avoqado.pos.pos.domain.sinNota
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsComandaItem

/**
 * Etapa 3 del KDS, fase 3.4 — «la caja decide por estación» (spec docs/superpowers/specs/2026-09-27-kds-etapa-3-design.md
 * §5). PURA: sin red, sin impresora, sin reloj. Espejo EXACTO de `KitchenDeliveryPolicy.swift` de avoqado-ios: mismos
 * casos en `KitchenDeliveryPolicyTest` / `KitchenDeliveryPolicyTests`, mismos textos.
 *
 * | Estación                                           | Qué hace la caja                                          |
 * |----------------------------------------------------|-----------------------------------------------------------|
 * | sólo impresora                                     | imprime como hoy                                          |
 * | impresora + pantalla                               | imprime como hoy y además la empuja por el WiFi del local |
 * | sólo pantalla y ≥ 1 pantalla suya ACUSÓ por WiFi   | NO imprime: la pantalla ya la tiene                       |
 * | sólo pantalla sin acuse                            | papel de RESPALDO + marca `FALLBACK_PRINTED`, con o sin internet |
 *
 * 🔴 Desde la 3.5 (D6) la única prueba de que la pantalla va a ver la comanda es su ACUSE por el WiFi del local. Que la
 * venta llegara al servidor ya no basta: la pantalla puede estar apagada con la caja en línea (primer límite de la 3.4).
 * Sin acuse, papel.
 */
object KitchenDeliveryPolicy {

    /** `action` del intent `KDS_TICKET_MARK` (servidor: `applyKdsTicketMark` en sync.mobile.service.ts). */
    const val FALLBACK_PRINTED = "FALLBACK_PRINTED"

    /** `action` del intent `KDS_TICKET_MARK` cuando la pantalla marcó LISTO sin red (3.5, D10). */
    const val BUMP = "BUMP"

    /**
     * «Sólo pantalla» es EXACTAMENTE: pantalla efectiva (casilla Y plan, la manda el servidor) y sin impresora. No «sin
     * impresora guardada»: un venue SIN pantallas sigue imprimiendo igual que hoy (H4 de la spec).
     */
    fun esSoloPantalla(station: StationInfo): Boolean =
        station.active && station.hasKitchenDisplay && station.printerId == null

    data class Reparto(
        /** Los planes que SÍ salen en papel (incluidos los de respaldo). */
        val aImprimir: List<TicketPlan>,
        /** Estaciones «sólo pantalla» que salen en papel de respaldo porque ninguna de sus pantallas acusó. */
        val respaldo: List<String>,
    )

    /**
     * Etapa 3 del KDS (3.5, D6): el ACUSE de la pantalla decide, no el servidor. Una estación «sólo pantalla» con acuse
     * de ≥ 1 pantalla no se imprime; sin acuse sale en papel de RESPALDO, con o sin internet (cierra el primer límite de
     * la 3.4: pantalla apagada con la caja en línea). Por ESTACIÓN: Barra puede acusar mientras Postres está apagada.
     *
     * @param acusadas ids de estación con acuse por WiFi en ESTE envío (vacío = nadie contestó, o no se empujó).
     */
    fun decidir(plans: List<TicketPlan>, config: PrintConfig, acusadas: Set<String>): Reparto {
        val soloPantalla = config.stations.filter { esSoloPantalla(it) }.map { it.id }.toSet()
        if (soloPantalla.isEmpty()) return Reparto(plans, emptyList())
        val aImprimir = plans.filter { it.stationId !in soloPantalla || it.stationId !in acusadas }
        val respaldo = plans.mapNotNull { it.stationId }.filter { it in soloPantalla && it !in acusadas }.distinct()
        return Reparto(aImprimir, respaldo)
    }

    /** Los planes que se EMPUJAN por WiFi (D6): estación activa con pantalla (sólo pantalla o impresora+pantalla). «Sin estación» no. */
    fun planesConPantalla(plans: List<TicketPlan>, config: PrintConfig): List<TicketPlan> =
        plans.filter { p -> p.stationId != null && config.stations.any { it.id == p.stationId && it.active && it.hasKitchenDisplay } }

    /**
     * D40 (Codex r2 #1, r3 #1): lo más que puede pesar el mensaje `comanda` CON las notas de las partes, medido con el mismo
     * serializador del envío (`ClienteDeComandas` manda `KdsLanProtocol.encode` tal cual). El receptor acepta hasta
     * `LineaAcotada.MAX_BYTES` sin contar el salto de línea; más que eso lo corta sin acuse.
     */
    val TOPE_DEL_MENSAJE_CON_NOTAS_BYTES = com.avoqado.pos.core.data.lan.LineaAcotada.MAX_BYTES

    /** El mensaje `comanda` de UN plan (D4). El folio es el del servidor; el id de cada renglón, el del carrito o uno sintético. */
    fun mensajeParaPantalla(
        plan: TicketPlan,
        venueId: String,
        deviceId: String,
        origen: String,
        orderNumber: String,
        orderType: String,
        orderId: String?,
        createdAtMillis: Long,
        /** KDS 3.6: el tiempo de estos renglones («Aperitivos»); viaja en cada uno porque la pantalla junta los cursos. */
        curso: String? = null,
        /** D40: el producto de cada renglón del carrito (`orderItemId` → `productId`), para volver a juntar con la regla del ruteo. */
        productoDe: Map<String, String?> = emptyMap(),
        /** hz:15ec4b14:D25: la nota de la cuenta, ya en un renglón ([com.avoqado.pos.core.domain.printing.notaParaCocina]). */
        nota: String? = null,
    ): KdsComanda {
        val sourceKey = folio(origen, plan.stationId)
        // D40 (Codex r1 #6, r2 #1, r3 #1): la nota de cada parte infla el mensaje y el receptor corta arriba de 64 KB sin acuse. Se
        // mide el mensaje REAL; si con notas no cabe, viaja SIN las notas de las partes y con los renglones que sólo se separaron por
        // ellas otra vez juntos, con la MISMA regla del ruteo: queda idéntico al de antes de D40 (el papel y la comanda que arma el
        // SERVIDOR sí las llevan). Si aun así no cabe, es el mismo mensaje que ya no cabía antes.
        val conNotas = armarComanda(plan, venueId, deviceId, sourceKey, orderNumber, orderType, orderId, createdAtMillis, curso, nota)
        if (plan.lines.none { l -> l.modifiers.any { sinNota(it) != it } } ||
            com.avoqado.pos.core.data.lan.KdsLanProtocol.encode(conNotas).toByteArray(Charsets.UTF_8).size <= TOPE_DEL_MENSAJE_CON_NOTAS_BYTES
        ) return conNotas
        val sinNotas = plan.copy(lines = juntarSinNotas(plan.lines, productoDe))
        return armarComanda(sinNotas, venueId, deviceId, sourceKey, orderNumber, orderType, orderId, createdAtMillis, curso, nota)
    }

    /**
     * D40: los renglones sin las notas de sus partes, juntos otra vez con la regla de `PrintRoutingEngine.consolidationKey` (el
     * producto por id —o por nombre si no tiene—, el conjunto de extras ordenado y la nota del artículo), en el orden en que
     * aparecieron. Los de preparación por producto no se juntan: el ruteo ya los separa uno por renglón del carrito.
     */
    internal fun juntarSinNotas(lineas: List<ConsolidatedLine>, productoDe: Map<String, String?>): List<ConsolidatedLine> {
        val juntas = LinkedHashMap<Any, ConsolidatedLine>()
        lineas.forEachIndexed { i, l ->
            val sinNotas = l.copy(modifiers = l.modifiers.map(::sinNota).sorted())
            if (l.serviceCourse?.preparationVersion == 1) {
                juntas["prep#$i"] = sinNotas
                return@forEachIndexed
            }
            val producto = l.orderItemIds.firstNotNullOfOrNull { productoDe[it] }
            val llave = listOf(if (!producto.isNullOrEmpty()) "id:$producto" else "nm:${l.productName}", sinNotas.modifiers, l.notes,
                l.productName.takeIf(::dicePeso)) // hz:a9657299:D1: como el ruteo
            juntas[llave] = juntas[llave]?.let { j -> j.copy(quantity = j.quantity + l.quantity, orderItemIds = j.orderItemIds + l.orderItemIds) }
                ?: sinNotas
        }
        return juntas.values.toList()
    }

    private fun armarComanda(
        plan: TicketPlan, venueId: String, deviceId: String, sourceKey: String, orderNumber: String, orderType: String,
        orderId: String?, createdAtMillis: Long, curso: String?, nota: String?,
    ): KdsComanda {
        return KdsComanda(
            venueId = venueId,
            deviceId = deviceId,
            sourceKey = sourceKey,
            stationId = requireNotNull(plan.stationId) { "un plan sin estación no se empuja" },
            orderNumber = orderNumber,
            orderType = orderType,
            orderId = orderId,
            createdAtMillis = createdAtMillis,
            preparationVersion = if (plan.lines.any { it.serviceCourse?.preparationVersion == 1 }) 1 else 0,
            items = plan.lines.mapIndexed { i, l ->
                KdsComandaItem(
                    id = l.orderItemIds.firstOrNull() ?: "$sourceKey#$i", productName = l.productName, quantity = l.quantity,
                    modifiers = l.modifiers, notes = l.notes, course = curso,
                    serviceCourse = l.serviceCourse, externalId = l.externalId, orderPromotionId = l.orderPromotionId,
                    preparation = if (l.serviceCourse?.preparationVersion == 1)
                        com.avoqado.pos.kds.domain.PreparationCounts.initial(l.quantity, l.serviceCourse.kind == "STANDARD") else null,
                )
            },
            notaDeLaCuenta = nota,
        )
    }

    /**
     * La config CONGELADA de un trabajo de impresión, con sus estaciones de respaldo marcadas (`respaldoLocal`).
     * `ComandaPrinter` lee la marca; `TrabajoPendiente` la conserva para los reintentos.
     */
    fun conRespaldo(config: PrintConfig, respaldo: Collection<String>): PrintConfig {
        if (respaldo.isEmpty()) return config
        return config.copy(stations = config.stations.map { if (it.id in respaldo) it.copy(respaldoLocal = true) else it })
    }

    /**
     * «Volver a imprimir» con la config VIGENTE sin olvidar qué estaciones iban de respaldo. La que ya tiene impresora sale en la suya
     * (hz:fb02e3e1:D5): con la marca, `ComandaPrinter` la ignoraba y usaba la de la default.
     */
    fun heredarRespaldo(de: PrintConfig, en: PrintConfig): PrintConfig {
        val sinImpresora = en.stations.filter { it.printerId == null }.map { it.id }.toSet()
        return conRespaldo(en, de.stations.filter { it.respaldoLocal && it.id in sinImpresora }.map { it.id })
    }

    /** Encabezado de la hoja de respaldo (spec §5). La impresora lo pone en mayúsculas. */
    fun encabezadoDeRespaldo(estacion: String): String = "RESPALDO · $estacion · pantalla sin conexión"

    /**
     * El folio de la comanda — espejo EXACTO del servidor (`kitchenTicketPlanning.ts`: `originKeyFor` +
     * `:${destino ?? 'none'}`). Mostrador: `sale:<Order.externalId>`; mesa: `round:<roundKey>`. Si no coincidieran, la
     * marca quedaría huérfana y la cocina vería la comanda en papel Y en pantalla (M-6 de la 3.1): nunca se pierde.
     */
    fun folio(origen: String, stationId: String?): String = "$origen:${stationId ?: "none"}"

    data class MarcaDePapel(val sourceKey: String, val stationId: String, val label: String)

    /**
     * Las marcas `FALLBACK_PRINTED` de [respaldo]: las estaciones que SÍ salieron en papel.
     *
     * 🔴 La que NO salió no se marca: al volver la red, la pantalla la muestra (tarde, pero la cocina se entera). Marcar
     * antes de imprimir y que el papel no salga escondería una comanda que nadie vio.
     *
     * @param origen `sale:<externalId>` o `round:<roundKey>`; `null` = no se sabe el folio ⇒ no se marca nada.
     */
    fun marcasDeRespaldo(
        respaldo: List<String>,
        config: PrintConfig,
        origen: String?,
        label: String,
    ): List<MarcaDePapel> {
        if (origen == null) return emptyList()
        return respaldo.filter { id -> config.stations.any { it.id == id } }.map { id -> MarcaDePapel(folio(origen, id), id, label) }
    }

    /**
     * La línea que la banda de «Sin conexión» agrega (3.5, D11): sin red, estas estaciones salen en papel SI LA PANTALLA
     * NO CONTESTA por el WiFi. En el orden de la config (el servidor ya la manda por `displayOrder`). `null` = no hay
     * estaciones «sólo pantalla».
     */
    fun avisoSinRed(config: PrintConfig): String? {
        val nombres = config.stations.filter { esSoloPantalla(it) }.map { it.name }
        if (nombres.isEmpty()) return null
        return "Las comandas de ${lista(nombres)} salen en papel si la pantalla no contesta"
    }

    /**
     * Racha (D11): tras 3 entregas seguidas sin acuse a una estación, se dice fijo — con o sin internet. `null` = ninguna.
     *
     * 🔴 I1 de la revisión de la Task 10: sólo nombra estaciones ACTIVAS con pantalla (mismo predicado que decide a
     * quién se empuja, [planesConPantalla]). Si el dueño apaga la pantalla de una estación después de que la caja
     * avisó, esa estación ya no vuelve a acusar — sin este filtro el aviso se quedaría pegado para siempre aunque ya
     * no haya pantalla que alcanzar.
     */
    fun avisoDeRacha(sinAlcance: Set<String>, config: PrintConfig): String? {
        val nombres = config.stations.filter { it.id in sinAlcance && it.active && it.hasKitchenDisplay }.map { it.name }
        if (nombres.isEmpty()) return null
        return if (nombres.size == 1) {
            "La pantalla de ${nombres.single()} no se alcanza por el WiFi"
        } else {
            "Las pantallas de ${lista(nombres)} no se alcanzan por el WiFi"
        }
    }

    /**
     * D6 de Flautas (20-nov, opción B del founder «como Square y Toast», simplificada tras Codex r7): las pantallas de cocina
     * que el SERVIDOR no ve conectadas (no han pedido su tablero en 90 s). Los nombres los manda el servidor, de SU
     * configuración: aquí sólo se arma el texto. Dice sólo lo que se sabe: no promete entrega (lo que salió en papel de
     * respaldo no vuelve a la pantalla) ni habla del WiFi del local (eso es [avisoDeRacha]). `null` = ninguna.
     */
    fun avisoDePantallasSinInternet(nombres: List<String>): String? = when (nombres.size) {
        0 -> null
        1 -> "La pantalla de cocina de ${nombres.single()} no está conectada a internet"
        else -> "Las pantallas de cocina de ${lista(nombres)} no están conectadas a internet"
    }

    private fun lista(nombres: List<String>): String =
        if (nombres.size == 1) nombres.single() else nombres.dropLast(1).joinToString(", ") + " y " + nombres.last()
}
