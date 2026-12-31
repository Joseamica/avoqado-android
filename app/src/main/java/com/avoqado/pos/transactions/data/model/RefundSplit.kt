package com.avoqado.pos.transactions.data.model

import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.core.util.hora12
import com.avoqado.pos.transactions.data.AssociatedRefundItem
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable

/**
 * hz:801a9cf9:D2: un producto que se pagó entre varios cobros de la misma cuenta se devuelve en UNA devolución. El SERVIDOR reparte
 * (`refund/preview`), la hoja lo enseña y al confirmar regresa las mismas partes: si algo cambió mientras tanto, contesta 409 y no
 * escribe nada. La app no reparte: no sabe cuánto le queda a los otros cobros.
 *
 * Lo pagado con tarjeta en NUESTRA terminal se reembolsa primero allá, por importe y como siempre. Aquí se enseña cuál abrir
 * ([terminalCards]) y, cuando la cajera contesta que ese reembolso fue por estos productos, ya sólo sale lo que falta.
 */
@Serializable
data class RefundPreview(
    val totalCents: Int = 0,
    /** Lo que ya había reembolsado la terminal de lo elegido (las que se contestaron con «Sí»). */
    val coveredCents: Int = 0,
    val terminalCards: List<TerminalCard> = emptyList(),
    /** `null` = no se puede repartir ([reason]: falta una tarjeta de la terminal, la cuenta sigue abierta, no alcanza o ya no queda nada). */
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
        // Con algo ya reembolsado en la terminal siempre se confirma por partes: la devolución de siempre sacaría todo otra vez.
        return parts?.takeUnless { it.isEmpty() || coveredCents == 0 && (if (delAbierto) it.size == 1 else cabeEnEsteCobro) }
    }

    /** Lo que falta depende de alguien parado en la terminal: la hoja vuelve a preguntar sola. */
    val esperaALaTerminal: Boolean get() = parts == null && terminalCards.any { it.porAbrir }
}

/** Una tarjeta de la terminal de esta cuenta: todavía por reembolsar allá, o lo que la terminal ya reembolsó. */
@Serializable
data class TerminalCard(
    val paymentId: String,
    val state: String,
    val saleCents: Int,
    val tipCents: Int = 0,
    /** Cabe con lo elegido. Sin caber, lo ya reembolsado sólo se avisa: no se puede descontar. */
    val fits: Boolean = false,
    /** Con [state] RETURNED: cuál reembolso de la terminal es y cuándo fue. */
    val refundPaymentId: String? = null,
    val returnedAt: String? = null,
    val last4: String? = null,
) {
    val porAbrir: Boolean get() = state == "OPEN"
    val yaReembolsada: Boolean get() = state == "RETURNED" && refundPaymentId != null
    /** «¿Fue por este producto?» */
    val sePregunta: Boolean get() = yaReembolsada && fits
    val importe: String get() = formatMoney((saleCents + tipCents) / 100.0)
    /** «Hoy a las 2:05 p. m.», en la hora del negocio; vacío si no se sabe. */
    fun cuandoFue(hoy: java.time.LocalDate = VenueTimeZone.now().toLocalDate()): String {
        val hora = VenueDateTimeFormatter.parseIso(returnedAt)?.let { VenueTimeZone.at(it) } ?: return ""
        val dia = if (hora.toLocalDate() == hoy) "Hoy" else hora.format(DateTimeFormatter.ofPattern("'El' d 'de' MMMM", VenueDateTimeFormatter.SPANISH_MX))
        return "$dia a las ${hora.hora12()}"
    }
    val tarjeta: String get() = "la tarjeta" + last4?.takeIf { it.isNotBlank() }?.let { " •••• $it" }.orEmpty()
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
    /** Sale de la gaveta: el efectivo y un vale que el negocio cuenta como efectivo. Un SERVIDOR anterior no lo manda. */
    val fromDrawer: Boolean? = null,
) {
    val saleDeLaCaja: Boolean get() = fromDrawer ?: (method == "CASH")
    val nombre: String get() = label?.takeIf { it.isNotBlank() } ?: PaymentMethodDisplay.label(method)

    fun paraEnvio(conPropina: Boolean) = RefundPart(paymentId, saleCents, if (conPropina) tipCents else 0)
}

/** Una parte tal como viaja al confirmar. */
@Serializable
data class RefundPart(val paymentId: String, val saleCents: Int, val tipCents: Int)

/** Lo que se le preguntó al SERVIDOR: con otra selección u otro destino, la respuesta anterior ya no vale. */
data class PedidoDeReparto(
    val items: List<AssociatedRefundItem>,
    val aSaldo: Boolean,
    /** Los reembolsos de la terminal que fueron por estos productos. */
    val covers: List<String> = emptyList(),
)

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
    reparto is Reparto.Listo && reparto.vista.reason == "ALL_RETURNED" ->
        "Ya se reembolsó toda la venta. Revisa que lo que lleva inventario haya regresado."
    reparto is Reparto.Listo && !reparto.vista.parts.isNullOrEmpty() || cabeEnEsteCobro -> null
    reparto is Reparto.Fallo -> reparto.mensaje ?: "No se pudo calcular de qué cobro sale cada parte. Se intenta otra vez solo."
    reparto is Reparto.Listo && reparto.vista.reason == "NOT_ENOUGH" -> with(reparto.vista) {
        "${if (coveredCents > 0) "Falta reembolsar" else "Lo elegido suma"} ${formatMoney(totalCents / 100.0)} y así sólo se pueden devolver ${formatMoney((totalCents - missingCents) / 100.0)} " +
            "de esta cuenta. Quita productos o hazlo por importe."
    }
    else -> aviso()
}

