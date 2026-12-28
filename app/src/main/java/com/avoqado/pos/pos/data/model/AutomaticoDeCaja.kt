package com.avoqado.pos.pos.data.model

import android.util.Log
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder

/**
 * Un descuento en % que el dueño marcó «se pone solo en la caja» (hz:3d4be3d8:D3). Baja con el catálogo. La [firma] la pone el SERVIDOR
 * y regresa tal cual en la venta; [daysOfWeek] empieza en 0 = domingo y las horas son «HH:mm» del negocio.
 */
@Serializable
data class ReglaAutomatica(
    val id: String,
    val name: String,
    val value: Double,
    val priority: Int = 0,
    val scope: String,
    val productIds: List<String> = emptyList(),
    val categoryIds: List<String> = emptyList(),
    val validFrom: String? = null,
    val validUntil: String? = null,
    val daysOfWeek: List<Int> = emptyList(),
    val timeFrom: String? = null,
    val timeUntil: String? = null,
    val firma: String,
)

/**
 * Lo que bajó en UNA respuesta del catálogo: las reglas y la hora del SERVIDOR ([catalogAt]), en pareja con los dos relojes del aparato
 * cuando SALIÓ la petición: el monótono ([arranque] + [transcurridoAlBajar]) y el de pared ([relojDelAparatoAlBajar]). Sólo valen en
 * [venueId]: quien las usa compara con su sucursal, porque la firma de otro negocio no sale de esta caja.
 */
@Serializable
data class AutomaticosGuardados(
    val venueId: String,
    val reglas: List<ReglaAutomatica>,
    val catalogAt: String,
    val arranque: String,
    val transcurridoAlBajar: Long,
    val relojDelAparatoAlBajar: Long,
)

/** Cada regla se lee por separado: una ilegible se salta y no tumba el catálogo. Lo que no es una lista cuenta como que no vino. */
object ReglasLegibles : KSerializer<List<ReglaAutomatica>?> {
    private val delegado = ListSerializer(ReglaAutomatica.serializer()).nullable
    override val descriptor: SerialDescriptor = delegado.descriptor
    override fun deserialize(decoder: Decoder): List<ReglaAutomatica>? {
        val json = decoder as? JsonDecoder ?: return delegado.deserialize(decoder)
        val lista = json.decodeJsonElement() as? JsonArray ?: return null
        return lista.mapNotNull { regla ->
            runCatching { json.json.decodeFromJsonElement(ReglaAutomatica.serializer(), regla) }
                .onFailure { Log.w("📦", "Descuento automático ilegible, se salta: ${it.message}") }
                .getOrNull()
        }
    }
    override fun serialize(encoder: Encoder, value: List<ReglaAutomatica>?) = delegado.serialize(encoder, value)
}
