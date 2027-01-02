package com.avoqado.pos.customerdisplay

import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.payment.data.model.CAMBIO_DE_PRECIO
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.domain.EstadoDeLaCuenta
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.printing.data.model.ComboPrintLines

/**
 * Lo que el CLIENTE lee de su compra en la segunda pantalla. Funciones PURAS: la
 * parte que se prueba (`DesgloseParaElClienteTest`).
 *
 * 🔴 Cero matemática de dinero nueva: todo sale de [CartItem] y [CartState], las
 * mismas cuentas que cobran. Aquí sólo se decide qué se NOMBRA. Antes (9-oct) cada
 * renglón era «cantidad · nombre · precio»: un Latte de $55 salía en $65 sin decir
 * «Leche de almendra», un combo salía como productos sueltos y los tres descuentos
 * posibles se juntaban en un solo «Descuento» sin nombre.
 */

/** Un renglón de la lista de productos, tal como lo ve el cliente. */
data class RenglonCliente(
    val key: String,
    /** 0 = no es un producto («Cambio de precio»): se pinta sin «1×». */
    val cantidad: Int,
    val nombre: String,
    /** Debajo del nombre, más chico: modificadores, peso, cortesía, descuento, nota. */
    val detalle: String?,
    /** null en un producto de combo: su precio va en el renglón del combo. */
    val precioCents: Int?,
    val esComponente: Boolean = false,
)

data class DescuentoCliente(val etiqueta: String, val cents: Int)

/** El nombre de una línea que junta varios descuentos distintos (el cobro de una mesa): se lee solo, sin «Descuento (…)». */
internal const val VARIOS_DESCUENTOS = "Descuentos"

/**
 * Combos como en el ticket impreso ([ComboPrintLines]): el nombre del combo con la
 * SUMA de sus productos, y debajo cada producto sin precio. Una instancia = un combo.
 * El precio de cada renglón va BRUTO; los descuentos se restan abajo.
 */
fun renglonesParaElCliente(items: List<CartItem>): List<RenglonCliente> = agruparCombos(
    items.map { item ->
        val tag = item.promotionInstanceId?.let { ComboPrintLines.Tag(key = it, name = item.promotionName ?: "Combo") }
        tag to RenglonCliente(
            key = item.id,
            cantidad = item.quantity,
            nombre = item.name,
            detalle = detalleDeLinea(item),
            precioCents = item.grossPrice,
        )
    },
)

private fun agruparCombos(tagged: List<Pair<ComboPrintLines.Tag?, RenglonCliente>>): List<RenglonCliente> =
    ComboPrintLines.group(
        tagged = tagged,
        header = { tag, miembros ->
            RenglonCliente(
                key = "combo:${tag.key}",
                cantidad = 1,
                nombre = tag.name,
                detalle = null,
                precioCents = miembros.sumOf { it.precioCents ?: 0 },
            )
        },
        component = { it.copy(precioCents = null, esComponente = true) },
    )

/** Las mismas palabras que el carrito del cajero, unidas con « · ». */
internal fun detalleDeLinea(item: CartItem): String? = listOfNotNull(
    item.weightSummary,
    item.modifiersSummary,
    "Cortesía".takeIf { item.isCortesia },
    item.itemDiscountCents.takeIf { it > 0 }?.let { "${item.nombreDelDescuento ?: "Descuento"} −${money(it)}" },
    item.itemNote?.takeIf { it.isNotBlank() }?.let { "Nota: $it" },
).joinToString(" · ").ifEmpty { null }

/**
 * Cada descuento con su origen, con las etiquetas del carrito del cajero.
 * [premioCents] lo pasa quien llama: en el carrito es el ESTIMADO, y en el cobro, lo
 * que el servidor confirmó (`premioEnLaCuenta`).
 */
