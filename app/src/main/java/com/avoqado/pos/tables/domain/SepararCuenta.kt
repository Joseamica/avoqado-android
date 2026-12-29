package com.avoqado.pos.tables.domain

import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.RondaConLlave
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.math.round

/** hz:14c40593:D4: el código del SERVIDOR cuando ya no se puede deshacer una separación (409 o el rechazo de la cola), y lo que se lee. */
const val SEPARACION_CAMBIO = "SEPARACION_CAMBIO"
const val LA_CUENTA_CAMBIO_DESPUES =
    "La cuenta cambió después de separar. Para unirlas usa «Fusionar cuentas»: se quedan los importes de ahora."

/**
 * hz:14c40593:D4 (A10): el dinero entró a otra cuenta (`cuentaAparte`), la que tiene sus productos: otra tablet la separó, la juntó o la
 * deshizo mientras tanto. null = entró en la que se pidió. [cobro]: el acuse de un `PAY_CASH` o el `payment` de `/pay`.
 */
internal fun cobroEnOtraCuenta(cobro: JsonObject?): String? {
    val aparte = cobro?.get("cuentaAparte") as? JsonObject ?: return null
    return cobroQuedoEn((aparte["orderNumber"] as? JsonPrimitive)?.contentOrNull)
}

internal fun cobroQuedoEn(folio: String?): String =
    "El cobro quedó en ${if (!folio.isNullOrBlank()) "la cuenta #$folio" else "otra cuenta"}. Ábrela desde el plano."

/** Lo mismo, del cuerpo de `/pay`. */
internal fun cobroEnOtraCuenta(cuerpo: String): String? =
    cobroEnOtraCuenta(runCatching { Json.parseToJsonElement(cuerpo).jsonObject["payment"] }.getOrNull() as? JsonObject)

/**
 * hz:3d4be3d8:D3: ¿todo lo rebajado dice de qué renglón es y suma al centavo el descuento de la cuenta? Entonces cada producto ya vale lo suyo
 * sin repartir nada. Uno de toda la cuenta, o de un SERVIDOR que no dice el renglón, no. Sin descuentos, sí.
 */
internal fun OrderDetail.soloDescuentosDeRenglon(): Boolean =
    discounts.all { it.itemId != null } && discounts.sumOf { it.amount.aCentavos() } == discountAmount.aCentavos()

/** hz:14c40593:D4: ¿nada mueve lo que paga cada renglón si se cobra aparte? Sin cargos, IVA aparte ni descuentos de toda la cuenta. */
internal fun OrderDetail.sinAjustes(): Boolean = !conAjustes && soloDescuentosDeRenglon() &&
    serviceChargeAmount == 0.0 && serviceCharges.isEmpty() && addedTaxAmount == 0.0

/**
 * Lo que vale [renglon] si se cobra aparte (centavos): su `parteCents` del SERVIDOR. Una ronda «Por sincronizar» no la trae; en una cuenta
 * sin ajustes vale su precio. null = no se sabe, y nunca se estima.
 */
internal fun OrderDetail.parteDe(renglon: OrderDetailItem): Int? =
    renglon.parteCents ?: round(renglon.total * 100).toInt().takeIf { RondaConLlave.esLlave(renglon.id) && sinAjustes() }

/**
 * La cuenta con sólo estos [renglones], cada uno con su parte: el subtotal y el total son su suma. El descuento y el servicio quedan en $0
 * porque ya van repartidos en cada renglón (siguen en la lista: están aplicados y no se ofrecen otra vez; el de un solo renglón, sólo en la
 * cuenta que lo lleva). Si falta la parte de alguno, el importe queda por confirmar.
 */
internal fun soloEstos(cheque: OrderDetail, renglones: List<OrderDetailItem>): OrderDetail {
    val partes = renglones.map { cheque.parteDe(it) }
    val porConfirmar = null in partes
    val ids = renglones.map { it.id }.toSet()
    val total = if (porConfirmar) 0.0 else partes.sumOf { it ?: 0 } / 100.0
    return cheque.copy(
        items = renglones.zip(partes) { renglon, parte -> if (parte == null) renglon else renglon.copy(total = parte / 100.0, parteCents = parte) },
        subtotal = total, total = total, preBillBalance = null, addedTaxAmount = 0.0,
        discountAmount = 0.0, discounts = cheque.discounts.filter { it.itemId == null || it.itemId in ids }.map { it.copy(amount = 0.0) },
        serviceChargeAmount = 0.0, serviceCharges = cheque.serviceCharges.map { it.copy(amount = 0.0) },
        importePorConfirmar = porConfirmar, conAjustes = !cheque.sinAjustes(),
    )
}

/** La cuenta sin lo que ya se fue a otra ([idos]: ids o llaves). Cuando el SERVIDOR deja de traerlo, manda su lectura tal cual. */
internal fun laCuentaALaVista(cheque: OrderDetail, idos: Set<String>): OrderDetail {
    val quedan = cheque.items.filterNot { it.id in idos || it.externalId in idos }
    return if (quedan.size == cheque.items.size) cheque else soloEstos(cheque, quedan)
}
