package com.avoqado.pos.transactions.data.model

import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio

data class RefundChainRules(val isCredit: Boolean, val options: List<OpcionDeDevolucion>, val blockedReason: String?)

fun refundChainRules(systemKind: String?, method: String?, label: String?, blockedCode: String?): RefundChainRules {
    if (systemKind != "EXCHANGE_CREDIT") return RefundChainRules(false, emptyList(), null)
    val blocked = when {
        blockedCode == "EXCHANGE_CHAIN_NEEDS_TERMINAL" -> TextosCambio.EXCHANGE_CHAIN_NEEDS_TERMINAL
        blockedCode == "EXCHANGE_CHAIN_GIFT_CARD_PENDING" -> TextosCambio.EXCHANGE_CHAIN_GIFT_CARD_PENDING
        blockedCode != null || method.isNullOrBlank() || label.isNullOrBlank() -> TextosCambio.EXCHANGE_SETTLEMENT_UNAVAILABLE
        else -> null
    }
    return RefundChainRules(true, label?.takeIf { it.isNotBlank() }?.let { listOf(OpcionDeDevolucion(null, it)) }
        ?: emptyList(), blocked)
}

/** Un crédito de cambio sale por el medio de su raíz (no viaja nada), salvo el saldo a favor, que viaja tal cual (Codex plan r1 h6). */
fun refundMethodForSubmit(systemKind: String?, selected: String?): String? =
    selected.takeUnless { systemKind == "EXCHANGE_CREDIT" && it != DEVOLVER_CON_SALDO }

/** El bloqueo de la cadena (p. ej. «se devuelve a esa tarjeta en la terminal») no aplica cuando se devuelve a saldo a favor. */
fun bloqueoDeLaCadena(chain: RefundChainRules, escogido: String?): String? = chain.blockedReason.takeUnless { escogido == DEVOLVER_CON_SALDO }

// MARK: - Saldo a favor en «Devolver con» (spec 2026-10-30 §4, §5.5; A3). Espejo exacto de RefundSubmitRules.swift.

const val DEVOLVER_CON_SALDO = "STORE_CREDIT"

/** Los motivos con los que «Sólo saldo a favor» deja devolver como se pagó (LFPC art. 92); el cuarto es «Es por defecto». */
val MOTIVOS_LIBRES_DE_SOLO_SALDO = setOf("ACCIDENTAL_CHARGE", "FRAUDULENT_CHARGE", "CANCELLED_ORDER")

/** «Sólo saldo a favor» rige sólo con las llaves puestas, igual que en el SERVIDOR (D-1); un servidor anterior (`null`) no restringe. */
fun soloSaldoEfectivo(storeCreditOnly: Boolean, storeCreditAvailable: Boolean?): Boolean = storeCreditOnly && storeCreditAvailable == true

/** ¿Se ofrece «Es por defecto»? Con «sólo saldo» y un motivo que restringe (devolución de mercancía, «Otro» o aún sin motivo). */
fun ofrecerEsPorDefecto(soloSaldo: Boolean, reason: String?): Boolean = soloSaldo && reason !in MOTIVOS_LIBRES_DE_SOLO_SALDO

/** ¿«Sólo saldo» deja sólo el saldo a favor? Con un motivo que restringe y sin «Es por defecto». La usa la hoja. */
fun restringe(soloSaldo: Boolean, reason: String?, esPorDefecto: Boolean): Boolean = ofrecerEsPorDefecto(soloSaldo, reason) && !esPorDefecto

/** `defective` del cuerpo: sólo viaja cuando cuenta; sin «sólo saldo» el cuerpo no cambia. */
fun defectoParaEnvio(soloSaldo: Boolean, reason: String?, defective: Boolean): Boolean? =
    true.takeIf { defective && ofrecerEsPorDefecto(soloSaldo, reason) }

/** La excepción que la terminal exige con «sólo saldo» (`storeCreditOnlyException`); `null` = no viaja. */
fun excepcionDeSoloSaldo(soloSaldo: Boolean, reason: String?, defective: Boolean): String? = when {
    !soloSaldo -> null
    reason in MOTIVOS_LIBRES_DE_SOLO_SALDO -> reason
    defective -> "DEFECTIVE"
    else -> null
}