fun descuentosParaElCliente(
    cart: CartState,
    premioCents: Int,
    deCuentaCents: Int = cart.descuentoDeCuentaMostradoCents,
): List<DescuentoCliente> = listOfNotNull(
    // Codex rumbo A r2 #7: con la cotización del combo, los descuentos del SERVIDOR tal cual (el mismo número que el carrito y el cobro).
    DescuentoCliente("Descuento en productos", cart.descuentoDeProductosMostradoCents).takeIf { it.cents > 0 },
    DescuentoCliente(
        cart.orderDiscount?.name?.takeIf { it.isNotBlank() }?.let { if (it == VARIOS_DESCUENTOS) it else "Descuento ($it)" } ?: "Descuento",
        deCuentaCents,
    ).takeIf { it.cents > 0 },
    DescuentoCliente(
        cart.pendingStampReward?.etiqueta?.takeIf { it.isNotBlank() }?.let { "Premio: $it" } ?: "Premio",
        premioCents,
    ).takeIf { it.cents > 0 },
)

/**
 * hz:2d85d6fc:D17: una cuenta que ya existe (de «Cuentas», de una mesa o un pedido en línea) se cobra con UN renglón por su importe, y el
 * cliente leía «1× Saldo pendiente». Aquí lee sus productos, los mismos que la cajera en «Ver productos»: suman al centavo lo que se cobra
 * más lo rebajado, o [CartState.renglonesParaVer] viene vacío. En una mesa el descuento ya está en el carrito; en «Cuentas» el importe viene
 * ya rebajado, y es la diferencia.
 */
private fun desgloseDeLaCuenta(cart: CartState, tipCents: Int): CustomerContent.Total {
    val yaRebajado = (cart.renglonesParaVer.sumOf { it.lineTotal } - cart.subtotalCents).coerceAtLeast(0)
    return CustomerContent.Total(
        totalCents = cart.totalCents + tipCents,
        renglones = renglonesDeLaCuenta(cart.renglonesParaVer),
        subtotalCents = cart.subtotalCents + yaRebajado,
        descuentos = descuentosParaElCliente(cart, premioCents = 0) + when {
            yaRebajado == 0 -> emptyList()
            cart.descuentosParaVer.sumOf { it.cents } != yaRebajado.toLong() -> listOf(DescuentoCliente("Descuento", yaRebajado))
            else -> cart.descuentosParaVer.map {
                val seLeeSolo = listOf("Descuento", "Cortesía", "Premio").any(it.name::startsWith)
                DescuentoCliente(if (seLeeSolo) it.name else "Descuento (${it.name})", it.cents.toInt())
            }
        },
        taxCents = cart.taxCents,
        tipCents = tipCents,
    )
}

private fun renglonesDeLaCuenta(items: List<PaymentItem>): List<RenglonCliente> = agruparCombos(items.mapIndexed { i, item ->
    item.combo to RenglonCliente("cuenta:$i", item.quantity, item.name, item.detalle, item.lineTotal)
})

/**
 * hz:2d85d6fc:D20: a la mesa ya le entró dinero (otra forma de pago, un abono, otra caja) o cambió con el cobro abierto. El carrito es la foto
 * de cuando se abrió el cobro, y el cliente seguía leyendo la cuenta entera: manda la cuenta recién leída, la misma que ve la caja. Si no se
 * explica al centavo (un cobro por servicio, sin productos), sólo lo que se va a cobrar.
 */
private fun desgloseDeLaMesa(mesa: EstadoDeLaCuenta, cart: CartState, montoACobrarCents: Int, tipCents: Int): CustomerContent.Total {
    val yaPagado = (mesa.totalCents - mesa.faltaCents).coerceAtLeast(0)
    val productos = mesa.renglones.sumOf { it.lineTotal }
    val rebajado = -mesa.ajustes.sumOf { it.cents }
    val seExplica = mesa.ajustes.none { it.cents > 0 } && productos - rebajado == mesa.baseDeLaCuentaCents && montoACobrarCents == mesa.faltaCents
    return CustomerContent.Total(
        totalCents = montoACobrarCents + tipCents,
        renglones = if (seExplica) renglonesDeLaCuenta(mesa.renglones) else emptyList(),
        subtotalCents = productos,
        // El nombre de la rebaja lo sabe el carrito («Hora feliz»); si ya no es la misma, sin nombre.
        descuentos = ((descuentosParaElCliente(cart, premioCents = 0).takeIf { nombres -> nombres.sumOf { it.cents } == rebajado }
            ?: listOf(DescuentoCliente(VARIOS_DESCUENTOS, rebajado))) + DescuentoCliente("Ya pagado", yaPagado)).filter { it.cents > 0 },
        tipCents = mesa.propinaPagadaCents + tipCents,
        etiqueta = if (yaPagado > 0) "Falta por pagar" else "Total",
    )
}