/**
 * Lo que falta hacer con las tarjetas de la terminal antes de confirmar (`null` = nada). [hayPartes]: lo demás ya alcanza sin abrir otra.
 * [porVolver]: una se mandó desde aquí y no ha vuelto. Cuenta aunque el SERVIDOR ya no la liste porque lo demás alcanza: si no, saldrían las dos.
 */
fun faltaPorLaTerminal(
    tarjetas: List<TerminalCard>,
    hayPartes: Boolean,
    contesto: (TerminalCard) -> Boolean?,
    porVolver: Boolean,
): String? = when {
    tarjetas.any { it.sePregunta && contesto(it) == null } -> "Contesta si lo que ya se reembolsó de la tarjeta fue por lo que elegiste."
    porVolver -> "Falta que confirmen el reembolso en la terminal. Si allá ya salió, espera: aquí se ve solo. Sólo si lo cancelaron, cierra " +
        "esta pantalla y empieza otra vez."
    !hayPartes && tarjetas.any { it.porAbrir } -> "Abre el reembolso de la tarjeta en la terminal."
    else -> null
}

/** Si todo salió de OTROS cobros, en la venta abierta no queda rastro del reembolso: el detalle lo dice. `null` = salió también de ella. */
fun avisoSiSalioDeOtro(partes: List<RefundPreviewPart>?, cobroAbierto: String): String? =
    partes?.takeIf { lista -> lista.isNotEmpty() && lista.none { it.paymentId == cobroAbierto } }
        ?.let { lista -> "Reembolso emitido. Salió de otro cobro de esta cuenta: ${lista.joinToString { it.nombre }}." }

/**
 * Con qué se devolvió, para quien entrega el dinero. Repartido, cada parte con el importe que SÍ se mandó ([conPropina]) y lo mismo que decía
 * la hoja. Sin repartir, el medio y [porFuera], lo que falta hacer fuera de Avoqado; a saldo a favor lo dice su propio aviso.
 */
fun conQueSeDevuelve(
    partes: List<RefundPreviewPart>?, conPropina: Boolean, escogido: String?, original: String?, nombreDelOriginal: String?, porFuera: String? = null,
): String? = when {
    partes != null -> partes.joinToString("\n") { parte ->
        val importe = parte.paraEnvio(conPropina).let { formatMoneyFromCents(it.saleCents + it.tipCents) }
        "${if (partes.size > 1) "$importe · " else ""}${parte.nombre}. ${leyendaDeLaParte(parte, escogido == DEVOLVER_CON_SALDO)}"
    }
    escogido == DEVOLVER_CON_SALDO -> null
    else -> listOfNotNull(
        (escogido ?: original)?.let { nombreDelOriginal?.takeIf { it.isNotBlank() && escogido == null } ?: PaymentMethodDisplay.label(it) },
        porFuera,
    ).joinToString("\n").ifEmpty { null }
}

/** ¿Alguna parte la entrega una persona fuera de la caja? Lo demás lo mueve Avoqado (tarjeta de regalo, saldo a favor) o sale de la caja. */
fun hayPartePorFuera(partes: List<RefundPreviewPart>, aSaldo: Boolean): Boolean =
    partes.any { !aSaldo && !it.refundToGiftCardBalance && !it.saleDeLaCaja }

/**
 * ¿Algo de esta devolución sale en billetes de la caja? Sólo entonces importa si esa caja ya se contó (hz:d412f812:D4). [quien] =
 * `refundReturnedBy`: un tipo de pago del negocio que cuenta como efectivo también sale de ahí.
 */
fun saleDeLaCaja(partes: List<RefundPreviewPart>?, escogido: String?, original: String?, quien: String?, aTarjetaDeRegalo: Boolean): Boolean = when {
    escogido == DEVOLVER_CON_SALDO -> false
    // Cada parte dice lo suyo: abierta desde su cobro con tarjeta de regalo, la otra parte sí puede salir en billetes.
    partes != null -> partes.any { !it.refundToGiftCardBalance && it.saleDeLaCaja }
    aTarjetaDeRegalo -> false
    escogido != null -> escogido == "CASH"
    else -> original == "CASH" || quien == "CASH_DRAWER"
}

/** Qué pasa con el dinero de esa parte: cada cobro regresa por su medio y la cajera tiene que saber cuál entrega ella. */
fun leyendaDeLaParte(parte: RefundPreviewPart, aSaldo: Boolean): String = when {
    parte.refundToGiftCardBalance -> "Regresa a su tarjeta de regalo."
    aSaldo -> "Queda como saldo a favor."
    parte.saleDeLaCaja -> "Sale de la caja."
    parte.method == "BANK_TRANSFER" || parte.method == "TRANSFER" -> "Tú le haces la transferencia."
    else -> "Devuélveselo tú por ese mismo medio."
}