/**
 * La pastilla «Saldo a favor»; `null` = no se pinta. Sin el dato del servidor no aparece; sin las llaves sale en gris con
 * «Pide a Avoqado…» sólo donde aplicaría ([aplica]); sin red, en gris con «El saldo a favor necesita conexión».
 */
fun pastillaDeSaldo(option: StoreCreditOption?, storeCreditAvailable: Boolean?, aplica: Boolean, online: Boolean): OpcionDeDevolucion? = when {
    option == null || storeCreditAvailable == null -> null
    option.available == true -> OpcionDeDevolucion(DEVOLVER_CON_SALDO, TextosCambio.SALDO_A_FAVOR, TextosCambio.SALDO_SIN_RED.takeUnless { online })
    storeCreditAvailable == false && aplica -> OpcionDeDevolucion(DEVOLVER_CON_SALDO, TextosCambio.SALDO_A_FAVOR, TextosCambio.SALDO_PIDE_A_AVOQADO)
    else -> null
}

/**
 * «Devolver con» con el saldo a favor: las pastillas de hoy (o, si no había selector —una tarjeta de la terminal—, la del mismo
 * medio) más «Saldo a favor». Con «sólo saldo» y un motivo que restringe, sólo queda el saldo a favor.
 */
fun opcionesConSaldo(base: List<OpcionDeDevolucion>, original: OpcionDeDevolucion, saldo: OpcionDeDevolucion?, restringe: Boolean):
    List<OpcionDeDevolucion> = when {
    saldo == null -> base
    restringe -> listOf(saldo)
    else -> base.ifEmpty { listOf(original) } + saldo
}

/** Lo escogido, o la primera opción si lo escogido ya no se ofrece (p. ej. al elegir un motivo que restringe). */
fun devolucionEscogida(opciones: List<OpcionDeDevolucion>, escogido: String?): String? =
    if (opciones.isNotEmpty() && opciones.none { it.refundMethod == escogido }) opciones.first().refundMethod else escogido

/** Lo que le falta al saldo a favor para poder mandarse (red, a quién abonar, su teléfono); `null` = nada. Mismo texto que el Cambio. */
fun faltaParaSaldo(online: Boolean, cliente: com.avoqado.pos.transactions.presentation.exchange.ExchangeStoreCreditCustomer?): String? =
    com.avoqado.pos.transactions.presentation.exchange.ExchangeSettlement.storeCreditBlock(online, cliente)

/**
 * ════════════════════════════════════════════════════════════════════════════════════
 * LAS DOS REGLAS DE DINERO DEL FORMULARIO DE REEMBOLSO
 * ════════════════════════════════════════════════════════════════════════════════════
 *
 * Viven FUERA del Composable a propósito. El módulo no tiene Robolectric ni
 * `compose.ui.test`, así que nada puede renderizar la hoja y comprobar un número en
 * pantalla; enterradas en el `onClick` estas dos reglas no las podía ejercitar ninguna
 * prueba. Aquí sí, y son las únicas dos líneas de esa pantalla que deciden cuánto
 * dinero se devuelve.
 */

/**
 * Pesos tecleados por el cajero → centavos enteros, que es lo único que acepta el servidor.
 *
 * 🔴 REDONDEA, no trunca. `(pesos * 100).toInt()` parece equivalente y no lo es: los
 * dobles no representan exacto la mayoría de los importes con centavos, así que
 * `4.35 * 100` vale 434.99999999999994 y truncar devuelve **434** — un centavo de menos,
 * en contra del cliente. Medido sobre los 20 000 importes de $0.01 a $200.00: **1 145
 * se devolverían cortos**. El dashboard web (`Math.round`) e iOS (`Int(round(...))`) ya
 * redondean; truncar era la divergencia de Android.
 */
fun centavosDelImporte(pesos: Double): Int = pesos.aCentavos()

/** «1,500» o «12,345.50»: comas de miles bien puestas. */
private val CON_COMA_DE_MILES = Regex("""[1-9]\d{0,2}(,\d{3})+(\.\d*)?""")

/**
 * Lo tecleado en el campo de importe; null = no es un número. En México la coma es de miles: «1,500» se leía $1.50 y eso se devolvía
 * (hz:bbceb700:D14). Cualquier otra coma sigue siendo la de los centavos («12,50»): hay teclados que no traen el punto.
 */
