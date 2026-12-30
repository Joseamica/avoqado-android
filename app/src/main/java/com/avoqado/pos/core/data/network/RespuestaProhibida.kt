package com.avoqado.pos.core.data.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

/**
 * ¿Un 403 es de NUESTRA API? Nuestro 403 siempre trae JSON con `error` o `message` (`authorizeRole.middleware.ts`); el de un
 * intermediario (Cloudflare, el portal de un WiFi, un proxy corporativo) no. Una sola regla para el [ForbiddenInterceptor]
 * (que decide si es falta de permiso), para la recarga automática de D22 (que decide si se detiene) y para [EnvioConLlave], que
 * la usa con cualquier 4xx: todos los nuestros traen lo mismo (`globalErrorHandler`).
 */
object RespuestaProhibida {
    private val json = Json { ignoreUnknownKeys = true }

    fun esDenegacionPropia(cuerpo: String): Boolean {
        val objeto = objeto(cuerpo) ?: return false
        return objeto.tieneValor("error") || objeto.tieneValor("message")
    }

    /**
     * hz:5fad4f26:D7: ¿es el «no» de `checkPermission` por [permiso]? Sólo ése trae `required` (`checkPermission.middleware.ts`).
     * Otro «no» nuestro (sin acceso al negocio, candado de plan) o un JSON de un intermediario no habla del puesto (Codex r1).
     */
    fun esFaltaDePermiso(cuerpo: String, permiso: String): Boolean =
        (objeto(cuerpo)?.get("required") as? JsonPrimitive)?.takeIf { it.isString }?.content == permiso

    /**
     * hz:a3cf9914:D28: ¿el «no» es de [permiso] y el SERVIDOR ofrece el PIN de gerente (`overridable`, el campo que lee el
     * [ForbiddenInterceptor])? Sólo entonces un formulario con candado vuelve a pedir el PIN.
     */
    fun esRenovable(cuerpo: String, permiso: String): Boolean =
        esFaltaDePermiso(cuerpo, permiso) && (objeto(cuerpo)?.get("overridable") as? JsonPrimitive)?.booleanOrNull == true

    /**
     * hz:5fad4f26:D7 (Codex r2): ¿el SERVIDOR negó el acceso? La falta de permiso de `checkPermission` (trae `required`) o el
     * rechazo del negocio, con sus textos EXACTOS (`checkPermission`, `requireVenueMembership`, `validateVenueAccess`). Un JSON
     * cualquiera con `message` (un proxy) no cuenta: ése sigue siendo «sin red».
     */
    fun esRechazoDeAcceso(cuerpo: String): Boolean = objeto(cuerpo)?.get("required") != null || esSinAccesoAlNegocio(cuerpo)

    /** hz:4c6cc82a:D19: ¿el «no» es sólo porque esa persona no es de esa sucursal? No habla de la venta ni de su puesto. */
    fun esSinAccesoAlNegocio(cuerpo: String): Boolean = objeto(cuerpo)?.let {
        it["required"] == null && (it["message"] as? JsonPrimitive)?.takeIf { m -> m.isString }?.content in RECHAZOS_DEL_NEGOCIO
    } == true

    /**
     * hz:ddfcd1d0:D5: ¿el «no» es porque la sucursal tiene las ventas apagadas? Lo dice el campo `code` (`ventasApagadas.ts` del
     * SERVIDOR), no el texto: no es falta de permiso y ningún puesto lo arregla.
     */
    fun esVentasApagadas(cuerpo: String): Boolean = codigo(cuerpo) == "VENUE_SALES_DISABLED"

    /** hz:e255fb63:D1: se quiso cambiar un contacto que ya existe y esta persona no ve. Lo dice, con su texto, el formulario que lo mandó. */
    const val CONTACTO_OCULTO = "CONTACTO_OCULTO"
    fun esContactoOculto(cuerpo: String): Boolean = codigo(cuerpo) == CONTACTO_OCULTO

    private fun codigo(cuerpo: String): String? = (objeto(cuerpo)?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * hz:133bb4b6:D4: ¿es el «no» de `validateVenueAccess` del SERVIDOR, el que compara la sucursal de la URL con la del token? Su texto
     * exacto y sin `required`: el de un puesto o de otro middleware no cuenta.
     */
    fun esTokenDeOtraSucursal(cuerpo: String): Boolean {
        val objeto = objeto(cuerpo) ?: return false
        return objeto["required"] == null &&
            (objeto["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content == "No tienes acceso a este venue"
    }

    private val RECHAZOS_DEL_NEGOCIO = setOf(
        "No access to this venue",
        "No tienes acceso a este establecimiento",
        "No tienes acceso a esta sucursal",
        "No tienes acceso a este venue",
    )

    private fun objeto(cuerpo: String): JsonObject? = try {
        json.parseToJsonElement(cuerpo).jsonObject
    } catch (_: Exception) {
        null
    }

    /** Un texto, como lo lee el interceptor (`ForbiddenResponse.error/message: String?`). */
    private fun JsonObject.tieneValor(campo: String): Boolean = (this[campo] as? JsonPrimitive)?.isString == true
}
