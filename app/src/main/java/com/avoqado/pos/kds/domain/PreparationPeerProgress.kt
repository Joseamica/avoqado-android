package com.avoqado.pos.kds.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json

/** Additive LAN contract. These projections never create orders or adopt another employee's outbox. */
@Serializable
data class PreparationPeerItem(
    val sourceKey: String, val externalId: String, val stationId: String? = null,
    val quantity: Int, val expectedRevision: Int, val before: PreparationCounts,
) {
    val stableKey get() = "${sourceKey.length}:$sourceKey:${externalId.length}:$externalId:${stationId.orEmpty()}"
}

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class PreparationPeerProgress(
    @SerialName("v") val version: Int = 1,
    val op: String = "preparation_progress",
    val venueId: String, val deviceId: String, val staffId: String,
    val deliveryId: String, val intentId: String,
    val phase: String = "ACTION",
    val action: PreparationAction, val quantity: Int,
    val from: PreparationState? = null, val reason: String? = null,
    val items: List<PreparationPeerItem>,
    /** hz:15ec4b14:D25: la nota de la cuenta al liberar ([notaPorWifi]). La pantalla contesta si es la que enseña; sin nota no viaja. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val nota: String? = null,
) {
    fun validate() {
        require(version in 1..2 && (!action.priority || version == 2) && op == "preparation_progress" && phase in setOf("ACTION", "ACKED", "REJECTED"))
        require(listOf(venueId, deviceId, staffId, deliveryId, intentId).all { it.isNotBlank() && it.length <= 200 })
        require(quantity > 0 && items.size in 1..20 && items.map { it.stableKey }.distinct().size == items.size)
        items.forEach {
            require(it.sourceKey.isNotBlank() && it.externalId.isNotBlank() && it.expectedRevision in 0 until Int.MAX_VALUE)
            require(it.before.validFor(it.quantity))
            it.before.move(action, quantity, from, reason, intentId)
        }
        require(PreparationPeerProtocol.json.encodeToString(serializer(), this).toByteArray(Charsets.UTF_8).size <= 60 * 1024)
    }
}

/** La nota como se compara entre la caja y la pantalla. Recortada: una larguísima no puede impedir que se libere un producto. */
fun notaPorWifi(nota: String?): String? = com.avoqado.pos.core.domain.printing.notaParaCocina(nota)?.take(500)

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class PreparationPeerAck(
    @SerialName("v") val version: Int = 1, val status: String,
    val deliveryId: String, val phase: String, val message: String? = null,
    val displayStations: List<String> = emptyList(),
    /** hz:15ec4b14:D25: esta pantalla enseña la MISMA nota que traía el avance. Sin nota, o en una versión anterior, no se dice. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val nota: Boolean = false,
)

object PreparationPeerProtocol {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    fun acknowledged(line: String?, command: PreparationPeerProgress): Boolean {
        val ack = line?.let { runCatching { json.decodeFromString<PreparationPeerAck>(it) }.getOrNull() } ?: return false
        return ack.version == command.version && ack.status == "ok" && ack.deliveryId == command.deliveryId && ack.phase == command.phase
    }
    fun displayed(line: String?, command: PreparationPeerProgress): Boolean = acknowledged(line, command) &&
        runCatching { json.decodeFromString<PreparationPeerAck>(line!!).displayStations }.getOrDefault(emptyList())
            .contains(command.items.first().stationId)

    /** [displayed], y además enseña la nota de la cuenta. */
    fun ensenaLaNota(line: String?, command: PreparationPeerProgress): Boolean =
        displayed(line, command) && runCatching { json.decodeFromString<PreparationPeerAck>(line!!).nota }.getOrDefault(false)
}

/** Apply only to a known line at the exact predecessor. A different action at the same revision is a conflict. */
fun applyPreparationPeerProgress(saved: PreparationLocalLine, item: PreparationPeerItem,
    command: PreparationPeerProgress): PreparationLocalLine {
    command.validate()
    require(item in command.items)
    require(saved.base.stableKey == item.stableKey && saved.base.quantity == item.quantity &&
        saved.base.serviceCourse?.preparationVersion == 1) { "Este producto no corresponde a la preparación guardada" }
    val prior = saved.effects.firstOrNull { it.intentId == command.intentId }
    val effect = PreparationEffect(command.intentId, item.expectedRevision, command.action, command.quantity, command.from, command.reason)
    if (prior != null) require(prior == effect) { "El identificador de esta acción ya tiene otro contenido" }
    if (command.phase == "REJECTED") return saved.copy(effects = saved.effects.filterNot { it.intentId == command.intentId })
    if (prior != null) return saved
    fun normal(c: PreparationCounts) = if (command.version == 1 && item.before.urgency == null) c.copy(urgency = null) else c
    // Un ACKED es lo que ya confirmó el SERVIDOR. Si la copia guardada es justo la anterior (misma revisión y mismo estado) y sólo hay
    // avances guardados de esa misma revisión, la copia se adelanta a lo confirmado (lo que traería refrescarla del servidor), en vez de
    // rechazarlo en cada pasada. Va ANTES de converger (Codex r5 #3): si después se rechaza el avance propio, la copia ya dice lo confirmado.
    if (command.phase == "ACKED" && saved.base.preparationRevision == item.expectedRevision &&
        normal(saved.base.preparation) == item.before && saved.effects.all { it.expectedRevision == item.expectedRevision }) {
        return saved.copy(base = saved.base.copy(preparationRevision = item.expectedRevision + 1,
            preparation = saved.base.preparation.move(command.action, command.quantity, command.from, command.reason, command.intentId)))
    }
    // QA del conjunto (20-nov): este aparato ya tiene el MISMO avance pendiente (los dos liberan el producto completo, o los dos lo dan
    // por listo) desde la misma revisión Y el mismo estado (Codex r5 #2: un mismo número de revisión puede venir de avances distintos).
    // Converge: se acepta sin cambiar nada, igual que el SERVIDOR (que contesta éxito a la segunda).
    if (saved.effects.any { propio -> convergen(propio, effect, item.before) && runCatching {
            saved.copy(effects = saved.effects.takeWhile { it != propio }).projected()
                .let { antes -> antes.preparationRevision == item.expectedRevision && normal(antes.preparation) == item.before }
        }.getOrDefault(false) }) return saved
    val current = saved.projected()
    require(current.preparationRevision == item.expectedRevision && normal(current.preparation) == item.before) {
        "El estado cambió en otro aparato. Actualiza el producto antes de continuar."
    }
    require(saved.effects.size < 20) { "Conecta para sincronizar las acciones guardadas de este producto" }
    return saved.copy(effects = saved.effects + effect)
}

/**
 * hz:74e85c6b:D2: aplica a [linea] los avances recibidos de otros aparatos que embonan con su estado, de la revisión menor a la mayor y
 * hasta que ninguno avance: pudieron llegar antes que la comanda, o en desorden. El que no embona (adelantado, ya contado, de otro
 * producto o contradictorio) se salta y sigue en su recibo; uno rechazado quita su efecto. Nunca lanza.
 */
fun conciliar(linea: PreparationLocalLine, recibos: List<PreparationPeerProgress>): PreparationLocalLine {
    val rechazados = recibos.filter { it.phase == "REJECTED" }.map { it.intentId }.toSet()
    val porAplicar = recibos.filterNot { it.intentId in rechazados }
        .mapNotNull { recibo -> recibo.items.firstOrNull { it.stableKey == linea.base.stableKey }?.let { it to recibo } }
        .sortedBy { (item, _) -> item.expectedRevision }
    var actual = linea.copy(effects = linea.effects.filterNot { it.intentId in rechazados })
    do {
        val antes = actual
        for ((item, recibo) in porAplicar) actual = runCatching { applyPreparationPeerProgress(actual, item, recibo) }.getOrDefault(actual)
    } while (actual != antes)
    return actual
}

/**
 * Dos avances iguales desde la misma revisión que dejan el producto COMPLETO en su destino (nada retenido tras «Liberar», nada
 * preparando tras «Marcar listo»). Lo parcial no converge: igual que en el SERVIDOR (`accionYaCumplida`), dos «libera 1 de 3» siguen
 * siendo un choque.
 */
internal fun convergen(propio: PreparationEffect, otro: PreparationEffect, antes: PreparationCounts): Boolean {
    if (propio.expectedRevision != otro.expectedRevision || propio.action != otro.action || propio.quantity != otro.quantity ||
        propio.from != otro.from) return false
    val despues = runCatching { antes.move(otro.action, otro.quantity, otro.from, otro.reason, otro.intentId) }.getOrNull() ?: return false
    return when (otro.action) {
        PreparationAction.RELEASE -> despues.HELD == 0
        PreparationAction.READY -> despues.PREPARING == 0
        else -> false
    }
}