fun importeTecleado(texto: String): Double? = texto.trim().let { limpio -> // el teclado numérico trae la tecla de espacio
    (if (CON_COMA_DE_MILES.matches(limpio)) limpio.replace(",", "") else limpio.replace(',', '.')).toDoubleOrNull()
}

/**
 * El importe en pesos, ya en los centavos que se mandan. El campo acepta más de dos decimales: con «1.005» la pantalla decía
 * $1.01 y se mandaban 100 centavos (Codex, 3-nov). Resumen, botón y envío salen de esta misma cantidad.
 */
fun importeEnCentavosExactos(pesos: Double): Double =
    // «NaN» e «Infinity» son números para `toDoubleOrNull()`, y `roundToInt()` revienta con NaN.
    if (pesos.isFinite()) centavosDelImporte(pesos) / 100.0 else 0.0

/**
 * Qué mandar en `tipRefundCents` al reembolsar por importe.
 *
 * - `null`  ⇒ el campo NO viaja con valor: el servidor aplica su reparto proporcional
 *             entre venta y propina del cobro original. Es el default.
 * - `0`     ⇒ devuelve sólo la venta y **la propina del mesero queda intacta**.
 *
 * 🔴 El cero es un valor con significado, no «vacío». Colapsarlo a `null` restauraría
 * en silencio el reparto proporcional y le quitaría al mesero una propina que el cajero
 * decidió respetar.
 */
fun tipRefundCentsParaEnvio(paymentTipAmount: Double, includeTip: Boolean): Int? =
    if (paymentTipAmount > 0 && !includeTip) 0 else null

/**
 * Hasta cuánto puede devolver el cajero por importe, según si la propina viaja.
 *
 * - Propina incluida ⇒ todo lo disponible (venta + propina restantes).
 * - Propina desmarcada ⇒ SÓLO la venta restante: con `tipRefundCents = 0` el servidor lee
 *   el importe entero como venta, y un importe que incluya la propina lo rechaza
 *   («Sale portion of refund exceeds original sale amount»). Testarudo, 17-sep-2026: $220
 *   sobre una venta de $200, cinco 400 seguidos y el reembolso salió 4.7 h después por
 *   otro camino.
 *
 * `remainingRefundableSale` lo manda el servidor (aditivo, desde el 21-sep-2026) ya
 * descontadas las devoluciones previas. Un servidor anterior no lo manda: se cae a
 * «disponible − propina», que sin devoluciones previas es exacto y con ellas ofrece de
 * menos, nunca de más — el servidor sigue siendo quien valida.
 */
fun topeReembolsable(
    remainingRefundable: Double,
    remainingRefundableSale: Double?,
    paymentTipAmount: Double,
    includeTip: Boolean,
): Double =
    if (includeTip || paymentTipAmount <= 0) {
        remainingRefundable
    } else {
        (remainingRefundableSale ?: (remainingRefundable - paymentTipAmount)).coerceAtLeast(0.0)
    }

/** Lo que se eligió en la caja, para que la terminal abra con eso (hz:15ec4b14:D7). [amountCents] lleva la propina adentro. */
data class ImporteParaLaTerminal(val amountCents: Int, val tipRefundCents: Int?)

/**
 * Con cuánto se abre en la terminal. `null` = con todo lo que queda, como siempre: no se eligió nada, se eligió todo, o los productos se pagaron
 * entre varios cobros y de éste sale lo que alcance ([avisoDeProductosSobreElTope]). Lo que no vale no llega aquí: [noSeAbreEnLaTerminal].
 *
 * [propinaCents]: `null` = la reparte el SERVIDOR. [todosLosProductos]: van todas las piezas que quedan, sin dejar propina; juntas suman a veces 1 o
 * 2 centavos menos que la venta por el reparto de unidades, y pedirlas «en parte» las rechazaría la terminal que sólo reembolsa completo.
 */
fun importeParaLaTerminal(
    porArticulos: Boolean, importe: Double, propinaCents: Int?, tope: Double, disponible: Double, todosLosProductos: Boolean = false,
): ImporteParaLaTerminal? {
    val centavos = centavosDelImporte(importe) + if (porArticulos) propinaCents ?: 0 else 0
    return ImporteParaLaTerminal(centavos, propinaCents).takeUnless {
        importe <= 0 || importe > tope + 0.001 || centavosDelImporte(disponible) - centavos <= if (todosLosProductos) 2 else 0
    }
}

