package com.avoqado.pos.loyalty.data

import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.pos.data.model.pedidoDelAlta
import com.avoqado.pos.pos.presentation.cart.CartState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/*
 * Tarjeta de sellos fase 2, rumbo A (hz:ca384958:D3): la caja NO calcula el premio combo. Le pregunta al SERVIDOR
 * (`POST /mobile/venues/:venueId/orders/stamp-reward-quote`, el alta deshecha) y pinta lo que contesta. Todo en centavos.
 * Campos con default: un SERVIDOR que agregue algo no tumba la lectura.
 */

/** El dinero de la cotización: lo que la caja pinta y, tal cual, lo que manda al alta. */
@Serializable
data class DesgloseDelCombo(
    val subtotalCents: Int = 0,
    /** Los demás descuentos de la cuenta, ya recalculados por el SERVIDOR (un % de cuenta sobre lo que queda tras el premio). */
    val otrosDescuentosCents: Int = 0,
    /** El importe del premio: el `stampRewardExpectedDiscount` del alta. */
    val rewardCents: Int = 0,
    /** Lo que falta cobrar, sin propina ni redondeo: el `stampRewardExpectedTotal` del alta. */
    val totalCents: Int = 0,
)

@Serializable
data class RegaloDelCombo(val parte: Int = 0, val nombreDeLaParte: String = "", val producto: String = "", val cents: Int = 0)

/** Una parte que le falta a la venta: su producto o su categoría (exactamente uno). */
@Serializable
data class FaltanteDelCombo(val parte: Int = 0, val nombre: String = "", val productId: String? = null, val categoryId: String? = null)

/** «Usar sin …»: las partes que se dejan fuera (lo que viaja como `stampRewardSkipParts`) y el dinero sin ellas. */
@Serializable
data class UsarSinDelCombo(
    val partes: List<ParteQueSeSalta> = emptyList(),
    val desglose: DesgloseDelCombo = DesgloseDelCombo(),
    val regala: List<RegaloDelCombo> = emptyList(),
)

/** La respuesta del SERVIDOR. `aplica:false` + [motivo] = le faltan partes ([faltantes]) o un «no» del canje (ya canjeado, otro cliente…). */
@Serializable
data class RespuestaDeCotizacion(
    val rewardId: String = "",
    val version: String? = null,
    val aplica: Boolean = false,
    val motivo: String? = null,
    val desglose: DesgloseDelCombo = DesgloseDelCombo(),
    val regala: List<RegaloDelCombo> = emptyList(),
    val faltantes: List<FaltanteDelCombo> = emptyList(),
    val usarSin: UsarSinDelCombo? = null,
    /**
     * Codex rumbo A r1 #8: los precios que el SERVIDOR usó y la caja no tenía (formato del 201 del alta). Con alguno, esta cotización no
     * se guarda: el carrito toma los precios y «Cobrar» cotiza otra vez. Un SERVIDOR anterior no lo manda.
     */
    val priceChanges: List<com.avoqado.pos.pos.data.model.CambioDePrecio> = emptyList(),
)

/**
 * La cotización en el carrito (A1): la respuesta ([respuesta]) o, si no la hubo, por qué ([fallo]), con las ENTRADAS con que se pidió
 * ([huella], [huellaDelCombo]) y de qué venta. Vale sólo mientras el carrito siga teniendo esa huella (`CartState.cotizacionVigente`):
 * adoptarla o aceptar «Usar sin …» no la cambia; editar la venta, sí. Nunca se escribe en los campos que el armador manda.
 */
data class CotizacionDelCombo(
    val huella: String,
    val venta: String,
    val rewardId: String,
    val generacion: Long,
    val respuesta: RespuestaDeCotizacion? = null,
    /** Sin respuesta ni «sí» del SERVIDOR: lo que dice el renglón del premio, con «Reintentar» y «Cobrar sin el premio». */
    val fallo: String? = null,
    /** La cajera aceptó «Usar sin …» de ESTA respuesta; cualquier cambio de la venta lo borra (`CartViewModel`). */
    val usarSinAceptado: Boolean = false,
) {
    /** El dinero que manda en la venta: el de «Usar sin …» aceptado, o el del combo completo si aplica. null = nada que cobrar con el premio. */
    val desglose: DesgloseDelCombo?
        get() = respuesta?.let { r -> if (usarSinAceptado) r.usarSin?.desglose else r.desglose.takeIf { r.aplica } }

    /** Con «Usar sin …» aceptado, las partes que viajan como `stampRewardSkipParts`. */
    val partesQueSeSaltan: List<ParteQueSeSalta>? get() = respuesta?.usarSin?.partes?.takeIf { usarSinAceptado && it.isNotEmpty() }
}

/** Lo que contestó la cotización (`OrderRepository.cotizarCombo`). */
sealed interface ResultadoDeCotizacion {
    data class Lista(val respuesta: RespuestaDeCotizacion) : ResultadoDeCotizacion

    /** Sin red, sin respuesta en 8 s, 5xx, 429: «Reintentar» o «Cobrar sin el premio». [sinRed] decide el texto. */
    data class SinRespuesta(val sinRed: Boolean) : ResultadoDeCotizacion

