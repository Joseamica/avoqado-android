package com.avoqado.pos.loyalty.data

import kotlinx.serialization.Serializable

/** Por qué una venta NO sumó sello. Espejo EXACTO, por nombre, del `SaleStampReason` del servidor. */
enum class SaleStampReason { NOT_PAID, WINDOW_EXPIRED, OTHER_CUSTOMER, DAILY_LIMIT, PENDING, ERROR, NOT_QUALIFYING }

/**
 * Qué pasó con el sello de ESTA venta para ESTE cliente: el campo `loyalty` del attach
 * (`POST /mobile/venues/:venueId/payments[/:paymentId]/customer`) o el `data` del GET
 * `/mobile/venues/:venueId/payments/:paymentId/loyalty`.
 *
 * Un servidor viejo que no manda `loyalty` se lee como null y la pantalla no pinta nada. 🔴 `stampsEarned` y
 * `stampsRequired` NO tienen default (revisión final, Minor #2): un objeto a medias con `stamped: true` se leía con
 * `stampsEarned = 0` y decía «🎁 ¡Completó su tarjeta!» sin que fuera cierto; sin ellos la lectura falla y
 * `OrderRepository.leerSelloDeLaVenta` devuelve null (no se pinta nada). `reason` viaja como texto y se traduce en
 * [reasonCode]: un motivo NUEVO del servidor no puede tumbar la lectura de la respuesta entera.
 */
@Serializable
data class SaleStampOutcome(
    val stampsEnabled: Boolean = false,
    val stamped: Boolean = false,
    val reason: String? = null,
    val stampsEarned: Int,
    val stampsRequired: Int,
    val rewardReady: Boolean = false,
    /** La cartilla donde cayó el sello de ESTA venta (21-oct). null = no sumó, servidor viejo, o la llenó otra venta. */
    val saleCard: SaleStampCard? = null,
    /** Cuántos sellos dio ESTA venta en total (1, o más con una promoción). null = servidor viejo: se pinta como hoy. */
    val stampsAdded: Int? = null,
    /** Nombre de la promoción que aplicó, si hubo. */
    val promotionName: String? = null,
) {
    val reasonCode: SaleStampReason?
        get() = SaleStampReason.entries.firstOrNull { it.name == reason }
}

/**
 * La cartilla de la venta, tal como la describe el servidor (`SaleStampCard`): su meta aunque el negocio la haya cambiado
 * después, y el premio GANADO si ya está llena (no dice qué venta la llenó). Espejo EXACTO, por nombre, del servidor y de iOS.
 */
@Serializable
data class SaleStampCard(
    val stampsEarned: Int,
    val stampsRequired: Int,
    val completed: Boolean = false,
    val rewardLabel: String? = null,
    val rewardPending: Boolean = false,
)