/**
 * Se eligió algo que no se puede reembolsar ([importe] en $0, o más de lo que queda): la terminal no se abre con otra cosa y el pie dice por qué.
 * [entreVariosCobros]: el producto no cabe porque se pagó en más de un cobro; ahí sí se abre, con lo que quede de éste (hz:0e9fdf20:D16).
 */
fun noSeAbreEnLaTerminal(seEligioAlgo: Boolean, importe: Double, tope: Double, entreVariosCobros: Boolean): Boolean =
    seEligioAlgo && (importe <= 0 || importe > tope + 0.001 && !entreVariosCobros)

/**
 * Las casillas de «Reabastecer existencias» sólo cuentan con «Reembolsar»; a la terminal sólo viaja el importe, y nadie lo decía
 * (hz:89d0c1e8:D5). Con toda la venta devuelta allá, el SERVIDOR regresa solo lo que salió (`reponerLoQueFalta`); con una parte, nada.
 */
fun avisoDeExistenciasEnLaTerminal(hayOtrosCobros: Boolean?, importe: Double, tope: Double): String =
    if (hayOtrosCobros == false && importe >= tope - 0.021) "Si lo abres en la terminal, al terminar todo regresa solo al inventario, lo marques o no."
    else "Si lo abres en la terminal, lo que marques aquí no regresa solo: súmalo después en Inventario."

/**
 * Qué falta, ya abierta en la terminal. [abrioCon] es con cuánto dijo la terminal que abrió. Una de una versión anterior no lo dice: ignora lo
 * elegido y abre con todo lo que queda, o ni siquiera encontró ese cobro (sólo busca en su última lista). Si nadie lo avisa se le devuelve de más.
 *
 * Esa versión sólo sabe repartir la propina en proporción o no tocarla, y lo segundo sólo si del cobro no se ha devuelto nada ([yaSeDevolvioParte]).
 * Lo que no puede repetir igual no se manda a escribir: le quitaría al mesero una propina que aquí se decidió dejar.
 */
fun textoAbiertaEnLaTerminal(pedido: ImporteParaLaTerminal?, abrioCon: Int?, yaSeDevolvioParte: Boolean = false, quedaPropina: Boolean = true): String {
    val falta = "Falta que la confirmen ahí con la tarjeta — hasta entonces no se ha reembolsado nada. Cuando se haga, la venta se actualiza sola."
    if (pedido == null) return "Abierta en la terminal. $falta"
    val importe = formatMoney(pedido.amountCents / 100.0)
    if (abrioCon == pedido.amountCents) return "Abierta en la terminal con $importe. $falta"
    val dejaLaPropina = pedido.tipRefundCents == 0 && quedaPropina
    if ((pedido.tipRefundCents ?: 0) > 0 || dejaLaPropina && yaSeDevolvioParte) {
        return "Ojo: la terminal no confirmó el importe y su versión no puede repartir la propina como la elegiste. No confirmes nada ahí: actualiza " +
            "la app de la terminal e inténtalo otra vez."
    }
    val pasos = if (dejaLaPropina) ", escribe $importe y quita «Incluir propina en el reembolso»" else " y escribe $importe"
    return "Ojo: la terminal no confirmó el importe. Si ahí ves este cobro, antes de confirmar enciende «Reembolso parcial»$pasos. Si no ves el " +
        "cobro o esa opción, no confirmes nada. Hasta que lo confirmen con la tarjeta no se ha reembolsado nada."
}

/**
 * La solicitud salió y nadie contestó: pudo abrirse, y una terminal de una versión anterior la abre con el total. Lo que va entre comillas sólo lo
 * escribe la que sí lo entendió, y con cada reparto de la propina dice otra cosa: puede seguir ahí una solicitud anterior por el mismo importe
 * (hz:15ec4b14:D7, Codex r1 #5 y r2 #3). Las frases son las de `RefundConfirmationScreen` de la TPV.
 */