/**
 * Lo que ve el cliente mientras el CAJERO elige cómo cobrar.
 *
 * 🔴 DINERO A LA VISTA. Con la cuenta dividida, el total del carrito es la cuenta
 * ENTERA; mostrarlo aquí y luego cobrar la parte enseñaba $800 y cobraba $400 (9-oct).
 * Una parte se muestra sola y en grande como «Tu parte», con [montoACobrarCents] —el
 * mismo importe que luego va a la terminal o a la caja— más la propina.
 *
 * @param premioCents el premio de cartilla que manda en la cuenta: lo confirmado por
 *   el servidor si ya lo hay, si no el estimado del carrito.
 * @param cambioDePrecioCents no nulo cuando el total ya lo dijo el servidor ([montoACobrarCents]): lo que cambió algún precio (0 = ninguno),
 *   en su renglón. [mesa]: la cuenta recién leída, si este cobro la lee ([desgloseDeLaMesa]). [brutoCents]: lo que suman los productos ya con ese cambio. El descuento de la cuenta es entonces lo que falta para ese total (un cupón lo recalcula el servidor).
 */
fun desgloseDelCobro(
    cart: CartState?,
    tipCents: Int,
    premioCents: Int,
    esPagoCompleto: Boolean,
    montoACobrarCents: Int,
    cambioDePrecioCents: Int? = null,
    brutoCents: Int? = null,
    mesa: EstadoDeLaCuenta? = null,
): CustomerContent.Total = when {
    !esPagoCompleto -> CustomerContent.Total(totalCents = montoACobrarCents + tipCents, etiqueta = "Tu parte")
    cart == null || cart.items.isEmpty() -> CustomerContent.Total(totalCents = montoACobrarCents + tipCents)
    mesa != null && cambioDePrecioCents == null && (mesa.totalCents > mesa.faltaCents || mesa.faltaCents != cart.totalCents) ->
        desgloseDeLaMesa(mesa, cart, montoACobrarCents, tipCents)
    // Sólo si se cobra la cuenta entera: con un total que cambió el servidor, sigue el renglón del importe.
    cart.renglonesParaVer.isNotEmpty() && cambioDePrecioCents == null && premioCents == 0 && montoACobrarCents == cart.totalCents ->
        desgloseDeLaCuenta(cart, tipCents)
    else -> CustomerContent.Total(
        // El carrito ya restó su estimado del premio; se cambia por el que manda.
        totalCents = (if (cambioDePrecioCents != null) montoACobrarCents else cart.totalCents + cart.stampRewardCents - premioCents) + tipCents,
        renglones = renglonesParaElCliente(cart.items) + listOfNotNull(
            cambioDePrecioCents?.takeIf { it != 0 }?.let { RenglonCliente("cambio-de-precio", 0, CAMBIO_DE_PRECIO, null, it) },
        ),
        subtotalCents = brutoCents.takeIf { cambioDePrecioCents != null } ?: cart.subtotalMostradoCents,
        descuentos = if (cambioDePrecioCents == null) descuentosParaElCliente(cart, premioCents) else descuentosParaElCliente(
            cart, premioCents,
            deCuentaCents = (brutoCents ?: cart.subtotalMostradoCents) + cart.taxCents - montoACobrarCents -
                cart.descuentoDeProductosMostradoCents - premioCents,
        ),
        taxCents = cart.taxCents,
        tipCents = tipCents,
    )
}

internal fun money(cents: Int): String = formatMoneyFromCents(cents)
