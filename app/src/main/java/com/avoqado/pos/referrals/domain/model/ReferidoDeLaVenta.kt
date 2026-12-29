package com.avoqado.pos.referrals.domain.model

import kotlinx.serialization.Serializable

/**
 * hz:f0195707:D2: el código de quien recomendó, ya validado para la clienta de ESTA venta. Vive en el carrito
 * ([com.avoqado.pos.pos.presentation.cart.CartState.referido]) y viaja dentro de la venta (`referralCode`), en línea o en la cola: el
 * SERVIDOR lo vuelve a revisar y registra ahí al referido. Antes era una segunda llamada después de cobrar, y sin red se perdía.
 */
@Serializable
data class ReferidoDeLaVenta(val codigo: String, val nombre: String, val porcentaje: Int)