fun textoSinConfirmarEnLaTerminal(pedido: ImporteParaLaTerminal?, tienePropina: Boolean): String =
    TextosCambio.DEVOLUCION_EN_TERMINAL_SIN_RESPUESTA + pedido?.let {
        val propina = when {
            !tienePropina -> "."
            it.tipRefundCents == null -> ". Incluye la propina."
            it.tipRefundCents == 0 -> ". La propina no se reembolsa."
            else -> ", con ${formatMoney(it.tipRefundCents / 100.0)} de propina."
        }
        " Si ahí está abierto, confírmalo sólo si dice ${formatMoney(it.amountCents / 100.0)} y «Es el importe que se eligió en la caja$propina»"
    }.orEmpty()

/**
 * Por qué no se pueden reembolsar esos productos desde este cobro, y qué hacer (hz:0e9fdf20:D16). El SERVIDOR topa cada devolución a lo
 * que queda de ESE cobro: un producto de $800 pagado $300 + $500 no cabe en ninguno. La app no sabe cuántos cobros tiene la cuenta, con qué
 * se pagaron ni qué se devolvió en ellos: por eso es UN texto para todos y dice el TOTAL. Una orden por cobro («Reembolsa $500.00 aquí»)
 * se repetía en el segundo y devolvía de más. Tampoco dice «el de tarjeta»: puede haber dos, o ser de otra terminal. Se guía por el botón,
 * que sale justo en los cobros de nuestra terminal (ahí, por importe sólo se registra).
 */
fun avisoDeProductosSobreElTope(productos: Double, queda: Double): String =
    if (centavosDelImporte(queda) <= 0) {
        "De este cobro ya no queda venta por reembolsar. Si la cuenta se pagó con varios cobros, hazlo desde otro."
    } else {
        "Lo elegido suma ${formatMoney(productos)} y de este cobro quedan ${formatMoney(queda)}. Quita productos o, si la cuenta se pagó con " +
            "varios cobros, hazlo desde el que alcance. Si ninguno alcanza, reembolsa ${formatMoney(productos)} en total y sin propina: primero " +
            "los que digan «Abrir en la terminal», con ese botón; lo que falte, por importe en los demás."
    }

/**
 * Qué queda en el campo de importe cuando el tope BAJA (se desmarcó la propina): lo que
 * ya no cabe se recorta al tope; lo que cabe no se toca — quien escribió $50 sin propina
 * quiere devolver $50, no $30. Un texto que no es un número se deja tal cual.
 */
fun importeAjustadoAlTope(amountStr: String, tope: Double): String {
    val escrito = importeTecleado(amountStr) ?: return amountStr
    return if (escrito > tope + 0.001) "%.2f".format(java.util.Locale.US, tope) else amountStr
}

/**
 * Reembolso POR ARTÍCULOS: ¿la casilla «Incluir propina» arranca marcada? Sí cuando los artículos
 * elegidos cubren toda la venta que queda del cobro (devolver todo = todo el dinero, como Square).
 * Compara CENTAVOS ENTEROS con 2 de tolerancia por el reparto de unidades (en dobles, 144.98 vs 145
 * da 0.02000000000001 y fallaba). Servidor viejo sin la venta restante ⇒ no.
 */
fun propinaMarcadaPorDefecto(importeArticulos: Double, ventaRestante: Double?): Boolean =
    ventaRestante != null && importeArticulos > 0 &&
        kotlin.math.abs(centavosDelImporte(importeArticulos) - centavosDelImporte(ventaRestante)) <= 2

/**
 * Qué mandar en `tipRefundCents` al reembolsar POR ARTÍCULOS. `null` ⇒ el campo no viaja y el
 * servidor devuelve sólo los artículos, como siempre.
 *
 * La propina se topa con lo que queda del TOTAL una vez descontados los artículos:
 * `min(propina restante, total restante − artículos)`, en centavos enteros (espejo de `propinaQueCabe`
 * del dashboard). Con un acumulado histórico sin filas, venta + propina restantes pueden sumar más de lo
 * que el servidor deja salir: cobro $145 + $14.50 con $9.50 devueltos sin filas ⇒ total restante $150, y
 * con los $145 de artículos caben $5.00, no $14.50 (mandar $159.50 daba 400). `totalRestante` nulo ⇒ sin
 * tope de total. Resultado ≤ 0 ⇒ `null`.
 */
