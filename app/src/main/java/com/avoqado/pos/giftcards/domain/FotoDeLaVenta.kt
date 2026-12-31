package com.avoqado.pos.giftcards.domain

import com.avoqado.pos.loyalty.data.PremioPorAplicar
import com.avoqado.pos.pos.data.model.*
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.CartViewModel
import kotlinx.serialization.Serializable

@Serializable
data class FotoDeLaVenta(
    val items: List<CartItem> = emptyList(),
    val pendingStampReward: PremioPorAplicar? = null,
    val orderDiscount: Discount? = null,
    /** f998c8: el motivo del descuento de la cuenta (las líneas lo traen en [CartItem]). Nulo en fotos viejas: se pide al cobrar. */
    val orderDiscountReason: String? = null,
    val orderDiscountReasonComment: String? = null,
    val orderNote: String? = null,
    val orderTaxPercent: Int? = null,
    val orderType: String = "DINE_IN",
    val selectedStaffId: String = "",
    val selectedStaffName: String = "Staff",
    val reservationId: String? = null,
    val carritoGuardadoId: String? = null,
    val vinoDeCarritoGuardado: Boolean = false,
    val descuentoDeCuentaCongelado: DescuentoCongelado? = null,
    val creacionIncierta: String? = null,
    /** La llave de «Pagar después» viaja: el siguiente intento de la venta recuperada reusa la misma y no crea otra cuenta. */
    val llavePagarDespues: String? = null,
    val clienteId: String? = null,
    val clienteNombre: String? = null,
    /** D2: el descuento que el negocio le asignó al cliente, el PIN del gerente (token y tope) y los clientes quitados en esta venta. */
    val clienteDescuento: com.avoqado.pos.customers.data.model.DescuentoDelCliente? = null,
    /** hz:2eb4740a:D14: su grupo, para lo que se agregue después. Nulo en fotos viejas. */
    val clienteGrupoId: String? = null,
    val autorizacionDelDescuento: AutorizacionDelDescuento? = null,
    val descuentosDeClienteQuitados: Set<String> = emptySet(),
    /** Codex código POS r7 #1: la venta ya mandó un cobro con tarjeta (pegajoso): la foto restaurada tampoco va a la máquina. */
    val intentoConTarjeta: Boolean = false,
    /**
     * D19 (Codex r8 #2): la foto la tomó una app que ya conoce la «Compra mínima». Si es así, su descuento vuelve tal cual (D13: un mínimo
     * nuevo del panel no toca una venta empezada). Falso en una foto de la app de antes, que viene sin el mínimo y lo toma del catálogo.
     */
    val minimoConocido: Boolean = false,
    /** hz:539f3754:D1 (Codex plan r1 #3): el producto de la clase y con cuántas personas se armó; nulos en fotos de antes. */
    val productoDeLaCita: String? = null,
    val personasDeLaCita: Int? = null,
    /** hz:83064746:D5: la venta que vuelve es la MISMA para la tarjeta y la máquina ([CartState.llaveParaLaMaquina]). Nula en fotos viejas. */
    val llaveDeLaMaquina: String? = null,
    /** hz:f0195707:D2: el referido vuelve con la venta, como su descuento. Nulo en fotos viejas. */
    val referido: com.avoqado.pos.referrals.domain.model.ReferidoDeLaVenta? = null,
    /** hz:4683c57c:D1: el aviso de los vales que salieron sin que nadie tocara «Entendido» vuelve con la venta. Nulo en fotos viejas. */
    val valesVencidos: String? = null,
)

fun CartState.aFoto(cliente: CartViewModel.SelectedCustomer?): FotoDeLaVenta = FotoDeLaVenta(
    items = items.map { it.copy(selectedModifiers = it.selectedModifiers.toList()) },
    pendingStampReward = pendingStampReward,
    orderDiscount = orderDiscount?.copy(targetItemIds = orderDiscount.targetItemIds?.toList(), targetCategoryIds = orderDiscount.targetCategoryIds?.toList()),
    orderDiscountReason = orderDiscountReason, orderDiscountReasonComment = orderDiscountReasonComment,
    orderNote = orderNote, orderTaxPercent = orderTaxPercent, orderType = orderType,
    selectedStaffId = selectedStaffId, selectedStaffName = selectedStaffName,
    reservationId = reservationId, carritoGuardadoId = carritoGuardadoId, vinoDeCarritoGuardado = vinoDeCarritoGuardado,
    descuentoDeCuentaCongelado = descuentoDeCuentaCongelado?.copy(huellas = descuentoDeCuentaCongelado.huellas.toMap()),
    creacionIncierta = creacionIncierta, llavePagarDespues = llavePagarDespues, clienteId = cliente?.id, clienteNombre = cliente?.name,
    clienteDescuento = cliente?.descuentoDelCliente, clienteGrupoId = cliente?.grupoId, autorizacionDelDescuento = autorizacionDelDescuento,
    descuentosDeClienteQuitados = descuentosDeClienteQuitados.toSet(), intentoConTarjeta = intentoConTarjeta,
    minimoConocido = true, llaveDeLaMaquina = llaveParaLaMaquina,
    productoDeLaCita = productoDeLaCita, personasDeLaCita = personasDeLaCita, referido = referido, valesVencidos = valesVencidos,
)

fun FotoDeLaVenta.aCartState(): CartState = CartState(
    items = items.map { it.copy(selectedModifiers = it.selectedModifiers.toList()) },
    pendingStampReward = pendingStampReward,
    orderDiscount = orderDiscount?.copy(targetItemIds = orderDiscount.targetItemIds?.toList(), targetCategoryIds = orderDiscount.targetCategoryIds?.toList()),
    orderDiscountReason = orderDiscountReason, orderDiscountReasonComment = orderDiscountReasonComment,
    orderNote = orderNote, orderTaxPercent = orderTaxPercent, orderType = orderType,
    selectedStaffId = selectedStaffId, selectedStaffName = selectedStaffName,
    reservationId = reservationId, carritoGuardadoId = carritoGuardadoId, vinoDeCarritoGuardado = vinoDeCarritoGuardado,
    descuentoDeCuentaCongelado = descuentoDeCuentaCongelado?.copy(huellas = descuentoDeCuentaCongelado.huellas.toMap()),
    creacionIncierta = creacionIncierta, llavePagarDespues = llavePagarDespues,
    autorizacionDelDescuento = autorizacionDelDescuento, descuentosDeClienteQuitados = descuentosDeClienteQuitados.toSet(),
    intentoConTarjeta = intentoConTarjeta, llaveDeLaMaquina = llaveDeLaMaquina,
    productoDeLaCita = productoDeLaCita.takeIf { reservationId != null },
    personasDeLaCita = personasDeLaCita.takeIf { reservationId != null },
    referido = referido, valesVencidos = valesVencidos,
)