    /** Un «no» del alta (precio cambiado, plan, sucursal…): su mensaje y los precios nuevos, si los trae. */
    data class Rechazo(val mensaje: String, val cambiosDePrecio: List<com.avoqado.pos.pos.data.model.CambioDePrecio>) : ResultadoDeCotizacion
}

/** El renglón del premio cuando la cotización no contestó por el SERVIDOR (con red). */
const val COMBO_SIN_CALCULAR = "No se pudo calcular el premio"
const val COMBO_CALCULANDO = "Calculando el premio…"
const val COMBO_SIN_PRODUCTOS = "Agrega productos: se calcula al cobrar"
const val COMBO_CARRITO_VIEJO = "Este carrito es de una versión anterior: vuelve a agregar los productos para usar el premio"

/** A3: la venta dejó de tener su cotización dentro del cobro (la restauró el saldo, cambiaron precios): el cobro se cierra. */
const val COMBO_TOCA_COBRAR_OTRA_VEZ = "Toca «Cobrar» otra vez"

/** El 409 `ORDER_TOTAL_CHANGED` de una venta con combo sin precios que tomar (Codex rumbo A r1 #1): se cotiza otra vez. */
const val COMBO_TOTAL_CAMBIO = "El total cambió. $COMBO_TOCA_COBRAR_OTRA_VEZ."

/** Por qué el combo no se cotiza todavía (el renglón lo dice), o null. */
fun comboNoSeCotiza(s: CartState): String? = when {
    s.items.none { it.type is com.avoqado.pos.pos.data.model.CartItemType.ProductItem } -> COMBO_SIN_PRODUCTOS
    s.carritoDeVersionAnterior -> COMBO_CARRITO_VIEJO
    else -> null
}

/**
 * Lo que dice el renglón del premio combo bajo su nombre, en lugar del monto (A3/A4): sin productos, carrito viejo, por qué no contestó la
 * cotización, o el «no» del SERVIDOR (le faltan partes). null = dice un monto («Calculando…», el premio, «Se calcula al cobrar»).
 */
fun avisoDelCombo(s: CartState, calculando: Boolean): String? = when {
    !s.premioEsCombo || calculando -> null
    s.items.none { it.type is com.avoqado.pos.pos.data.model.CartItemType.ProductItem } -> COMBO_SIN_PRODUCTOS
    !s.premioAplica -> null
    else -> comboNoSeCotiza(s) ?: s.cotizacionVigente?.fallo ?: s.comboPorDecidir?.let { it.motivo ?: "No aplica a esta venta" }
}

/**
 * El cuerpo de la cotización: el del alta (mismo armador, [pedidoDelAlta]) sin lo del pago, sin llave, sin «Usar sin …» y sin el total
 * que vio el cliente (S6: D7 no entra a la cotización). Los precios vistos de los extras viajan con la misma condición que en el alta
 * del combo: todos los renglones completos. A4: sin esperar a [com.avoqado.pos.pos.data.model.RevisionDelTotal]; el SERVIDOR que contesta
 * la cotización ya los lee y revisa el total.
 */
internal fun cuerpoDeLaCotizacion(s: CartState, staffId: String, customerId: String?): String {
    val extras = com.avoqado.pos.pos.data.model.renglonesCompletos(s)
    return OrderRepository.buildCreateOrderPayload(
        request = s.pedidoDelAlta(totalCents = 0),
        staffId = staffId,
        customerId = customerId,
        orderType = s.orderType,
        stampRewardId = s.pendingStampReward?.id,
        preciosDeExtras = extras,
        stampRewardVersion = s.pendingStampReward?.versionSiEsCombo(),
    )
}

/**
 * A2: las ENTRADAS con que el SERVIDOR valora el combo, en texto: el cuerpo del alta (el mismo armador, [pedidoDelAlta]) sin lo del pago,
 * sin notas, sin la hora ni los automáticos quitados de cada producto (hz:2eb4740a:D14: con ellos no lo valora) y sin «Usar sin …», más la
 * definición de cada descuento (también uno dormido). Cambia con cantidades, peso, extras (también de
 * $0), precio a mano, descuentos, cortesías, promociones y su selección, `catalogAt`, vendedor, premio y versión. Lo que devuelve la
 * cotización no entra (adoptarla no la vence). El cliente tampoco: cambiarlo quita el premio (`CartViewModel.elegirCliente`).
 */
internal fun huellaDelCombo(s: CartState): String {
    val premio = s.pendingStampReward
    val cuerpo = OrderRepository.buildCreateOrderPayload(
        request = s.pedidoDelAlta(totalCents = 0).copy(note = null, referralCode = null),
        staffId = s.selectedStaffId,
        orderType = s.orderType,
        stampRewardId = premio?.id,
        preciosDeExtras = true,
        stampRewardVersion = premio?.version,
    )
    val raiz = Json.parseToJsonElement(cuerpo).jsonObject
    val renglones = raiz["items"]?.jsonArray.orEmpty().map { JsonObject(it.jsonObject - "notes" - "modifierNotes" - "addedAt" - "removedAutoDiscounts") }
    val descuentosDeRenglon = s.items.joinToString("|") { "${it.itemDiscountId},${it.itemDiscountType},${it.itemDiscountValue},${it.itemDiscountMax}" }
    return "${JsonObject(raiz + ("items" to JsonArray(renglones)))}#renglones=$descuentosDeRenglon#cuenta=${s.orderDiscount}"
}