fun tipRefundCentsPorArticulos(
    marcada: Boolean,
    propinaRestante: Double?,
    totalRestante: Double?,
    importeArticulos: Double,
): Int? {
    if (!marcada || propinaRestante == null || propinaRestante <= 0) return null
    val propina = centavosDelImporte(propinaRestante)
    val cabe = if (totalRestante == null) {
        propina
    } else {
        minOf(propina, centavosDelImporte(totalRestante) - centavosDelImporte(importeArticulos))
    }
    return cabe.takeIf { it > 0 }
}

/**
 * ¿La devolución de este cobro se abre en la TERMINAL? Si no, se reembolsa como el efectivo: aquí se registra y
 * el dinero se le entrega al cliente por fuera.
 *
 * 🔴 Regla del founder (30-sep-2026): sólo la tarjeta presente en NUESTRA terminal. Transferencia, tipos de pago que
 * crea el negocio y «Tarjeta (terminal externa)» van como el efectivo. Antes la hoja preguntaba «¿no es CASH?» y una
 * transferencia de Testarudo pedía «Abrir en la terminal», que el servidor rechaza.
 *
 * Manda el servidor (`refundOnTerminal`, aditivo desde el 30-sep): el método solo no basta, hay CREDIT_CARD que la
 * terminal nunca cobró. Un servidor anterior no lo manda: se cae a su regla de entonces (sólo crédito o débito).
 */
fun seDevuelveEnTerminal(refundOnTerminal: Boolean?, method: String?): Boolean =
    refundOnTerminal ?: (method == "CREDIT_CARD" || method == "DEBIT_CARD")

/**
 * Una pastilla de «Devolver con». `refundMethod = null` es «por el mismo medio» (no viaja al servidor). Con [disabledReason] se
 * pinta en gris y se explica (el saldo a favor sin red o sin las llaves).
 */
data class OpcionDeDevolucion(val refundMethod: String?, val label: String, val disabledReason: String? = null)

private fun esEfectivo(method: String?) = method == "CASH"
private fun esTransferencia(method: String?) = method == "BANK_TRANSFER" || method == "TRANSFER"

/**
 * Las pastillas de «Devolver con» (spec 2026-09-30): el método original primero (marcado), más «Efectivo de la
 * caja» y «Transferencia» sin repetir. Sólo se pintan si el servidor dijo `canChooseRefundMethod`.
 */
fun opcionesParaDevolver(method: String?, tenderLabel: String?, refundToGiftCardBalance: Boolean? = null): List<OpcionDeDevolucion> {
    if (refundToGiftCardBalance == true) return listOf(OpcionDeDevolucion(null, "Regresar a la tarjeta"))
    val original = when {
        esEfectivo(method) -> "Efectivo de la caja"
        esTransferencia(method) -> "Transferencia"
        else -> tenderLabel?.takeIf { it.isNotBlank() } ?: PaymentMethodDisplay.label(method)
    }
    val agregaEfectivo = !esEfectivo(method)
    val agregaTransferencia = !esTransferencia(method)
    // Un método del negocio que se llama igual que una pastilla fija se distingue como «(original)».
    val choca = original.trim().let {
        (agregaEfectivo && it.equals("Efectivo de la caja", ignoreCase = true)) ||
            (agregaTransferencia && it.equals("Transferencia", ignoreCase = true))
    }
    return buildList {
        add(OpcionDeDevolucion(null, if (choca) "${original.trim()} (original)" else original))
        if (agregaEfectivo) add(OpcionDeDevolucion("CASH", "Efectivo de la caja"))
        if (agregaTransferencia) add(OpcionDeDevolucion("BANK_TRANSFER", "Transferencia"))
    }
}

/**
 * ¿Avisar «esto sólo lo registra»? Se devuelve por el mismo medio ([escogido] = `null`) y ese medio lo regresa una persona por fuera
 * (tarjeta de otra terminal…), haya o no pastillas (hz:801a9cf9:D3). Con pastillas, la transferencia ya lo dice en su leyenda.
 * Qué dice, y si de verdad se dice, lo decide [avisoDeQuienDevuelve].
 */
