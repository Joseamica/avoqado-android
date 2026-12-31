package com.avoqado.pos.transactions.presentation.exchange

import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.TELEFONO_OCULTO
import com.avoqado.pos.payment.domain.AvisoDeTerminalDeAvoqado
import com.avoqado.pos.payment.domain.ManualPaymentChoice
import com.avoqado.pos.payment.domain.TenderTypeOption
import com.avoqado.pos.payment.presentation.metodosDelNegocioEnColumna
import com.avoqado.pos.transactions.data.model.PayoutOption
import com.avoqado.pos.transactions.data.model.Transaction

/**
 * Con `method = "TENDER"` es un tipo de pago del negocio: viaja su `{id, revisión}` y el SERVIDOR resuelve lo demás.
 * [askAvoqadoTerminal]: una tarjeta del negocio (crédito o débito) pregunta antes si se cobró en una terminal de Avoqado, como
 * en Cobrar (`AvisoDeTerminalDeAvoqado`): si ya entró por «Pago rápido», registrarla aquí la contaría dos veces.
 */
data class ExchangeSettlementOption(val method: String, val label: String, val requiresPin: Boolean = false,
    val cashFromNonCash: Boolean? = null, val disabledReason: String? = null,
    val tenderTypeId: String? = null, val tenderRevision: Int? = null, val askAvoqadoTerminal: Boolean = false,
    /** Un tipo del negocio que se guarda en la caja (un vale en papel): hz:d412f812:D1. */
    val entraAlCajon: Boolean = false)

/**
 * A quién se le abona el saldo a favor. El de la venta llega sin teléfono ([phoneChecked] falso: lo revisa el servidor); el que
 * la cajera escoge con «Cambiar» trae el de su ficha, y sin teléfono no se le puede dar (spec §4).
 */
data class ExchangeStoreCreditCustomer(val id: String, val name: String, val phone: String? = null, val phoneChecked: Boolean = false,
    /** hz:e255fb63:D1: sí tiene teléfono, pero esta persona no lo ve. */
    val telefonoOculto: Boolean = false) {
    /** LA condición del Cambio y del Reembolso para pedir el teléfono: se revisó su ficha y de verdad no hay. */
    val leFaltaTelefono: Boolean get() = phoneChecked && phone.isNullOrBlank() && !telefonoOculto
}

/** Una ficha que contestó el SERVIDOR (la de la venta, la escogida o la recién guardada). */
internal fun Customer.paraSaldoAFavor() = ExchangeStoreCreditCustomer(id, fullName, phone?.takeIf { it.isNotBlank() }, phoneChecked = true,
    telefonoOculto = contactoOculto?.telefono == true)

object ExchangeSettlement {
    /**
     * Cobrar la diferencia (D2): Efectivo, Tarjeta y los tipos de pago del negocio que Cobrar pone en su columna (sin el «Efectivo»
     * del negocio, que ya tiene su botón). Sólo se usa con red: el Cambio no arranca sin ella.
     */
    fun collectOptions(tenders: List<TenderTypeOption> = emptyList()) = listOf(ExchangeSettlementOption("CASH", TextosCambio.EFECTIVO),
        CARD) + metodosDelNegocioEnColumna(tenders).map {
            ExchangeSettlementOption("TENDER", it.name, tenderTypeId = it.id, tenderRevision = it.revision,
                askAvoqadoTerminal = AvisoDeTerminalDeAvoqado.aplica(ManualPaymentChoice.Tender(it)), entraAlCajon = it.opensCashDrawer == true)
        }

    val CARD = ExchangeSettlementOption("CARD_TERMINAL", TextosCambio.TARJETA)

