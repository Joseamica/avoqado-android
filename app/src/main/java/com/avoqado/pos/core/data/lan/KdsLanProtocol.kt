package com.avoqado.pos.core.data.lan

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Etapa 3 del KDS, fase 3.5 — la operación `comanda` sobre la red local (spec §6, ruling D4). Su propio tipo de
 * mensaje: `LeaseRequest`/`LeaseResponse` quedan intactos y `PROTOCOL_VERSION` NO sube — un aparato viejo decodifica
 * `{"v":1,"op":"comanda",…}` como `LeaseRequest` (ignora lo que no conoce) y contesta «Operación desconocida: comanda»,
 * que aquí es SIN ACUSE ⇒ la caja imprime el papel de respaldo. Compatibilidad sin negociar nada.
 *
 * Espejo EXACTO en avoqado-ios: Services/LAN/KdsLanProtocol.swift. Los JSON literales de `KdsLanProtocolTest` son el
 * contrato. Kotlin manda los nulos EXPLÍCITOS (`encodeDefaults = true`, el mismo `json` del hub); Swift los omite.
 */
object KdsLanProtocol {

    const val OP_COMANDA = "comanda"

    private val json get() = LeaseProtocol.json

    fun encode(comanda: KdsComanda): String = json.encodeToString(KdsComanda.serializer(), comanda)

    fun encode(ack: KdsComandaAck): String = json.encodeToString(KdsComandaAck.serializer(), ack)

    fun decodeComanda(line: String): KdsComanda? =
        runCatching { json.decodeFromString(KdsComanda.serializer(), line.trim()) }.getOrNull()

    fun decodeAck(line: String): KdsComandaAck? =
        runCatching { json.decodeFromString(KdsComandaAck.serializer(), line.trim()) }.getOrNull()

    /** Sólo el `op` de una línea, sin decodificar el resto: con esto rutea el transporte. `null` = ilegible o sin `op`. */
    fun opDe(line: String): String? =
        runCatching { json.parseToJsonElement(line.trim()).jsonObject["op"]?.jsonPrimitive?.content }.getOrNull()

    /**
     * 🔴 Acuse = SÓLO `{"v":1,"status":"ok","sourceKey":<el mismo>}`. Un error, otro folio, otra versión, basura o nada
     * son «sin acuse» ⇒ papel. Un acuse laxo escondería una comanda que nadie vio: la respuesta de un aparato viejo, o
     * la de otra entrega que se cruzó.
     */
    fun esAcuse(line: String?, sourceKey: String, preparationVersion: Int = 0,
        /** hz:15ec4b14:D25: la comanda lleva la nota de la cuenta: una pantalla que no la enseña no cuenta como enterada ⇒ papel. */
        conNota: Boolean = false): Boolean {
        val ack = line?.let { decodeAck(it) } ?: return false
        return ack.version == LeaseProtocol.PROTOCOL_VERSION && ack.status == LeaseProtocol.STATUS_OK && ack.sourceKey == sourceKey &&
            (preparationVersion == 0 || ack.preparationVersion == preparationVersion) && (!conNota || ack.nota)
    }

    fun acuse(sourceKey: String, preparationVersion: Int = 0, conNota: Boolean = false) = KdsComandaAck(status = LeaseProtocol.STATUS_OK,
        sourceKey = sourceKey, preparationVersion = preparationVersion.takeIf { it > 0 }, nota = conNota)

    /**
     * hz:74e85c6b:D2: la comanda tardía lleva la hora y el estado de cada producto y puede pasar del tope de una línea
     * ([LineaAcotada.MAX_BYTES]). Se parte por productos con el mismo folio —la pantalla los une— y cuenta como recibida cuando acusa
     * TODAS las partes. Sólo la que se cierra producto por producto: en una de un solo «Listo», cerrarla con la mitad escondería el
     * resto. Ésa va entera, y si lo que no cabe es la hora, sin ella: al hacerla sí cabía.
     */
    fun partesQueCaben(comanda: KdsComanda, tope: Int = LineaAcotada.MAX_BYTES - 1): List<KdsComanda> = when {
        cabe(comanda, tope) -> listOf(comanda)
        comanda.preparationVersion != 1 -> listOf(comanda.copy(haceMillis = null))
        comanda.items.size < 2 -> listOf(comanda)
        else -> comanda.items.chunked((comanda.items.size + 1) / 2).flatMap { partesQueCaben(comanda.copy(items = it), tope) }
    }