fun avisoDeSoloRegistro(enTerminal: Boolean, hayOpciones: Boolean, escogido: String?, method: String?, refundToGiftCardBalance: Boolean? = null): Boolean =
    refundToGiftCardBalance != true && !enTerminal && escogido == null && !esEfectivo(method) && !(hayOpciones && esTransferencia(method))

/**
 * El renglón de «sólo lo registra», según quién le regresa el dinero al cliente ([quien] = `refundReturnedBy` del SERVIDOR, hz:801a9cf9:D5).
 * Lo de una app de reparto lo devuelve la app: pedírselo a la cajera hacía que el negocio pagara dos veces, y Avoqado no le avisa a la app:
 * por eso dice dónde pedirlo. Lo que cuenta como efectivo sale de la caja y el corte lo descuenta solo: `null`, no se avisa. Sin el dato
 * (SERVIDOR anterior) o con uno desconocido, lo de siempre.
 */
fun avisoDeQuienDevuelve(quien: String?, formaDePago: String?): String? = when (quien) {
    "CASH_DRAWER" -> null
    "DELIVERY_APP" -> "Esto sólo lo registra: lo devuelve ${formaDePago?.takeIf { it.isNotBlank() } ?: "la app donde pidió"}, no tú. " +
        "Si aún no lo hace, que el cliente lo pida en su app."
    else -> "Esto sólo lo registra: devuélvele el dinero por el mismo medio con que pagó."
}

fun puedeEnviarDevolucion(saldo: Boolean, soloCompleto: Boolean, enLinea: Boolean, ocupado: Boolean): Boolean =
    !ocupado && (!(saldo || soloCompleto) || enLinea)

fun importeParaDevolver(escrito: Double, disponible: Double, soloCompleto: Boolean): Double =
    if (soloCompleto) disponible else escrito

/**
 * Qué avisar bajo «Devolver con» al escoger efectivo sin `payments:refund-to-cash` (1-oct-2026); `null` = nada.
 * No bloquea: el servidor da el 403. Con el código del encargado prendido (`managerPinOverrideEnabled`) ese 403 abre
 * el teclado; apagado (el default) es un «no» seco, así que no se promete un teclado que no va a salir.
 */
fun textoDeAutorizacionParaEfectivo(refundMethod: String?, puede: Boolean, codigoDeEncargadoActivo: Boolean): String? = when {
    refundMethod != "CASH" || puede -> null
    codigoDeEncargadoActivo -> "Necesitarás que un gerente lo autorice con su PIN."
    else -> "Sólo un gerente puede reembolsar en efectivo: pídele que lo haga desde su usuario."
}

/** El 403 al reembolsar: si se pidió efectivo, lo que falta es ESE permiso, no el de reembolsar. */
fun textoDeSinPermisoParaReembolsar(refundMethod: String?): String =
    if (refundMethod == "CASH") {
        "No tienes permiso para reembolsar en efectivo. Reembólsalo por el mismo medio o pídele a un gerente que lo haga."
    } else {
        "No tienes permiso para emitir reembolsos"
    }

/** La transferencia la hace una persona desde el banco del negocio: aquí sólo queda registrada. */
fun loTransfiereElNegocio(method: String?, refundMethod: String?): Boolean =
    refundMethod == "BANK_TRANSFER" || (refundMethod == null && esTransferencia(method))

/** La línea bajo las pastillas: qué pasa con el dinero según lo escogido. */
fun leyendaDeDevolucion(method: String?, refundMethod: String?): String = when {
    refundMethod == DEVOLVER_CON_SALDO -> "Queda como saldo a favor: no sale dinero de la caja."
    refundMethod == "CASH" || (refundMethod == null && esEfectivo(method)) -> "Sale de la caja: el corte lo descuenta solo."
    loTransfiereElNegocio(method, refundMethod) -> "Tú le haces la transferencia; aquí sólo queda registrado."
    else -> "Se devuelve por el mismo medio con que se pagó."
}

/**
 * Lo que dice el botón de «Emitir reembolso»: el mismo importe que sale (D9). Un toque devuelve dinero y no hay
 * confirmación aparte, así que el botón lo dice. Sin importe todavía, sólo el verbo.
 */
fun textoDelBotonDeReembolso(importe: Double): String =
    if (importe > 0.0) "Reembolsar ${formatMoney(importe)}" else "Reembolsar"
