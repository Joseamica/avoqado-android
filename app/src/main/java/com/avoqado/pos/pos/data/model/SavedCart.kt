package com.avoqado.pos.pos.data.model

import kotlinx.serialization.Serializable

@Serializable
data class SavedCart(
    val id: String,
    val name: String,
    val items: List<SavedCartItem>,
    val orderDiscount: Discount? = null,
    /** f998c8: el motivo del descuento de la cuenta y su comentario. Nulos en carritos viejos: al cobrar se piden. */
    val orderDiscountReason: String? = null,
    val orderDiscountReasonComment: String? = null,
    val orderNote: String? = null,
    val orderTaxPercent: Int? = null,
    /// Walk-in class link + attached customer — dropped on save before, so a
    /// restored cart lost its reservation link and its customer.
    val reservationId: String? = null,
    /** hz:539f3754:D1: el producto de la clase y con cuántas personas se armó. Nulos en carritos guardados antes. */
    val productoDeLaCita: String? = null,
    val personasDeLaCita: Int? = null,
    val attachedCustomerId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val cobroIniciadoEn: Long? = null,
    /** La llave de «Pagar después» de esta venta, si ya la tenía (`CartState.llavePagarDespues`): viaja con ella. */
    val llavePagarDespues: String? = null,
    /**
     * Codex r2 #5: una venta CON PREMIO salió de esta copia a «Pagar después» y todavía no se sabe su desenlace (no tiene fila
     * en la cola). Mientras sea true no se restaura, ni confirmando. Se suelta si la cuenta no se creó; si se creó, la copia
     * se retira (y si el retiro falla, sigue bloqueada: la cuenta ya existe).
     */
    val pagarDespuesSinDesenlace: Boolean = false,
    /**
     * hz:0fd37c8c:D1 (Codex r1 #2): por qué volvió aquí una venta de «Pagar después» que el SERVIDOR rechazó al subir desde la fila
     * («Esta cita ya tiene su cuenta …»). Se enseña en «Carritos guardados»; al restaurarla no viaja al carrito. Nulo en los demás.
     */
    val motivoPagarDespues: String? = null,
    /**
     * D8: la sucursal del carrito; se enseña sólo en ella (como iOS). Nula en los guardados por versiones anteriores: son de
     * la sucursal en que estaban, porque cambiar de sucursal los borraba (`SavedCartsRepository.alCambiarLaSesion`).
     */
    val venueId: String? = null,
    /**
     * D2 (descuento del cliente): su nombre y el descuento que el negocio le asignó, el PIN del gerente (token y tope) y los
     * clientes a los que se les quitó en esta venta. Nulos/vacíos en carritos viejos: el cliente vuelve como «Cliente», sin descuento.
     */
    val attachedCustomerName: String? = null,
    val attachedCustomerDescuento: com.avoqado.pos.customers.data.model.DescuentoDelCliente? = null,
    /** hz:2eb4740a:D14: su grupo, para lo que se agregue después de restaurarlo. */
    val attachedCustomerGroupId: String? = null,
    val autorizacionDelDescuento: AutorizacionDelDescuento? = null,
    val descuentosDeClienteQuitados: Set<String> = emptySet(),
    /**
     * Máquina de efectivo (Codex código r1 #2): la identidad de la venta para la máquina. Viaja con la copia para que «Restaurar» la
     * reuse: un cobro de la máquina en duda de esta mercancía sigue frenando la tarjeta aunque la PC se haya reiniciado. Nula en
     * copias viejas: se usa `carrito:<id>`, que tampoco cambia de una restauración a otra.
     */
    val llaveDeLaMaquina: String? = null,
    /** Codex código POS r7 #1: esta venta ya mandó un cobro con tarjeta a la terminal (`CartState.intentoConTarjeta`). False en copias viejas. */
    val intentoConTarjeta: Boolean = false,
    /** hz:0dc01bdd:D3: «Para llevar», «Recoger»… Nulo en los guardados antes: vuelven «En el local». */
    val orderType: String? = null,
) {
    val itemCount: Int get() = items.sumOf { it.quantity }
}