    fun payoutOptions(options: List<PayoutOption>?, amountCents: Long, canRefundToCash: Boolean,
        managerPinOverrideEnabled: Boolean, storeCreditOnly: Boolean = false, hasDefect: Boolean = false,
        storeCreditAvailable: Boolean? = true, online: Boolean = true,
        customer: ExchangeStoreCreditCustomer? = null, storeCreditApplies: Boolean = true): List<ExchangeSettlementOption> {
        val offered = options.orEmpty().mapNotNull { option ->
            val label = methodLabel(option.method) ?: return@mapNotNull null
            if (option.method == "CARD_TERMINAL" || option.maxCents == null || option.maxSameCents == null ||
                amountCents <= 0 || amountCents > option.maxCents) return@mapNotNull null
            val otherMoney = option.method == "CASH" && amountCents > option.maxSameCents
            val needsPermission = otherMoney && !canRefundToCash
            ExchangeSettlementOption(option.method!!, label, needsPermission && managerPinOverrideEnabled, true.takeIf { otherMoney },
                if (option.method == "STORE_CREDIT") storeCreditBlock(online, customer)
                else TextosCambio.EFECTIVO_SIN_PERMISO.takeIf { needsPermission && !managerPinOverrideEnabled })
        }
        // «Sólo saldo a favor» sin pieza con Defecto: el saldo a favor y regresar al mismo sobre de regalo (spec §4, §5.4).
        val allowed = if (storeCreditOnly && !hasDefect) offered.filter { it.method == "STORE_CREDIT" || it.method == "GIFT_CARD_BALANCE" }
            else offered
        // Sin las llaves el servidor no lo ofrece: apagado se ve y se explica (spec §5.1), sólo donde aplicaría. Un servidor
        // anterior (`null`) no sabe darlo: la opción no aparece.
        val shown = if (storeCreditAvailable == false && storeCreditApplies && allowed.none { it.method == "STORE_CREDIT" })
            listOf(ExchangeSettlementOption("STORE_CREDIT", TextosCambio.SALDO_A_FAVOR,
                disabledReason = TextosCambio.SALDO_PIDE_A_AVOQADO)) + allowed else allowed
        return shown.sortedBy { it.method != "STORE_CREDIT" }
    }

    /** También la usa el Reembolso a saldo a favor (`faltaParaSaldo`): mismos textos. */
    fun storeCreditBlock(online: Boolean, customer: ExchangeStoreCreditCustomer?): String? = when {
        !online -> TextosCambio.SALDO_SIN_RED
        customer == null -> TextosCambio.SALDO_ELIGE_CLIENTE
        customer.leFaltaTelefono ->
            TextosCambio.SALDO_SIN_TELEFONO.replace("{nombre}", customer.name.ifBlank { TextosCambio.CLIENTE })
        else -> null
    }

    /**
     * ¿El saldo a favor aplicaría a esta venta? Lo dice el servidor (`storeCreditOption` del detalle); sin llaves contesta eso
     * primero, así que lo pagado con tarjeta de regalo —que regresa a su tarjeta, nunca a un saldo nuevo— se descarta aquí.
     */
    fun storeCreditApplies(sale: Transaction): Boolean = sale.storeCreditOption != null && sale.tenderSystemKind != "GIFT_CARD"

    /**
     * «Saldo a favor para: {nombre · teléfono}», con el teléfono como respaldo del nombre y «Cliente» si no hay ninguno. Sin elegir,
     * «Saldo a favor para: sin elegir»: el motivo del botón en gris ya dice qué hacer (O-2, A5: antes salía dos veces).
     */
    fun storeCreditCustomerLabel(customer: ExchangeStoreCreditCustomer?): String = customer?.let { c ->
        TextosCambio.SALDO_A_FAVOR_PARA.replace("{cliente}", listOfNotNull(c.name.takeIf { it.isNotBlank() },
            c.phone?.takeIf { it.isNotBlank() } ?: TELEFONO_OCULTO.takeIf { c.telefonoOculto }).joinToString(" · ").ifEmpty { TextosCambio.CLIENTE })
    } ?: TextosCambio.SALDO_A_FAVOR_PARA.replace("{cliente}", TextosCambio.SIN_ELEGIR)

    fun methodLabel(method: String?): String? = when (method) {
        "CASH" -> TextosCambio.EFECTIVO
        "CARD_TERMINAL" -> TextosCambio.TARJETA
        "BANK_TRANSFER" -> TextosCambio.TRANSFERENCIA
        "GIFT_CARD_BALANCE" -> TextosCambio.SALDO_TARJETA_REGALO
        "STORE_CREDIT" -> TextosCambio.SALDO_A_FAVOR
        else -> null
    }
}
