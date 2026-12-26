package com.avoqado.pos.transactions.data.model

import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.transactions.data.AssociatedRefundItem
import kotlinx.serialization.Serializable

/**
 * hz:801a9cf9:D2: un producto que se pagó entre varios cobros de la misma cuenta se devuelve en UNA devolución. El SERVIDOR reparte
 * (`refund/preview`), la hoja lo enseña y al confirmar regresa las mismas partes: si algo cambió mientras tanto, contesta 409 y no
 * escribe nada. La app no reparte: no sabe cuánto le queda a los otros cobros.
 */
@Serializable
data class RefundPreview(
    val totalCents: Int = 0,
    /** `null` = no se puede repartir ([reason]: falta una tarjeta de la terminal, la cuenta sigue abierta o no alcanza). */
    val parts: List<RefundPreviewPart>? = null,
    val reason: String? = null,
    /** Lo que falta para cubrir lo elegido, cuando no se puede repartir. */
    val missingCents: Int = 0,
    /** La propina que regresaría con «Incluir propina», y si la casilla arranca marcada. */
    val tipAvailableCents: Int = 0,
    val tipDefault: Boolean = false,
) {
    /**
     * Las partes que hay que confirmar; `null` si no hay reparto o si es la devolución de siempre: todo sale del cobro abierto, o lo
     * elegido cabe en él y el reparto no lo cuenta (se devuelve por su propio camino).
     */
    fun partesPorConfirmar(cobroAbierto: String, cabeEnEsteCobro: Boolean): List<RefundPreviewPart>? {
        val delAbierto = parts?.any { it.paymentId == cobroAbierto } == true
        return parts?.takeUnless { it.isEmpty() || (if (delAbierto) it.size == 1 else cabeEnEsteCobro) }
    }
}

@Serializable
data class RefundPreviewPart(
    val paymentId: String,
    val saleCents: Int,
    val tipCents: Int = 0,
    val method: String? = null,
    /** El nombre propio de la forma de pago; sin él, el de siempre de [method]. */
    val label: String? = null,
    val refundToGiftCardBalance: Boolean = false,
) {
    val nombre: String get() = label?.takeIf { it.isNotBlank() } ?: PaymentMethodDisplay.label(method)

    fun paraEnvio(conPropina: Boolean) = RefundPart(paymentId, saleCents, if (conPropina) tipCents else 0)
}

/** Una parte tal como viaja al confirmar. */
@Serializable
data class RefundPart(val paymentId: String, val saleCents: Int, val tipCents: Int)

/** Lo que se le preguntó al SERVIDOR: con otra selección u otro destino, la respuesta anterior ya no vale. */
data class PedidoDeReparto(val items: List<AssociatedRefundItem>, val aSaldo: Boolean)

sealed interface Reparto {
    data class Listo(val vista: RefundPreview) : Reparto

    /** [mensaje]: lo que contestó el SERVIDOR; `null` = no contestó, y se vuelve a preguntar solo. */
    data class Fallo(val mensaje: String?) : Reparto
}

/**
 * Qué falta para confirmar, según el reparto (`null` = nada). [reparto] nulo = todavía no contesta. Lo que cabe en el cobro abierto sale
 * como siempre aunque la vista previa falle: nadie se queda sin reembolsar por ella.
 */
fun faltaPorElReparto(reparto: Reparto?, cabeEnEsteCobro: Boolean, aviso: () -> String): String? = when {
    reparto == null -> "Calculando de qué cobro sale…"
    reparto is Reparto.Listo && !reparto.vista.parts.isNullOrEmpty() || cabeEnEsteCobro -> null
    reparto is Reparto.Fallo -> reparto.mensaje ?: "No se pudo calcular de qué cobro sale cada parte. Se intenta otra vez solo."
    reparto is Reparto.Listo && reparto.vista.reason == "NOT_ENOUGH" -> with(reparto.vista) {
        "Lo elegido suma ${formatMoney(totalCents / 100.0)} y así sólo se pueden devolver ${formatMoney((totalCents - missingCents) / 100.0)} " +
            "de esta cuenta. Quita productos o hazlo por importe."
    }
    else -> aviso()
}

/** Si todo salió de OTROS cobros, en la venta abierta no queda rastro del reembolso: el detalle lo dice. `null` = salió también de ella. */
fun avisoSiSalioDeOtro(partes: List<RefundPreviewPart>?, cobroAbierto: String): String? =
    partes?.takeIf { lista -> lista.isNotEmpty() && lista.none { it.paymentId == cobroAbierto } }
        ?.let { lista -> "Reembolso emitido. Salió de otro cobro de esta cuenta: ${lista.joinToString { it.nombre }}." }

/** Qué pasa con el dinero de esa parte: cada cobro regresa por su medio y la cajera tiene que saber cuál entrega ella. */
fun leyendaDeLaParte(parte: RefundPreviewPart, aSaldo: Boolean): String = when {
    parte.refundToGiftCardBalance -> "Regresa a su tarjeta de regalo."
    aSaldo -> "Queda como saldo a favor."
    parte.method == "CASH" -> "Sale de la caja."
    parte.method == "BANK_TRANSFER" || parte.method == "TRANSFER" -> "Tú le haces la transferencia."
    else -> "Devuélveselo tú por ese mismo medio."
}