    /** Lo que pasa de una línea, la otra punta lo corta sin contestar: por más que se le mande, nunca llega. */
    fun cabe(comanda: KdsComanda, tope: Int = LineaAcotada.MAX_BYTES - 1): Boolean = encode(comanda).toByteArray().size <= tope

    fun rechazo(mensaje: String) = KdsComandaAck(status = LeaseProtocol.STATUS_ERROR, message = mensaje)
}

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class KdsComandaItem(
    /** `ConsolidatedLine.orderItemIds.first()`, o `"<sourceKey>#<idx>"` si no hay. Sólo para mostrar y para UNIR cursos. */
    val id: String,
    val productName: String,
    val quantity: Int,
    val modifiers: List<String> = emptyList(),
    val notes: String? = null,
    /** KDS 3.6: el tiempo del platillo («Aperitivos»); `null` = sin tiempo. Swift lo OMITE cuando es nil. */
    val course: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val serviceCourse: com.avoqado.pos.pos.data.model.ServiceCourseSnapshot? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val externalId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val orderPromotionId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val preparation: com.avoqado.pos.kds.domain.PreparationCounts? = null,
    /**
     * hz:74e85c6b:D2, sólo en una comanda tardía: la revisión de [preparation], que ahí es lo CONFIRMADO que sabe la caja. Lo que falta
     * sincronizar llega por su propio mensaje (`preparation_progress`): dentro de la comanda, su rechazo no tendría a quién avisarle.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val preparationRevision: Int = 0,
    /** «Llegó tarde». La pone SÓLO la pantalla al guardar (`KdsTicketsLocalesStore.unir`); lo que diga el mensaje se ignora. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val tardia: Boolean = false,
    /**
     * hz:15ec4b14:D25: la nota de la CUENTA ([KdsComanda.notaDeLaCuenta]), no la del platillo ([notes]). La pone SÓLO la pantalla al guardar, en
     * todos: así sigue ahí si se quita un platillo o si se unen dos tiempos. En el mensaje va una vez: repetida, una nota larga no cabría.
     */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val notaDeLaCuenta: String? = null,
)

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class KdsComanda(
    @SerialName("v") val version: Int = LeaseProtocol.PROTOCOL_VERSION,
    val op: String = KdsLanProtocol.OP_COMANDA,
    val venueId: String,
    /** El emisor (el `deviceId` del outbox de la caja). */
    val deviceId: String,
    /** El folio de la comanda — el MISMO del servidor (`KitchenDeliveryPolicy.folio`). */
    val sourceKey: String,
    val stationId: String,
    val orderNumber: String,
    /** Texto para mostrar arriba: «En el local», «Mesa 8». El tiempo va en cada renglón ([KdsComandaItem.course]). */
    val orderType: String,
    val orderId: String? = null,
    val createdAtMillis: Long,
    val items: List<KdsComandaItem>,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val preparationVersion: Int = 0,
    /** hz:74e85c6b:D2: cuánto hace que se mandó a cocina. Una duración: no depende del reloj de cada aparato. `null` = llega en vivo. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val haceMillis: Long? = null,
    /** hz:15ec4b14:D25: la nota de la cuenta («alérgico a la nuez»). Sin nota no viaja y el mensaje es el de siempre. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val notaDeLaCuenta: String? = null,
) {
    val llevaNota: Boolean get() = notaDeLaCuenta != null
}

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class KdsComandaAck(
    @SerialName("v") val version: Int = LeaseProtocol.PROTOCOL_VERSION,
    val status: String,
    val sourceKey: String? = null,
    val message: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val preparationVersion: Int? = null,
    /** hz:15ec4b14:D25: esta pantalla enseña la nota de la cuenta que venía. Una versión anterior no lo dice. */
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val nota: Boolean = false,
)