@Serializable
data class SavedCartItem(
    val productId: String?,
    val name: String,
    val unitPrice: Int,
    val quantity: Int,
    val modifiers: List<SavedModifier> = emptyList(),
    val note: String? = null,
    val isCortesia: Boolean = false,
    val cortesiaReason: String? = null,
    val priceAdjustment: Int? = null,
    val itemDiscountId: String? = null,
    /// El descuento congelado de la línea. Sin él, un carrito guardado con "-20%"
    /// volvía a precio de lista: se cobraba de más y la orden quedaba rebajada.
    /// Mismo defecto que tuvieron `packId` y la promoción. Nullable con default
    /// para que los carritos guardados por versiones viejas sigan abriendo.
    val itemDiscountType: String? = null,
    val itemDiscountValue: Double? = null,
    val itemDiscountName: String? = null,
    /// D13: el descuento máximo del catálogo (pesos) de la foto. Nulo en carritos viejos = sin tope, como antes.
    val itemDiscountMax: Double? = null,
    /// f998c8: el motivo del descuento (o del ajuste) de la línea y su comentario. Nulos en carritos viejos: al cobrar se piden.
    val discountReason: String? = null,
    val discountReasonComment: String? = null,
    /// f998c8: el descuento lo puso una sugerencia (upsell), no una persona. Falso en carritos viejos.
    val descuentoSugerido: Boolean = false,
    /// Credit-pack (membresía) identity — before, a saved pack line restored
    /// as a plain CustomAmount: charged, never granted, gate bypassed.
    val packId: String? = null,
    /** D4: la foto firmada de lo que vio el cliente al agregar el paquete. Null en carritos viejos: se usa la del catálogo al cobrar. */
    val packSaleProof: String? = null,
    /** D679 (Codex android r1 #4): lo que la línea del paquete enseña («Ilimitado», «10 créditos»). Null en carritos viejos. */
    val packSubtitle: String? = null,
    /// Promoción de la que nació la línea. Sin esto un carrito guardado con un
    /// 2x1 se restauraba como dos productos sueltos a precio de lista: se cobra
    /// de más y el combo no llega al server. Mismo defecto que tenía `packId`.
    val promotionInstanceId: String? = null,
    val promotionName: String? = null,
    val promotionId: String? = null,
    val promotionGroupId: String? = null,
    val promotionOptionId: String? = null,
    /// hz:afea9bc6:D8: cuándo entró el combo a la venta (`CartItem.promotionAddedAt`). Nulo en carritos viejos.
    val promotionAddedAt: String? = null,
    /// Lo que cobra el renglón del combo (`CartItem.importeDelCombo`). Nulo en carritos viejos: vale `unitPrice × quantity`, como antes.
    val importeDelCombo: Int? = null,
    /// «Esta pieza del combo manda su lista de extras» (`CartItem.comboConExtras`). Falso en carritos viejos.
    val comboConExtras: Boolean = false,
    val serviceCourse: ServiceCourseSnapshot? = null,
    /// La hora del catálogo con que se agregó la línea (`CartItem.catalogAt`). Nula en carritos viejos.
    val catalogAt: String? = null,
    /// D2 (vales-ciclo): el id de la línea (`CartItem.id`). El SERVIDOR reconoce un vale por su llave y sus `clientLineId`:
    /// con ids nuevos, el carrito restaurado «como estaba» ya no recuperaba el vale cuya respuesta se perdió. Nulo en viejos.
    val lineId: String? = null,
    /// D2 (vales-ciclo, Codex r7 #3) y tablero D3: el peso de la báscula. Sin él la línea volvía a precio de 1 kg y el
    /// SERVIDOR no reconocía el vale restaurado. Nulo en carritos viejos y en líneas que no son por peso.
    val weightKg: Double? = null,
    /// hz:3d4be3d8:D3: el descuento automático de la línea y si la cajera lo quitó (`CartItem.automatico`). Nulo en carritos viejos.
    val automatico: AutomaticoDelRenglon? = null,
    val automaticoQuitado: Boolean = false,
    /// hz:2eb4740a:D14: cuándo se agregó y los que se le quitaron antes de cambiar al cliente (`CartItem`). Nulo y vacío en carritos viejos.
    val agregadoEn: String? = null,
    val automaticosQuitados: Set<String> = emptySet(),
) {
    /**
     * Renglón en la lista de «Carritos guardados». D6: la línea por peso va con `quantity = 1` y decía «x1»; ahora dice
     * el peso con el mismo formato que el carrito («0.435 kg × $50.00/kg»).
     */
    val resumenEnLista: String
        get() = weightKg?.let { "$name ${formatWeightKg(it)} kg" } ?: "$name x$quantity"
}

@Serializable
data class SavedModifier(
    val groupId: String,
    val groupName: String,
    val modifierId: String,
    val modifierName: String,
    val priceInCents: Int,
    /** D40: la nota de esta parte. Nula en carritos guardados antes. */
    val note: String? = null,
)
