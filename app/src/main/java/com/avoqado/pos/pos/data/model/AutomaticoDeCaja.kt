package com.avoqado.pos.pos.data.model

import android.util.Log
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonTransformingSerializer

/**
 * Un descuento que el dueño marcó «se pone solo en la caja» (hz:3d4be3d8:D3). Baja con el catálogo. La [firma] la pone el SERVIDOR
 * y regresa tal cual en la venta; [daysOfWeek] empieza en 0 = domingo y las horas son «HH:mm» del negocio.
 *
 * hz:2eb4740a:D14: es un % ([porCiento]) o un monto por pieza o por kilo ([montoCents]), nunca los dos. [requiere] es lo que la caja tiene
 * que saber además de esto: aquí sólo de quién es la venta (`GRUPO`, para la de un grupo de clientes, [customerGroupId]). Con otra cosa, no
 * la pone. El % de una de grupo baja en [porcentaje], y no en [value], para que una caja anterior no se la ponga a cualquiera.
 */
@Serializable
data class ReglaAutomatica(
    val id: String,
    val name: String,
    val value: Double? = null,
    val montoCents: Int? = null,
    val customerGroupId: String? = null,
    val porcentaje: Double? = null,
    @Serializable(with = ListaONada::class)
    val requiere: List<String> = emptyList(),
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
) {
    init {
        require(customerGroupId == null || value == null) { "la regla $id es de un grupo y trae su % donde las de todos" }
        require((porCiento == null) != (montoCents == null)) { "la regla $id trae % y monto, o ninguno" }
        require(montoCents == null || montoCents > 0) { "la regla $id trae un monto de $montoCents centavos" }
        require(requiere == listOfNotNull("GRUPO".takeIf { customerGroupId != null })) { "la regla $id pide $requiere" }
    }

    val porCiento: Double? get() = if (customerGroupId == null) value else porcentaje
}

/** `null` es lo mismo que una lista vacía o que no venga. */
internal object ListaONada : JsonTransformingSerializer<List<String>>(ListSerializer(String.serializer())) {
    override fun transformDeserialize(element: JsonElement): JsonElement = if (element is JsonNull) JsonArray(emptyList()) else element
}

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
